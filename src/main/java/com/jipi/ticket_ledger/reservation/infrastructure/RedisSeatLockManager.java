package com.jipi.ticket_ledger.reservation.infrastructure;

import com.jipi.ticket_ledger.reservation.application.lock.SeatLockBusyException;
import com.jipi.ticket_ledger.reservation.application.lock.SeatLockHandle;
import com.jipi.ticket_ledger.reservation.application.lock.SeatLockInfrastructureException;
import com.jipi.ticket_ledger.reservation.application.lock.SeatLockManager;
import com.jipi.ticket_ledger.reservation.application.lock.SeatLockPolicyProperties;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

@Component
@Slf4j
public class RedisSeatLockManager implements SeatLockManager {

    private static final String KEY_PREFIX = "ticketledger:lock:seat:";

    private final RedissonClient redissonClient;
    private final CircuitBreaker seatLockRedisCircuitBreaker;
    private final SeatLockPolicyProperties properties;

    public RedisSeatLockManager(
            @Lazy RedissonClient redissonClient,
            CircuitBreaker seatLockRedisCircuitBreaker,
            SeatLockPolicyProperties properties
    ) {
        this.redissonClient = redissonClient;
        this.seatLockRedisCircuitBreaker = seatLockRedisCircuitBreaker;
        this.properties = properties;
    }

    @Override
    public SeatLockHandle acquire(List<Long> seatIds) {
        // 입력 정리는 회로 밖에서 끝낸다. 회로 안에서 터지면 잘못된 입력이 Redis 실패로 세어져 모든 예매가 503 이 된다(#104).
        List<Long> sortedSeatIds = normalize(seatIds);
        try {
            return seatLockRedisCircuitBreaker.executeSupplier(() -> acquireLocks(sortedSeatIds));
        } catch (SeatLockBusyException exception) {
            throw exception;
        } catch (CallNotPermittedException exception) {
            throw new SeatLockInfrastructureException(exception);
        } catch (SeatLockInfrastructureException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw new SeatLockInfrastructureException(exception);
        }
    }

    private static List<Long> normalize(List<Long> seatIds) {
        if (seatIds == null || seatIds.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("좌석 ID가 올바르지 않습니다.");
        }
        return seatIds.stream().distinct().sorted().toList();
    }

    private SeatLockHandle acquireLocks(List<Long> sortedSeatIds) {
        List<RLock> acquiredLocks = new ArrayList<>(sortedSeatIds.size());

        try {
            for (Long seatId : sortedSeatIds) {
                RLock lock = redissonClient.getLock(KEY_PREFIX + seatId);
                boolean interrupted = false;
                boolean acquired;
                try {
                    acquired = tryAcquire(lock);
                } catch (InterruptedException exception) {
                    // 대기 중 인터럽트도 경합 실패처럼 이미 잡은 락을 풀고 Busy 로 끝낸다(안 풀면 watchdog 이 갱신해 누수).
                    acquired = false;
                    interrupted = true;
                }
                if (!acquired) {
                    boolean released = releaseInReverse(acquiredLocks);
                    if (interrupted) {
                        // 해제가 끝난 뒤에 플래그를 되살린다. 먼저 세우면 Redisson unlock 대기가 인터럽트로 끊길 수 있다.
                        Thread.currentThread().interrupt();
                    }
                    if (!released) {
                        throw new SeatLockInfrastructureException(
                                new IllegalStateException("Failed to release partially acquired seat locks.")
                        );
                    }
                    throw new SeatLockBusyException();
                }
                acquiredLocks.add(lock);
            }
            return () -> releaseInReverse(acquiredLocks);
        } catch (SeatLockBusyException exception) {
            throw exception;
        } catch (SeatLockInfrastructureException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            // Redisson 동기 호출은 대기 중 인터럽트를 RedisException 으로 바꾸고 플래그를 다시 세운다(CommandAsyncService.get).
            // 플래그가 선 채로는 unlock 도 즉시 실패해 락이 새므로, 잠시 내리고 해제한 뒤 되살린다.
            boolean interrupted = Thread.interrupted();
            releaseInReverse(acquiredLocks);
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
            throw new SeatLockInfrastructureException(exception);
        }
    }

    private boolean tryAcquire(RLock lock) throws InterruptedException {
        // Omitting leaseTime enables Redisson's watchdog renewal while this owner is alive.
        return lock.tryLock(properties.waitTime().toMillis(), TimeUnit.MILLISECONDS);
    }

    private boolean releaseInReverse(List<RLock> acquiredLocks) {
        List<RLock> reverseOrder = new ArrayList<>(acquiredLocks);
        Collections.reverse(reverseOrder);
        boolean released = true;

        for (RLock lock : reverseOrder) {
            try {
                // 소유 확인을 먼저 하지 않는다. 확인이 Redis 오류로 실패하면 unlock 이 불리지 않아 watchdog 이 락을 계속 갱신한다(#106).
                lock.unlock();
            } catch (IllegalMonitorStateException exception) {
                // 이미 소유자가 아니면 풀 것이 없다. 정상 해제로 본다.
                log.warn("Redis seat lock was already lost before release. lockName={}", lock.getName());
            } catch (RuntimeException exception) {
                released = false;
                // Redisson 은 unlock 명령이 실패해도 watchdog 갱신을 먼저 취소한다(RedissonBaseLock.unlockAsync0, 4.6.1).
                // 그래서 이 락은 watchdog-timeout 이 지나면 Redis 에서 만료된다. unlock 을 부르지 않으면 만료되지 않는다.
                log.warn("Failed to release Redis seat lock. lockName={}", lock.getName(), exception);
            }
        }
        return released;
    }
}
