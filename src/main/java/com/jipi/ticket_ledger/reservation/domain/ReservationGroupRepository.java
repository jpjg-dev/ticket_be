package com.jipi.ticket_ledger.reservation.domain;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface ReservationGroupRepository extends JpaRepository<ReservationGroup, Long> {
    List<ReservationGroup> findByExpiresAtLessThanEqual(Instant time);

    // 조회 경로 만료를 제거했으므로 스케줄러가 유일한 정리 경로다. 가장 오래 만료된 그룹부터 처리한다.
    // ponytail: 한 주기에 첫 페이지만 처리하므로 CONFIRMING 으로 건너뛴 그룹이 페이지를 채우면 정리가 밀린다.
    // 해결 후보는 CONFIRMING 그룹 제외 + 키셋 페이징 전체 순회(리뷰 I1, 보류).
    @Query("""
            select rg.id
            from ReservationGroup rg
            where rg.status = com.jipi.ticket_ledger.reservation.domain.ReservationGroupStatus.PENDING
              and rg.expiresAt <= :time
            order by rg.expiresAt asc, rg.id asc
            """)
    List<Long> findExpiredPendingIds(@Param("time") Instant time, Pageable pageable);

    @Query("""
            select distinct r.reservationGroup.id
            from Reservation r
            where r.seat.schedule.id = :scheduleId
              and r.reservationGroup.status = com.jipi.ticket_ledger.reservation.domain.ReservationGroupStatus.PENDING
              and r.reservationGroup.expiresAt <= :time
            """)
    List<Long> findExpiredPendingIdsByScheduleId(
            @Param("scheduleId") Long scheduleId,
            @Param("time") Instant time
    );

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select rg from ReservationGroup rg where rg.id = :reservationGroupId")
    Optional<ReservationGroup> findByIdForUpdate(@Param("reservationGroupId") Long reservationGroupId);
}
