package com.jipi.ticket_ledger.reservation.application;

import com.jipi.ticket_ledger.reservation.application.lock.SeatLockBusyException;
import com.jipi.ticket_ledger.reservation.application.lock.SeatLockHandle;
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
    private final ReservationService reservationService;

    // 좌석 락 저장소(Redis) 장애·회로 OPEN 은 SeatLockInfrastructureException 그대로 올려 503 + Retry-After 로 끝낸다.
    // DB 비관적 락 폴백은 두지 않는다(#95): 정합성은 Seat @Version + 활성 좌석 유니크(V7)가 지킨다.
    public Long createReservation(Long userId, Long scheduleId, List<Long> seatIds) {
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
