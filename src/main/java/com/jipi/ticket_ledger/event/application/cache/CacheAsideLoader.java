package com.jipi.ticket_ledger.event.application.cache;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 공연 조회 Cache-Aside. 같은 키의 동시 miss 는 프로세스 내 single-flight 로 묶어 DB 를 한 번만 읽는다(#99).
 * Redis 장애(읽기 회로 OPEN 포함)면 캐시를 건너뛰고 DB 에서 바로 읽는다(503 없음).
 * 단일 인스턴스 전제다. 인스턴스가 늘면 인스턴스 수만큼 DB 로드가 생길 수 있다.
 */
@Component
@RequiredArgsConstructor
public class CacheAsideLoader {

    private final EventCacheMetrics metrics;
    private final ConcurrentHashMap<String, CompletableFuture<Object>> inFlight = new ConcurrentHashMap<>();

    public <T> T load(String key, Supplier<Optional<T>> cacheReader, Supplier<T> databaseReader,
                      Consumer<T> cacheWriter) {
        try {
            Optional<T> cached = cacheReader.get();
            if (cached.isPresent()) {
                metrics.hit();
                return cached.get();
            }
            metrics.miss();
            return loadOnCacheMiss(key, cacheReader, databaseReader, cacheWriter);
        } catch (EventCacheAccessException exception) {
            metrics.redisError();
            return loadFromDatabase(databaseReader);
        }
    }

    private <T> T loadOnCacheMiss(String key, Supplier<Optional<T>> cacheReader, Supplier<T> databaseReader,
                                  Consumer<T> cacheWriter) {
        CompletableFuture<Object> mine = new CompletableFuture<>();
        CompletableFuture<Object> running = inFlight.putIfAbsent(key, mine);
        if (running != null) {
            return awaitRunning(running);
        }

        try {
            T value = refresh(cacheReader, databaseReader, cacheWriter);
            mine.complete(value);
            return value;
        } catch (RuntimeException exception) {
            mine.completeExceptionally(exception);
            throw exception;
        } finally {
            inFlight.remove(key, mine);
        }
    }

    private <T> T refresh(Supplier<Optional<T>> cacheReader, Supplier<T> databaseReader, Consumer<T> cacheWriter) {
        // 앞선 로더가 방금 채웠을 수 있으므로 한 번 더 확인한다.
        Optional<T> refreshed = cacheReader.get();
        if (refreshed.isPresent()) {
            return refreshed.get();
        }

        long databaseStarted = System.nanoTime();
        T value;
        try {
            value = loadFromDatabase(databaseReader);
        } finally {
            metrics.refreshPhase("database_load", databaseStarted);
        }
        writeCache(cacheWriter, value);
        return value;
    }

    @SuppressWarnings("unchecked")
    private <T> T awaitRunning(CompletableFuture<Object> running) {
        try {
            return (T) running.join();
        } catch (CompletionException exception) {
            if (exception.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            throw exception;
        }
    }

    private <T> T loadFromDatabase(Supplier<T> databaseReader) {
        metrics.databaseLoad();
        return databaseReader.get();
    }

    private <T> void writeCache(Consumer<T> cacheWriter, T value) {
        long writeStarted = System.nanoTime();
        try {
            cacheWriter.accept(value);
        } catch (EventCacheAccessException exception) {
            metrics.redisError();
        } finally {
            metrics.refreshPhase("cache_write", writeStarted);
        }
    }
}
