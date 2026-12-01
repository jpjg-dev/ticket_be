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
import org.springframework.dao.PessimisticLockingFailureException;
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
            try {
                return fallbackGuard.execute(
                        () -> reservationService.createReservationWithPessimisticLock(userId, scheduleId, seatIds)
                );
            } catch (PessimisticLockingFailureException exception2) {
                // 좌석 SELECT 이후 구간(예약 INSERT·커밋)의 락 타임아웃·데드락. Redis 경로 요청과 겹치면
                // 예약 INSERT 가 상대의 미커밋 활성 좌석 유니크 항목을 기다리며 서로 막을 수 있다.
                log.warn("Seat reservation lock conflict on fallback path. userId={} seatIds={} reason={}",
                        userId, seatIds, exception2.getClass().getSimpleName());
                throw new SeatLockBusyException();
            }
        }
    }

    private Long createWithRedisLock(Long userId, Long scheduleId, List<Long> seatIds) {
        try (SeatLockHandle ignored = seatLockManager.acquire(seatIds)) {
            try {
                // The transactional proxy flushes and commits before this method returns and the lock is closed.
                return reservationService.createReservation(userId, scheduleId, seatIds);
            } catch (ObjectOptimisticLockingFailureException exception) {
                // A lost/expired Redis lock allowed another writer to commit first. Retrying adds contention.
                throw new SeatLockBusyException();
            } catch (PessimisticLockingFailureException exception) {
                // fallback 경로(좌석 FOR UPDATE)와 겹친 데드락·락 타임아웃. 재시도하지 않고 좌석 경합으로 끝낸다.
                log.warn("Seat reservation lock conflict on redis path. userId={} seatIds={} reason={}",
                        userId, seatIds, exception.getClass().getSimpleName());
                throw new SeatLockBusyException();
            } catch (DataIntegrityViolationException exception) {
                // 같은 경합에서 IDENTITY 예약 INSERT 가 즉시 나가 좌석 버전 충돌보다 활성 좌석 유니크 위반이 먼저 날 수 있다.
                if (isActiveSeatConflict(exception)) {
                    // 안정 상태에서 반복되면 Redis 락 유실이나 좌석·예약 상태 드리프트 신호다.
                    log.warn("Active seat unique violation converted to seat conflict. userId={} seatIds={}",
                            userId, seatIds);
                    throw new SeatLockBusyException();
                }
                throw exception;
            }
        }
    }

    // Hibernate(PostgreSQLDialect)가 서버 오류 메시지에서 추출한 제약 이름으로 판단한다. 이 추출은 영어 메시지
    // (lc_messages 기본값)를 전제로 하며, 다른 언어면 이름이 null 이 되어 변환하지 않는다(500). 드라이버는 runtimeOnly 라
    // 언어 무관 필드(PSQLException.getServerErrorMessage)는 쓰지 않았다.
    static boolean isActiveSeatConflict(Throwable exception) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConstraintViolationException violation
                    && ACTIVE_SEAT_CONSTRAINT.equalsIgnoreCase(violation.getConstraintName())) {
                return true;
            }
        }
        return false;
    }
}
