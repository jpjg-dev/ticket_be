package com.jipi.ticket_ledger.reservation.application;

import com.jipi.ticket_ledger.reservation.application.lock.SeatLockBusyException;
import com.jipi.ticket_ledger.reservation.application.lock.SeatLockFallbackGuard;
import com.jipi.ticket_ledger.reservation.application.lock.SeatLockHandle;
import com.jipi.ticket_ledger.reservation.application.lock.SeatLockInfrastructureException;
import com.jipi.ticket_ledger.reservation.application.lock.SeatLockManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
@RequiredArgsConstructor
@Slf4j
public class SeatReservationCoordinator {

    // V7 활성 좌석 유니크 인덱스. 이 제약 위반만 좌석 경합으로 본다(다른 무결성 위반은 그대로 올린다).
    static final String ACTIVE_SEAT_CONSTRAINT = "uk_reservations_active_seat";

    private final SeatLockManager seatLockManager;
    private final SeatLockFallbackGuard fallbackGuard;
    private final ReservationService reservationService;

    public Long createReservation(Long userId, Long scheduleId, List<Long> seatIds) {
        try {
            return createWithRedisLock(userId, scheduleId, seatIds);
        } catch (SeatLockInfrastructureException exception) {
            if (!exception.isFallbackSafe()) {
                throw exception;
            }

            log.warn("Redis seat lock unavailable. Falling back to bounded database lock. userId={} scheduleId={}",
                    userId, scheduleId);
            return fallbackGuard.execute(
                    () -> reservationService.createReservationWithPessimisticLock(userId, scheduleId, seatIds)
            );
        }
    }

    static boolean isActiveSeatConflict(Throwable exception) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConstraintViolationException violation
                    && ACTIVE_SEAT_CONSTRAINT.equalsIgnoreCase(violation.getConstraintName())) {
                return true;
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return false;
    }

    private Long createWithRedisLock(Long userId, Long scheduleId, List<Long> seatIds) {
        try (SeatLockHandle ignored = seatLockManager.acquire(seatIds)) {
            try {
                // The transactional proxy flushes and commits before this method returns and the lock is closed.
                return reservationService.createReservation(userId, scheduleId, seatIds);
            } catch (ObjectOptimisticLockingFailureException exception) {
                // A lost/expired Redis lock allowed another writer to commit first. Retrying adds contention.
                throw new SeatLockBusyException();
            } catch (DataIntegrityViolationException exception) {
                // 같은 경합에서 IDENTITY 예약 INSERT 가 즉시 나가 좌석 버전 충돌보다 활성 좌석 유니크 위반이 먼저 날 수 있다.
                if (isActiveSeatConflict(exception)) {
                    throw new SeatLockBusyException();
                }
                throw exception;
            }
        }
    }
}
