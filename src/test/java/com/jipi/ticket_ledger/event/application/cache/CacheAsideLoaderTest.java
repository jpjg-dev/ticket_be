package com.jipi.ticket_ledger.event.application.cache;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

// #99: 분산 refresh 락·폴링·세마포어 대신 프로세스 내 single-flight. Redis 장애면 DB 로 바로 읽는다(503 없음).
class CacheAsideLoaderTest {

    private static final String KEY = "event:list::all";

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final CacheAsideLoader loader = new CacheAsideLoader(new EventCacheMetrics(registry));

    @Test
    @DisplayName("같은 키 동시 miss 는 DB 를 한 번만 읽고 모두 같은 값을 받는다")
    void concurrentMissesOnSameKeyLoadDatabaseOnce() throws Exception {
        int threads = 8;
        AtomicReference<String> cache = new AtomicReference<>();
        AtomicInteger databaseLoads = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        List<Future<String>> results = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                results.add(executor.submit(() -> {
                    start.await();
                    return loader.load(KEY, () -> Optional.ofNullable(cache.get()), () -> {
                        databaseLoads.incrementAndGet();
                        sleep(200);
                        return "events";
                    }, cache::set);
                }));
            }
            start.countDown();
            for (Future<String> result : results) {
                assertEquals("events", result.get(10, TimeUnit.SECONDS));
            }
        } finally {
            executor.shutdownNow();
        }

        assertEquals(1, databaseLoads.get());
        assertEquals("events", cache.get());
    }

    @Test
    @DisplayName("Redis 장애면 동시 요청이 몇 개든 모두 DB 에서 읽어 성공한다(동시 로드 상한·503 없음)")
    void redisFailureFallsBackToDatabaseWithoutRejection() throws Exception {
        int threads = 4;
        CountDownLatch allInDatabase = new CountDownLatch(threads);
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        List<Future<String>> results = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                results.add(executor.submit(() -> loader.load(KEY,
                        () -> {
                            throw new EventCacheAccessException(new IllegalStateException("redis down"));
                        },
                        () -> {
                            // 네 요청이 동시에 DB 로드 중이어야 통과한다(예전 세마포어 2 면 셋째부터 503).
                            allInDatabase.countDown();
                            await(allInDatabase);
                            return "from-db";
                        },
                        value -> {
                            throw new AssertionError("Redis 장애 경로는 캐시에 쓰지 않는다");
                        })));
            }
            for (Future<String> result : results) {
                assertEquals("from-db", result.get(10, TimeUnit.SECONDS));
            }
        } finally {
            executor.shutdownNow();
        }

        assertEquals(threads, registry.get("ticketledger.event.cache.requests")
                .tag("outcome", "redis_error").counter().count());
    }

    @Test
    @DisplayName("로드가 끝나면 다음 miss 는 새로 읽는다(진행 중 표시가 남지 않는다)")
    void finishedLoadDoesNotLeaveInFlightEntry() {
        AtomicInteger databaseLoads = new AtomicInteger();

        loader.load(KEY, Optional::<String>empty, () -> "v" + databaseLoads.incrementAndGet(), value -> { });
        String second = loader.load(KEY, Optional::<String>empty,
                () -> "v" + databaseLoads.incrementAndGet(), value -> { });

        assertEquals(2, databaseLoads.get());
        assertEquals("v2", second);
    }

    @Test
    @DisplayName("DB 로드가 실패해도 진행 중 표시를 지워 다음 요청이 다시 시도한다")
    void failedLoadClearsInFlightEntry() {
        AtomicInteger attempts = new AtomicInteger();
        try {
            loader.load(KEY, Optional::<String>empty, () -> {
                attempts.incrementAndGet();
                throw new IllegalStateException("db down");
            }, value -> { });
        } catch (IllegalStateException expected) {
            // 첫 시도 실패
        }

        String result = loader.load(KEY, Optional::<String>empty, () -> {
            attempts.incrementAndGet();
            return "recovered";
        }, value -> { });

        assertEquals("recovered", result);
        assertEquals(2, attempts.get());
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS), "동시 DB 로드가 모두 시작되지 않았다");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }
}
