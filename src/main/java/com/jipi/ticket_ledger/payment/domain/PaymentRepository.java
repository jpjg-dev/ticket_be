package com.jipi.ticket_ledger.payment.domain;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.time.Instant;

@Repository
public interface PaymentRepository extends JpaRepository<Payment, Long> {
    Optional<Payment> findByReservationGroupId(Long reservationGroupId);

    Optional<Payment> findByOrderId(String orderId);

    // 거래 대사(#101): Toss 거래 한 묶음(chunk)의 주문을 한 번에 읽는다.
    List<Payment> findAllByOrderIdIn(Collection<String> orderIds);

    // confirm 소유자 검증용: 엔티티 로드 없이 주문 소유자 id 만 한 번에 읽는다(주문이 없으면 empty).
    @Query("select p.reservationGroup.user.id from Payment p where p.orderId = :orderId")
    Optional<Long> findOwnerUserIdByOrderId(@Param("orderId") String orderId);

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
              and p.id > :afterId
            order by p.id asc
            """)
    List<Long> findStaleConfirmingIds(@Param("threshold") Instant threshold, @Param("afterId") long afterId,
                                      Pageable pageable);

    @Query("""
            select p.id
            from Payment p
            where p.status = com.jipi.ticket_ledger.payment.domain.PaymentStatus.CANCELING
              and p.cancelingAt <= :threshold
              and p.id > :afterId
            order by p.id asc
            """)
    List<Long> findStaleCancelingIds(@Param("threshold") Instant threshold, @Param("afterId") long afterId,
                                     Pageable pageable);

    // 관리자 수동 확인 목록용. 회색지대 진입 시각(승인 확인=confirming_at, 취소 확인=canceling_at) 오름차순, 동률은 id.
    // 두 컬럼이 모두 timestamptz 라 CASE 로 섞어 정렬해도 DB 세션 타임존과 무관하게 Instant 순서가 유지된다.
    @Query("""
            select p
            from Payment p
            where p.status in (
                com.jipi.ticket_ledger.payment.domain.PaymentStatus.CONFIRM_REVIEW,
                com.jipi.ticket_ledger.payment.domain.PaymentStatus.CANCEL_REVIEW
            )
            order by case
                when p.status = com.jipi.ticket_ledger.payment.domain.PaymentStatus.CONFIRM_REVIEW then p.confirmingAt
                else p.cancelingAt
            end asc nulls last, p.id asc
            """)
    List<Payment> findReviewsOrderByGrayZoneEnteredAt(Pageable pageable);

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
