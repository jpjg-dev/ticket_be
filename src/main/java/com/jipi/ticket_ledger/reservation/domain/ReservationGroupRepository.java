package com.jipi.ticket_ledger.reservation.domain;

import com.jipi.ticket_ledger.payment.domain.PaymentStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface ReservationGroupRepository extends JpaRepository<ReservationGroup, Long> {
    List<ReservationGroup> findByExpiresAtLessThanEqual(Instant time);

    // 스케줄러가 유일한 만료 정리 경로다. 가장 오래 만료된 그룹부터 처리한다.
    // 보정 스케줄러(CONFIRMING)나 관리자(CONFIRM_REVIEW)가 소유한 결제 그룹은 후보에서 제외한다
    // — 집합의 단일 출처는 PaymentStatus.expiryBlockingStatuses() 이며 만료 트랜잭션 가드도 같은 집합을 쓴다.
    // CONFIRM_REVIEW 를 포함하면 "결제는 됐을 수도 있는" 건의 HELD 좌석이 풀려 이중 판매가 생긴다(안전 핵심).
    // 후보에 넣고 건너뛰면 페이지 앞자리를 차지해 batch-size 이상 쌓일 때 다른 만료 그룹이 막힌다.
    // 조회 직후 상태가 바뀌는 경합은 만료 트랜잭션의 락·재확인이 막는다.
    default List<Long> findExpiredPendingIds(Instant time, Pageable pageable) {
        return findExpiredPendingIdsExcluding(time, PaymentStatus.expiryBlockingStatuses(), pageable);
    }

    @Query("""
            select rg.id
            from ReservationGroup rg
            where rg.status = com.jipi.ticket_ledger.reservation.domain.ReservationGroupStatus.PENDING
              and rg.expiresAt <= :time
              and not exists (
                  select 1
                  from Payment p
                  where p.reservationGroup = rg
                    and p.status in :expiryBlockingStatuses
              )
            order by rg.expiresAt asc, rg.id asc
            """)
    List<Long> findExpiredPendingIdsExcluding(
            @Param("time") Instant time,
            @Param("expiryBlockingStatuses") Collection<PaymentStatus> expiryBlockingStatuses,
            Pageable pageable
    );

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select rg from ReservationGroup rg where rg.id = :reservationGroupId")
    Optional<ReservationGroup> findByIdForUpdate(@Param("reservationGroupId") Long reservationGroupId);
}
