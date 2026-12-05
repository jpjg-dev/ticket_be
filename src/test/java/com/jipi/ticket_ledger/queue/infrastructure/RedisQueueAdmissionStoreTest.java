package com.jipi.ticket_ledger.queue.infrastructure;

import com.jipi.ticket_ledger.queue.application.QueueAdmissionRequiredException;
import com.jipi.ticket_ledger.queue.application.QueueAdmissionStore;
import com.jipi.ticket_ledger.queue.domain.QueueAdmissionClaimResult;
import com.jipi.ticket_ledger.queue.domain.QueueAdmissionStatus;
import com.jipi.ticket_ledger.support.RedisTestContainerSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.DockerClientFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

@SpringBootTest
class RedisQueueAdmissionStoreTest extends RedisTestContainerSupport {

    private static final Long USER_ID = 1L;
    private static final Long SCHEDULE_ID = 10L;

    @Autowired
    private QueueAdmissionStore queueAdmissionStore;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private QueueAdmissionProperties properties;

    @Autowired
    private Clock clock;

    @BeforeEach
    void clearQueueKeys() {
        awaitRedisAvailable();
        Set<String> keys = redisTemplate.keys("ticketledger:queue:*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
    }

    @AfterEach
    void waitForRedisAfterTest() {
        awaitRedisAvailable();
    }

    @Test
    @DisplayName("입장 토큰은 한 번만 claim할 수 있다")
    void admittedTokenCanBeClaimedOnlyOnce() {
        String token = queueAdmissionStore.register(USER_ID, SCHEDULE_ID);
        queueAdmissionStore.admitNextForActiveSchedules();

        assertEquals(QueueAdmissionClaimResult.CLAIMED,
                queueAdmissionStore.claim(USER_ID, SCHEDULE_ID, token));
        assertEquals(QueueAdmissionClaimResult.ALREADY_CLAIMED,
                queueAdmissionStore.claim(USER_ID, SCHEDULE_ID, token));
    }

    @Test
    @DisplayName("TTL이 지난 대기 멤버는 순번 집계 전에 ZSET에서 제거한다")
    void expiredWaitingMemberIsPurgedBeforeCounting() {
        String token = queueAdmissionStore.register(USER_ID, SCHEDULE_ID);
        redisTemplate.opsForZSet().add(
                "ticketledger:queue:waiting:" + SCHEDULE_ID,
                token,
                clock.millis() - properties.entryTtl().toMillis() - 1
        );

        assertEquals(0L, queueAdmissionStore.countWaiting(SCHEDULE_ID));
        assertEquals(false, redisTemplate.opsForSet()
                .isMember("ticketledger:queue:active-schedules", SCHEDULE_ID.toString()));
    }

    @Test
    @DisplayName("입장 허용 키가 만료되면 예약 진입을 거부한다")
    void expiredAdmissionIsRejected() {
        String token = queueAdmissionStore.register(USER_ID, SCHEDULE_ID);
        queueAdmissionStore.admitNextForActiveSchedules();
        redisTemplate.delete("ticketledger:queue:admitted:" + token);

        assertEquals(QueueAdmissionClaimResult.ADMISSION_UNAVAILABLE,
                queueAdmissionStore.claim(USER_ID, SCHEDULE_ID, token));
    }

    @Test
    @DisplayName("프로세스가 재생성되어도 Redis backlog를 이어서 승격한다")
    void newStoreInstanceContinuesExistingBacklog() {
        String token = queueAdmissionStore.register(USER_ID, SCHEDULE_ID);
        RedisQueueAdmissionStore restartedStore =
                new RedisQueueAdmissionStore(redisTemplate, properties, clock);

        assertEquals(1, restartedStore.admitNextForActiveSchedules());
        assertEquals(QueueAdmissionStatus.ADMITTED,
                restartedStore.getStatus(USER_ID, SCHEDULE_ID, token).status());
    }

    @Test
    @DisplayName("Redis 연결 장애가 복구되면 같은 대기 토큰과 순번을 이어간다")
    void redisConnectionRecoveryContinuesWaitingTokenAndPosition() {
        RedisQueueAdmissionStore fixedTimeStore = new RedisQueueAdmissionStore(
                redisTemplate,
                properties,
                Clock.fixed(Instant.parse("2026-07-20T00:00:00Z"), ZoneOffset.UTC)
        );
        String firstToken = fixedTimeStore.register(USER_ID, SCHEDULE_ID);
        String secondToken = fixedTimeStore.register(2L, SCHEDULE_ID);
        assertEquals(1L, fixedTimeStore.getStatus(USER_ID, SCHEDULE_ID, firstToken).position());
        assertEquals(2L, fixedTimeStore.getStatus(2L, SCHEDULE_ID, secondToken).position());

        DockerClientFactory.instance().client().pauseContainerCmd(REDIS.getContainerId()).exec();
        try {
            assertThrows(DataAccessException.class, () -> fixedTimeStore.countWaiting(SCHEDULE_ID));
        } finally {
            DockerClientFactory.instance().client().unpauseContainerCmd(REDIS.getContainerId()).exec();
        }
        awaitRedisAvailable();

        assertEquals(1L, fixedTimeStore.getStatus(USER_ID, SCHEDULE_ID, firstToken).position());
        assertEquals(2L, fixedTimeStore.getStatus(2L, SCHEDULE_ID, secondToken).position());
        assertEquals(2L, fixedTimeStore.countTotalWaiting());
    }

    @Test
    @DisplayName("대기 상태가 유실되면 같은 사용자는 새 토큰으로 재등록한다")
    void lostQueueStateConvergesByReRegistration() {
        String lostToken = queueAdmissionStore.register(USER_ID, SCHEDULE_ID);
        Set<String> keys = redisTemplate.keys("ticketledger:queue:*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }

        assertThrows(QueueAdmissionRequiredException.class,
                () -> queueAdmissionStore.getStatus(USER_ID, SCHEDULE_ID, lostToken));

        String recoveredToken = queueAdmissionStore.register(USER_ID, SCHEDULE_ID);

        assertNotEquals(lostToken, recoveredToken);
        assertEquals(1L, queueAdmissionStore.getStatus(USER_ID, SCHEDULE_ID, recoveredToken).position());
    }

    @Test
    @DisplayName("대기 취소는 순번과 소유권 키를 함께 제거한다")
    void cancellationRemovesWaitingEntryAtomically() {
        String token = queueAdmissionStore.register(USER_ID, SCHEDULE_ID);

        assertEquals(1L, queueAdmissionStore.countTotalWaiting());
        assertEquals(true, queueAdmissionStore.cancel(USER_ID, SCHEDULE_ID, token));
        assertEquals(0L, queueAdmissionStore.countTotalWaiting());
        assertThrows(QueueAdmissionRequiredException.class,
                () -> queueAdmissionStore.getStatus(USER_ID, SCHEDULE_ID, token));
    }

    @Test
    @DisplayName("최대 예상 backlog 10,000건을 손실 없이 모두 승격한다")
    void promotesMaximumExpectedBacklogWithoutLosingTailEntry() {
        int userCount = 10_000;
        String tailToken = null;
        for (long index = 0; index < userCount; index++) {
            tailToken = queueAdmissionStore.register(10_000L + index, SCHEDULE_ID);
        }

        int admitted = 0;
        while (queueAdmissionStore.countWaiting(SCHEDULE_ID) > 0) {
            admitted += queueAdmissionStore.admitNextForActiveSchedules();
        }

        assertEquals(userCount, admitted);
        assertEquals(0L, queueAdmissionStore.countTotalWaiting());
        assertEquals(
                QueueAdmissionStatus.ADMITTED,
                queueAdmissionStore.getStatus(19_999L, SCHEDULE_ID, tailToken).status()
        );
    }

    @Test
    @DisplayName("상태 조회와 승격이 겹쳐도 정상 대기 토큰을 잃지 않는다")
    void concurrentStatusCheckAndPromotionPreserveTokens() throws Exception {
        int userCount = properties.batchSize() * 5;
        List<Long> userIds = new ArrayList<>(userCount);
        List<String> tokens = new ArrayList<>(userCount);
        for (long index = 0; index < userCount; index++) {
            long userId = 1000L + index;
            userIds.add(userId);
            tokens.add(queueAdmissionStore.register(userId, SCHEDULE_ID));
        }

        CountDownLatch start = new CountDownLatch(1);
        ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> statusTasks = new ArrayList<>(userCount);
            for (int index = 0; index < userCount; index++) {
                long userId = userIds.get(index);
                String token = tokens.get(index);
                statusTasks.add(executor.submit(() -> {
                    start.await();
                    try {
                        while (queueAdmissionStore.getStatus(userId, SCHEDULE_ID, token).status()
                                == QueueAdmissionStatus.WAITING) {
                            Thread.yield();
                        }
                    } catch (Throwable failure) {
                        failures.add(failure);
                    }
                    return null;
                }));
            }
            Future<?> promotionTask = executor.submit(() -> {
                start.await();
                while (queueAdmissionStore.countWaiting(SCHEDULE_ID) > 0) {
                    queueAdmissionStore.admitNextForActiveSchedules();
                    Thread.yield();
                }
                return null;
            });

            start.countDown();
            promotionTask.get(10, TimeUnit.SECONDS);
            for (Future<?> statusTask : statusTasks) {
                statusTask.get(10, TimeUnit.SECONDS);
            }
        }

        assertTrue(failures.isEmpty(), () -> "정상 토큰이 상태 조회 중 유실되었습니다: " + failures);
        for (int index = 0; index < userCount; index++) {
            assertEquals(QueueAdmissionStatus.ADMITTED,
                    queueAdmissionStore.getStatus(userIds.get(index), SCHEDULE_ID, tokens.get(index)).status());
        }
    }

    @Test
    @DisplayName("Q1: 한 번 승격하면 등록 순서대로 정확히 batchSize 명만 입장하고, 다음 사람은 대기 1번이 된다")
    void promotionAdmitsExactlyBatchSizeInFifoOrder() {
        int batchSize = properties.batchSize();
        java.util.List<String> tokens = new java.util.ArrayList<>();
        for (long userId = 1; userId <= batchSize + 1; userId++) {
            tokens.add(queueAdmissionStore.register(userId, SCHEDULE_ID));
        }

        assertEquals(batchSize, queueAdmissionStore.admitNextForActiveSchedules());

        for (int index = 0; index < batchSize; index++) {
            assertEquals(com.jipi.ticket_ledger.queue.domain.QueueAdmissionStatus.ADMITTED,
                    queueAdmissionStore.getStatus((long) index + 1, SCHEDULE_ID, tokens.get(index)).status(),
                    "앞에서 " + (index + 1) + "번째 등록자는 입장해야 한다");
        }
        var last = queueAdmissionStore.getStatus((long) batchSize + 1, SCHEDULE_ID, tokens.get(batchSize));
        assertEquals(com.jipi.ticket_ledger.queue.domain.QueueAdmissionStatus.WAITING, last.status());
        assertEquals(1L, last.position());
    }

    @Test
    @DisplayName("Q2: claim 키에는 claim-ttl 이하의 만료가 걸린다(없으면 실패한 예약 뒤 영구 ALREADY_CLAIMED)")
    void claimKeyExpiresWithinClaimTtl() {
        String token = queueAdmissionStore.register(USER_ID, SCHEDULE_ID);
        queueAdmissionStore.admitNextForActiveSchedules();

        assertEquals(QueueAdmissionClaimResult.CLAIMED, queueAdmissionStore.claim(USER_ID, SCHEDULE_ID, token));

        Long ttlMillis = redisTemplate.getExpire("ticketledger:queue:claimed:" + token, TimeUnit.MILLISECONDS);
        assertTrue(ttlMillis != null && ttlMillis > 0 && ttlMillis <= properties.claimTtl().toMillis(),
                "claim TTL=" + ttlMillis);
    }

    @Test
    @DisplayName("Q3: 다른 사용자가 남의 대기 토큰으로 취소하면 거부되고 원래 대기는 그대로 남는다")
    void cancelRejectsOtherUsersToken() {
        String token = queueAdmissionStore.register(USER_ID, SCHEDULE_ID);

        assertEquals(false, queueAdmissionStore.cancel(USER_ID + 1, SCHEDULE_ID, token));

        assertEquals(1L, queueAdmissionStore.countWaiting(SCHEDULE_ID));
        assertEquals(com.jipi.ticket_ledger.queue.domain.QueueAdmissionStatus.WAITING,
                queueAdmissionStore.getStatus(USER_ID, SCHEDULE_ID, token).status());
    }

    private void awaitRedisAvailable() {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        RuntimeException lastFailure = null;
        while (System.nanoTime() < deadline) {
            try (var connection = redisTemplate.getConnectionFactory().getConnection()) {
                if ("PONG".equals(connection.ping())) {
                    return;
                }
            } catch (RuntimeException exception) {
                lastFailure = exception;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                fail("Redis 복구 대기 중 interrupt가 발생했습니다.", exception);
            }
        }
        fail("Redis가 제한 시간 안에 복구되지 않았습니다.", lastFailure);
    }
}
