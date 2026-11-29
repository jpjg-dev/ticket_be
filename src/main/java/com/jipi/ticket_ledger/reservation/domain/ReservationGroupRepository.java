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

    // 스케줄러가 유일한 만료 정리 경로다. 가장 오래 만료된 그룹부터 처리한다.
    // CONFIRMING 결제 그룹은 보정 스케줄러 담당이라 후보에서 제외한다. 포함하면 매 주기 건너뛰면서 페이지 앞자리를
    // 차지해, 그런 그룹이 batch-size 이상 쌓일 때 다른 만료 그룹이 처리되지 못한다.
    // 조회 직후 CONFIRMING 으로 바뀌는 경합은 만료 트랜잭션의 락·재확인이 막는다.
    @Query("""
            select rg.id
            from ReservationGroup rg
            where rg.status = com.jipi.ticket_ledger.reservation.domain.ReservationGroupStatus.PENDING
              and rg.expiresAt <= :time
              and not exists (
                  select 1
                  from Payment p
                  where p.reservationGroup = rg
                    and p.status = com.jipi.ticket_ledger.payment.domain.PaymentStatus.CONFIRMING
              )
            order by rg.expiresAt asc, rg.id asc
            """)
    List<Long> findExpiredPendingIds(@Param("time") Instant time, Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select rg from ReservationGroup rg where rg.id = :reservationGroupId")
    Optional<ReservationGroup> findByIdForUpdate(@Param("reservationGroupId") Long reservationGroupId);
}
