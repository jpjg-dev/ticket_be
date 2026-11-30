package com.jipi.ticket_ledger.payment.domain;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.time.Instant;

@Repository
public interface PaymentRepository extends JpaRepository<Payment, Long> {
    Optional<Payment> findByReservationGroupId(Long reservationGroupId);

    Optional<Payment> findByOrderId(String orderId);

    long countByStatus(PaymentStatus status);

    // 회색지대 장기 체류 관측용: 가장 오래된 진입 시각. 대상이 없으면 empty.
    @Query("select min(p.confirmingAt) from Payment p where p.status = com.jipi.ticket_ledger.payment.domain.PaymentStatus.CONFIRMING")
    Optional<Instant> findOldestConfirmingAt();

    @Query("select min(p.cancelingAt) from Payment p where p.status = com.jipi.ticket_ledger.payment.domain.PaymentStatus.CANCELING")
    Optional<Instant> findOldestCancelingAt();

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Payment p where p.reservationGroup.id = :reservationGroupId")
    Optional<Payment> findByReservationGroupIdForUpdate(Long reservationGroupId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Payment p where p.orderId = :orderId")
    Optional<Payment> findByOrderIdForUpdate(String orderId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Payment p where p.id = :paymentId")
    Optional<Payment> findByIdForUpdate(Long paymentId);

    @Query("""
            select p.id
            from Payment p
            where p.status = com.jipi.ticket_ledger.payment.domain.PaymentStatus.CONFIRMING
              and p.confirmingAt <= :threshold
            order by p.id asc
            """)
    List<Long> findStaleConfirmingIds(@Param("threshold") Instant threshold, Pageable pageable);

    @Query("""
            select p.id
            from Payment p
            where p.status = com.jipi.ticket_ledger.payment.domain.PaymentStatus.CANCELING
              and p.cancelingAt <= :threshold
            order by p.id asc
            """)
    List<Long> findStaleCancelingIds(@Param("threshold") Instant threshold, Pageable pageable);

    // 관리자 수동 확인 목록용. 상태별로 회색지대 진입 시각(승인 확인=confirming_at, 취소 확인=canceling_at) 오름차순.
    // 두 컬럼 타입이 달라(confirming_at=timestamptz, canceling_at=timestamp) CASE 로 한 쿼리에서 섞어 정렬하면
    // DB 세션 타임존 변환으로 순서가 어긋난다. 상태별로 따로 읽고 Instant 기준으로 합친다(PaymentReviewAdminService).
    List<Payment> findByStatusOrderByConfirmingAtAscIdAsc(PaymentStatus status, Pageable pageable);

    List<Payment> findByStatusOrderByCancelingAtAscIdAsc(PaymentStatus status, Pageable pageable);

    @Query("""
            select p
            from Payment p
            join fetch p.reservationGroup rg
            where rg.user.id = :userId
              and p.status in :statusList
            """)
    List<Payment> findByReservationGroupUserIdAndStatusIn(
            @Param("userId") Long userId,
            @Param("statusList") List<PaymentStatus> statusList,
            Sort sort
    );
}
