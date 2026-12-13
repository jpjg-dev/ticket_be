package com.jipi.ticket_ledger.reservation.infrastructure;

import com.jipi.ticket_ledger.reservation.application.lock.SeatLockBusyException;
import com.jipi.ticket_ledger.reservation.application.lock.SeatLockHandle;
import com.jipi.ticket_ledger.reservation.application.lock.SeatLockInfrastructureException;
import com.jipi.ticket_ledger.reservation.application.lock.SeatLockPolicyProperties;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisConnectionException;
import org.redisson.client.RedisException;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RedisSeatLockManagerTest {

    @Mock
    private RedissonClient redissonClient;

    @Mock
    private RLock seat10Lock;

    @Mock
    private RLock seat20Lock;

    private RedisSeatLockManager seatLockManager;

    @BeforeEach
    void setUp() {
        SeatLockPolicyProperties properties = new SeatLockPolicyProperties(
                Duration.ZERO,
                Duration.ofSeconds(30)
        );
        seatLockManager = new RedisSeatLockManager(
                redissonClient,
                CircuitBreaker.ofDefaults("seat-lock-test"),
                properties
        );
    }

    @Test
    void acquiresSortedSeatLocksAndReleasesThemInReverseOrder() throws InterruptedException {
        when(redissonClient.getLock("ticketledger:lock:seat:10")).thenReturn(seat10Lock);
        when(redissonClient.getLock("ticketledger:lock:seat:20")).thenReturn(seat20Lock);
        when(seat10Lock.tryLock(0, TimeUnit.MILLISECONDS)).thenReturn(true);
        when(seat20Lock.tryLock(0, TimeUnit.MILLISECONDS)).thenReturn(true);

        SeatLockHandle handle = seatLockManager.acquire(List.of(20L, 10L, 20L));
        handle.close();

        InOrder acquisitionOrder = inOrder(redissonClient, seat10Lock, seat20Lock);
        acquisitionOrder.verify(redissonClient).getLock("ticketledger:lock:seat:10");
        acquisitionOrder.verify(seat10Lock).tryLock(0, TimeUnit.MILLISECONDS);
        acquisitionOrder.verify(redissonClient).getLock("ticketledger:lock:seat:20");
        acquisitionOrder.verify(seat20Lock).tryLock(0, TimeUnit.MILLISECONDS);

        InOrder releaseOrder = inOrder(seat20Lock, seat10Lock);
        releaseOrder.verify(seat20Lock).unlock();
        releaseOrder.verify(seat10Lock).unlock();
    }

    @Test
    void rejectsImmediatelyWhenASeatLockIsAlreadyHeld() throws InterruptedException {
        when(redissonClient.getLock("ticketledger:lock:seat:10")).thenReturn(seat10Lock);
        when(seat10Lock.tryLock(0, TimeUnit.MILLISECONDS)).thenReturn(false);

        assertThrows(SeatLockBusyException.class, () -> seatLockManager.acquire(List.of(10L)));

        verify(seat10Lock, never()).unlock();
    }

    @Test
    void failsWithInfrastructureErrorWhenRedisFailsBeforeAnyLockWasAcquired() throws InterruptedException {
        when(redissonClient.getLock("ticketledger:lock:seat:10")).thenReturn(seat10Lock);
        when(seat10Lock.tryLock(0, TimeUnit.MILLISECONDS))
                .thenThrow(new RedisConnectionException("redis down"));

        assertThrows(
                SeatLockInfrastructureException.class,
                () -> seatLockManager.acquire(List.of(10L))
        );
    }

    @Test
    void failsClosedWhenRedisFailsAfterPartialLockAcquisition() throws InterruptedException {
        when(redissonClient.getLock("ticketledger:lock:seat:10")).thenReturn(seat10Lock);
        when(redissonClient.getLock("ticketledger:lock:seat:20")).thenReturn(seat20Lock);
        when(seat10Lock.tryLock(0, TimeUnit.MILLISECONDS)).thenReturn(true);
        when(seat20Lock.tryLock(0, TimeUnit.MILLISECONDS))
                .thenThrow(new RedisConnectionException("redis down"));

        assertThrows(
                SeatLockInfrastructureException.class,
                () -> seatLockManager.acquire(List.of(10L, 20L))
        );
        verify(seat10Lock).unlock();
    }

    @Test
    void failsClosedWhenAWrappedRuntimeFailureOccursAfterPartialLockAcquisition() throws InterruptedException {
        when(redissonClient.getLock("ticketledger:lock:seat:10")).thenReturn(seat10Lock);
        when(redissonClient.getLock("ticketledger:lock:seat:20")).thenReturn(seat20Lock);
        when(seat10Lock.tryLock(0, TimeUnit.MILLISECONDS)).thenReturn(true);
        when(seat20Lock.tryLock(0, TimeUnit.MILLISECONDS))
                .thenThrow(new IllegalStateException("wrapped redis failure"));

        assertThrows(
                SeatLockInfrastructureException.class,
                () -> seatLockManager.acquire(List.of(10L, 20L))
        );
        verify(seat10Lock).unlock();
    }

    @Test
    void failsClosedWhenContentionCleanupCannotConfirmPartialUnlock() throws InterruptedException {
        when(redissonClient.getLock("ticketledger:lock:seat:10")).thenReturn(seat10Lock);
        when(redissonClient.getLock("ticketledger:lock:seat:20")).thenReturn(seat20Lock);
        when(seat10Lock.tryLock(0, TimeUnit.MILLISECONDS)).thenReturn(true);
        when(seat20Lock.tryLock(0, TimeUnit.MILLISECONDS)).thenReturn(false);
        org.mockito.Mockito.doThrow(new RedisConnectionException("unlock response lost"))
                .when(seat10Lock).unlock();

        assertThrows(
                SeatLockInfrastructureException.class,
                () -> seatLockManager.acquire(List.of(10L, 20L))
        );
    }

    @Test
    void releasesPartiallyAcquiredLocksAndKeepsInterruptFlagWhenInterruptedWhileWaiting() throws InterruptedException {
        when(redissonClient.getLock("ticketledger:lock:seat:10")).thenReturn(seat10Lock);
        when(redissonClient.getLock("ticketledger:lock:seat:20")).thenReturn(seat20Lock);
        when(seat10Lock.tryLock(0, TimeUnit.MILLISECONDS)).thenReturn(true);
        when(seat20Lock.tryLock(0, TimeUnit.MILLISECONDS)).thenThrow(new InterruptedException("shutdown"));
        AtomicBoolean interruptedDuringUnlock = new AtomicBoolean(true);
        doAnswer(invocation -> {
            interruptedDuringUnlock.set(Thread.currentThread().isInterrupted());
            return null;
        }).when(seat10Lock).unlock();

        try {
            assertThrows(SeatLockBusyException.class, () -> seatLockManager.acquire(List.of(20L, 10L)));

            // 이미 잡은 10번 락을 풀어야 한다(안 풀면 watchdog 이 갱신해 누수).
            verify(seat10Lock).unlock();
            verify(seat20Lock, never()).unlock();
            // 해제는 플래그를 되살리기 전에 해야 Redisson unlock 대기가 인터럽트로 끊기지 않는다.
            assertFalse(interruptedDuringUnlock.get());
            // 호출자에게 인터럽트를 숨기지 않는다.
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void keepsInterruptFlagWhenInterruptedBeforeAnyLockWasAcquired() throws InterruptedException {
        when(redissonClient.getLock("ticketledger:lock:seat:10")).thenReturn(seat10Lock);
        when(seat10Lock.tryLock(0, TimeUnit.MILLISECONDS)).thenThrow(new InterruptedException("shutdown"));

        try {
            assertThrows(SeatLockBusyException.class, () -> seatLockManager.acquire(List.of(10L)));

            verify(seat10Lock, never()).unlock();
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void releasesPartiallyAcquiredLocksWhenRedissonWrapsInterruptAsRuntimeException() throws InterruptedException {
        when(redissonClient.getLock("ticketledger:lock:seat:10")).thenReturn(seat10Lock);
        when(redissonClient.getLock("ticketledger:lock:seat:20")).thenReturn(seat20Lock);
        when(seat10Lock.tryLock(0, TimeUnit.MILLISECONDS)).thenReturn(true);
        // Redisson CommandAsyncService.get: InterruptedException 을 잡아 플래그를 다시 세우고 RedisException 으로 던진다.
        when(seat20Lock.tryLock(0, TimeUnit.MILLISECONDS)).thenAnswer(invocation -> {
            Thread.currentThread().interrupt();
            throw new RedisException(new InterruptedException("shutdown"));
        });
        AtomicBoolean interruptedDuringUnlock = new AtomicBoolean(true);
        doAnswer(invocation -> {
            interruptedDuringUnlock.set(Thread.currentThread().isInterrupted());
            return null;
        }).when(seat10Lock).unlock();

        try {
            assertThrows(
                    SeatLockInfrastructureException.class,
                    () -> seatLockManager.acquire(List.of(10L, 20L))
            );
            verify(seat10Lock).unlock();
            assertFalse(interruptedDuringUnlock.get());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void failsClosedAndKeepsInterruptFlagWhenReleaseFailsAfterInterrupt() throws InterruptedException {
        when(redissonClient.getLock("ticketledger:lock:seat:10")).thenReturn(seat10Lock);
        when(redissonClient.getLock("ticketledger:lock:seat:20")).thenReturn(seat20Lock);
        when(seat10Lock.tryLock(0, TimeUnit.MILLISECONDS)).thenReturn(true);
        when(seat20Lock.tryLock(0, TimeUnit.MILLISECONDS)).thenThrow(new InterruptedException("shutdown"));
        org.mockito.Mockito.doThrow(new RedisConnectionException("unlock response lost"))
                .when(seat10Lock).unlock();

        try {
            assertThrows(
                    SeatLockInfrastructureException.class,
                    () -> seatLockManager.acquire(List.of(10L, 20L))
            );
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void failsWithInfrastructureErrorWithoutTouchingRedisWhileCircuitIsOpen() {
        // 회로 OPEN(최근 Redisson 실패)이면 Redis 를 부르지 않고 인프라 예외로 끝낸다 → 503 + Retry-After.
        // DB 폴백이 없으므로(#95) 이 예외가 좌석 예약 요청의 최종 응답이 된다.
        CircuitBreaker openCircuit = CircuitBreaker.ofDefaults("seat-lock-open-test");
        openCircuit.transitionToForcedOpenState();
        RedisSeatLockManager manager = new RedisSeatLockManager(
                redissonClient,
                openCircuit,
                new SeatLockPolicyProperties(Duration.ZERO, Duration.ofSeconds(30))
        );

        SeatLockInfrastructureException result = assertThrows(
                SeatLockInfrastructureException.class,
                () -> manager.acquire(List.of(10L))
        );

        assertInstanceOf(CallNotPermittedException.class, result.getCause());
        verifyNoInteractions(redissonClient);
    }

    @Test
    void invalidSeatIdsAreRejectedOutsideTheCircuitAndNeverOpenIt() {
        // #104 [null,1] 5건이 좌석 락 회로를 열어 모든 예매를 503 으로 만들던 문제. 운영 설정(10회 중 최소 5회, 50%)과 같은 회로를 쓴다.
        CircuitBreaker circuit = CircuitBreaker.of("seat-lock-input-test", CircuitBreakerConfig.custom()
                .slidingWindowSize(10)
                .minimumNumberOfCalls(5)
                .failureRateThreshold(50)
                .build());
        RedisSeatLockManager manager = new RedisSeatLockManager(
                redissonClient, circuit, new SeatLockPolicyProperties(Duration.ZERO, Duration.ofSeconds(30)));

        for (int i = 0; i < 10; i++) {
            IllegalArgumentException rejected = assertThrows(IllegalArgumentException.class,
                    () -> manager.acquire(Arrays.asList(null, 1L)));
            assertEquals("좌석 ID가 올바르지 않습니다.", rejected.getMessage());
        }

        assertEquals(CircuitBreaker.State.CLOSED, circuit.getState());
        assertEquals(0, circuit.getMetrics().getNumberOfBufferedCalls());
        verifyNoInteractions(redissonClient);
    }

    @Test
    void nullSeatIdListIsRejectedOutsideTheCircuit() {
        assertThrows(IllegalArgumentException.class, () -> seatLockManager.acquire(null));
        verifyNoInteractions(redissonClient);
    }

    @Test
    void unlocksEverySeatEvenWhenOwnershipCheckWouldFail() throws InterruptedException {
        // #106 소유 확인(isHeldByCurrentThread)이 Redis 오류로 실패하면 unlock 을 부르지 않아 watchdog 이 락을 계속 갱신했다.
        // 해제는 사전 확인 결과와 무관하게 항상 unlock 을 불러야 한다.
        when(redissonClient.getLock("ticketledger:lock:seat:10")).thenReturn(seat10Lock);
        when(redissonClient.getLock("ticketledger:lock:seat:20")).thenReturn(seat20Lock);
        when(seat10Lock.tryLock(0, TimeUnit.MILLISECONDS)).thenReturn(true);
        when(seat20Lock.tryLock(0, TimeUnit.MILLISECONDS)).thenReturn(true);
        lenient().when(seat10Lock.isHeldByCurrentThread()).thenThrow(new RedisConnectionException("redis down"));
        lenient().when(seat20Lock.isHeldByCurrentThread()).thenThrow(new RedisConnectionException("redis down"));

        seatLockManager.acquire(List.of(10L, 20L)).close();

        verify(seat20Lock).unlock();
        verify(seat10Lock).unlock();
    }

    @Test
    void treatsAlreadyLostOwnershipAsReleased() throws InterruptedException {
        // 락을 이미 잃었으면 풀 것이 없다. 인프라 실패(503)가 아니라 좌석 경합으로 끝나야 한다.
        when(redissonClient.getLock("ticketledger:lock:seat:10")).thenReturn(seat10Lock);
        when(redissonClient.getLock("ticketledger:lock:seat:20")).thenReturn(seat20Lock);
        when(seat10Lock.tryLock(0, TimeUnit.MILLISECONDS)).thenReturn(true);
        when(seat20Lock.tryLock(0, TimeUnit.MILLISECONDS)).thenReturn(false);
        doThrow(new IllegalMonitorStateException("not locked by current thread")).when(seat10Lock).unlock();

        assertThrows(SeatLockBusyException.class, () -> seatLockManager.acquire(List.of(10L, 20L)));
    }

    @Test
    void keepsReleasingRemainingSeatsWhenOneUnlockFails() throws InterruptedException {
        when(redissonClient.getLock("ticketledger:lock:seat:10")).thenReturn(seat10Lock);
        when(redissonClient.getLock("ticketledger:lock:seat:20")).thenReturn(seat20Lock);
        when(seat10Lock.tryLock(0, TimeUnit.MILLISECONDS)).thenReturn(true);
        when(seat20Lock.tryLock(0, TimeUnit.MILLISECONDS)).thenReturn(true);
        doThrow(new RedisConnectionException("redis down")).when(seat20Lock).unlock();

        seatLockManager.acquire(List.of(10L, 20L)).close();

        verify(seat10Lock).unlock();
    }
}
