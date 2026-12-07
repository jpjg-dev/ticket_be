package com.jipi.ticket_ledger.payment.domain;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.util.Assert;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;

public interface PaymentReconciliationItemRepository extends JpaRepository<PaymentReconciliationItem, Long> {

    /** 관리자 조회: 대상일의 불일치(MATCHED 제외)만. */
    List<PaymentReconciliationItem> findByTargetDateAndResultNotOrderByIdAsc(
            LocalDate targetDate, PaymentReconciliationResult excluded);

    /**
     * Toss 거래 한 행의 판정 결과를 남긴다. Job 이 실패 후 재시작하면 마지막 커밋 이후 거래를 다시 읽을 수 있어,
     * (대상일, transactionKey) 유니크에 걸리면 조용히 건너뛴다(멱등).
     */
    @Modifying
    @Query(value = """
            INSERT INTO payment_reconciliation_items
                (target_date, transaction_key, payment_id, order_id, payment_key, pg_status, pg_amount,
                 our_status, our_amount, result, reason, created_at)
            VALUES (:targetDate, :transactionKey, :paymentId, :orderId, :paymentKey, :pgStatus, :pgAmount,
                    :ourStatus, :ourAmount, :result, :reason, :createdAt)
            ON CONFLICT DO NOTHING
            """, nativeQuery = true)
    int insertIfAbsent(@Param("targetDate") LocalDate targetDate,
                       @Param("transactionKey") String transactionKey,
                       @Param("paymentId") Long paymentId,
                       @Param("orderId") String orderId,
                       @Param("paymentKey") String paymentKey,
                       @Param("pgStatus") String pgStatus,
                       @Param("pgAmount") Long pgAmount,
                       @Param("ourStatus") String ourStatus,
                       @Param("ourAmount") Integer ourAmount,
                       @Param("result") String result,
                       @Param("reason") String reason,
                       @Param("createdAt") Instant createdAt);

    /**
     * 우리에만 있는 승인: 대상일에 승인됐고(지금 취소됐어도 승인은 있었다) 그날 Toss 승인 행(DONE)이 없는 결제.
     * Toss 쪽 결과 행을 먼저 모두 남긴 뒤(앞 Step) 실행해야 맞다. "승인된 적 있는" 상태는 {@link PaymentStatus#approvedAtLeastOnceStatuses()} 단일 출처.
     */
    default int insertOursOnlyApprovals(LocalDate targetDate, Instant from, Instant to, Instant createdAt) {
        List<String> approvedStatuses = PaymentStatus.approvedAtLeastOnceStatuses().stream().map(Enum::name).toList();
        Assert.notEmpty(approvedStatuses, "승인된 적 있는 결제 상태 집합이 비어 있다");
        return insertOursOnlyApprovalsIn(targetDate, from, to, approvedStatuses, createdAt);
    }

    /** {@link #insertOursOnlyApprovals} 구현. <b>직접 호출 금지</b> — 상태 집합을 단일 출처로 넘기기 위해 기본 메서드를 거친다. */
    @Modifying
    @Query(value = """
            INSERT INTO payment_reconciliation_items
                (target_date, payment_id, order_id, payment_key, our_status, our_amount, result, reason, created_at)
            SELECT :targetDate, p.id, p.order_id, p.payment_key, p.status, p.total_amount,
                   'OURS_ONLY', 'APPROVAL_NOT_IN_PG', :createdAt
              FROM payments p
             WHERE p.approved_at >= :from AND p.approved_at < :to
               AND p.status IN (:approvedStatuses)
               AND NOT EXISTS (SELECT 1 FROM payment_reconciliation_items i
                                WHERE i.target_date = :targetDate
                                  AND i.order_id = p.order_id
                                  AND i.pg_status = 'DONE')
            ON CONFLICT DO NOTHING
            """, nativeQuery = true)
    int insertOursOnlyApprovalsIn(@Param("targetDate") LocalDate targetDate,
                                  @Param("from") Instant from,
                                  @Param("to") Instant to,
                                  @Param("approvedStatuses") Collection<String> approvedStatuses,
                                  @Param("createdAt") Instant createdAt);

    /** 우리에만 있는 취소: 대상일에 취소 확정됐고 그날 Toss 취소 행(CANCELED/PARTIAL_CANCELED)이 없는 결제. */
    @Modifying
    @Query(value = """
            INSERT INTO payment_reconciliation_items
                (target_date, payment_id, order_id, payment_key, our_status, our_amount, result, reason, created_at)
            SELECT :targetDate, p.id, p.order_id, p.payment_key, p.status, p.total_amount,
                   'OURS_ONLY', 'CANCEL_NOT_IN_PG', :createdAt
              FROM payments p
             WHERE p.canceled_at >= :from AND p.canceled_at < :to
               AND p.status = 'CANCELED'
               AND NOT EXISTS (SELECT 1 FROM payment_reconciliation_items i
                                WHERE i.target_date = :targetDate
                                  AND i.order_id = p.order_id
                                  AND i.pg_status IN ('CANCELED', 'PARTIAL_CANCELED'))
            ON CONFLICT DO NOTHING
            """, nativeQuery = true)
    int insertOursOnlyCancels(@Param("targetDate") LocalDate targetDate,
                              @Param("from") Instant from,
                              @Param("to") Instant to,
                              @Param("createdAt") Instant createdAt);
}
