package com.jipi.ticket_ledger.payment.application.reconciliation;

import com.jipi.ticket_ledger.payment.application.port.out.PaymentGateway;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayException;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayTransaction;
import com.jipi.ticket_ledger.payment.domain.Payment;
import com.jipi.ticket_ledger.payment.domain.PaymentReconciliationItem;
import com.jipi.ticket_ledger.payment.domain.PaymentReconciliationResult;
import com.jipi.ticket_ledger.payment.infrastructure.TossTransactionResponse;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroup;
import com.jipi.ticket_ledger.support.PostgresTestContainerSupport;
import com.jipi.ticket_ledger.user.domain.User;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// 거래 대사 Job 전체(#101): 실제 Postgres + Spring Batch 메타 테이블 + Toss 응답은 목.
@SpringBootTest(properties = {
        "app.scheduling.enabled=false",
        "payment.reconciliation.chunk-size=2",
        "payment.reconciliation.page-size=2"
})
class PaymentReconciliationJobIntegrationTest extends PostgresTestContainerSupport {

    private static final LocalDate TARGET = LocalDate.parse("2026-11-01");
    private static final LocalDateTime PG_START = LocalDateTime.parse("2026-11-01T00:00:00");
    private static final LocalDateTime PG_END = LocalDateTime.parse("2026-11-01T23:59:59");
    // 대상일 KST 12:00 / 13:00
    private static final Instant APPROVED_AT = Instant.parse("2026-11-01T03:00:00Z");
    private static final Instant CANCELED_AT = Instant.parse("2026-11-01T04:00:00Z");

    @Autowired
    private PaymentReconciliationService reconciliationService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @PersistenceContext
    private EntityManager entityManager;

    @MockitoBean
    private PaymentGateway paymentGateway;

    @BeforeEach
    void truncate() {
        jdbcTemplate.execute("TRUNCATE TABLE users, reservation_groups, reservations, payments, payment_reconciliation_items, "
                + "batch_step_execution_context, batch_job_execution_context, batch_step_execution, "
                + "batch_job_execution_params, batch_job_execution, batch_job_instance RESTART IDENTITY CASCADE");
    }

    @Test
    @DisplayName("대상일 대사: 일치·금액 불일치·PG 에만 있음·우리에만 있음을 남기고, 같은 날짜 재실행은 막는다")
    void reconcilesTargetDateAndRejectsRerun() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            approved("order-matched", "pk-matched");
            approved("order-amount", "pk-amount");
            canceled("order-canceled", "pk-canceled");
            approved("order-ours-only", "pk-ours-only");
            entityManager.flush();
        });
        when(paymentGateway.getTransactions(PG_START, PG_END, null, 2)).thenReturn(List.of(
                tx("t1", "pk-matched", "order-matched", "DONE", 11_000L),
                tx("t2", "pk-amount", "order-amount", "DONE", 11_001L)));
        when(paymentGateway.getTransactions(PG_START, PG_END, "t2", 2)).thenReturn(List.of(
                tx("t3", "pk-canceled", "order-canceled", "DONE", 11_000L),
                tx("t4", "pk-canceled", "order-canceled", "CANCELED", 11_000L)));
        when(paymentGateway.getTransactions(PG_START, PG_END, "t4", 2)).thenReturn(List.of(
                tx("t5", "pk-unknown", "order-unknown", "DONE", 5_000L)));

        PaymentReconciliationService.PaymentReconciliationRun run = reconciliationService.run(TARGET);

        assertEquals("COMPLETED", run.status());
        assertEquals(6, count("SELECT COUNT(*) FROM payment_reconciliation_items WHERE target_date = '2026-11-01'"));
        Map<String, PaymentReconciliationResult> mismatches = reconciliationService.findMismatches(TARGET).stream()
                .collect(Collectors.toMap(PaymentReconciliationItem::getOrderId, PaymentReconciliationItem::getResult));
        assertEquals(Map.of(
                "order-amount", PaymentReconciliationResult.AMOUNT_MISMATCH,
                "order-unknown", PaymentReconciliationResult.TOSS_ONLY,
                "order-ours-only", PaymentReconciliationResult.OURS_ONLY
        ), mismatches);
        // 결제 상태는 바꾸지 않는다(자동 보정 없음).
        assertEquals("APPROVED", jdbcTemplate.queryForObject(
                "SELECT status FROM payments WHERE order_id = 'order-amount'", String.class));

        IllegalStateException rerun = assertThrows(IllegalStateException.class, () -> reconciliationService.run(TARGET));
        assertThat(rerun.getMessage()).contains("이미 대사를 마친 날짜");
    }

    @Test
    @DisplayName("Toss 조회가 중간에 실패하면 FAILED, 같은 날짜를 다시 돌리면 마지막 커밋 커서 다음부터 이어 읽고 완료한다")
    void restartsFromSavedCursorAfterFailure() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            approved("order-1", "pk-1");
            approved("order-2", "pk-2");
            approved("order-3", "pk-3");
            entityManager.flush();
        });
        when(paymentGateway.getTransactions(PG_START, PG_END, null, 2)).thenReturn(List.of(
                tx("t1", "pk-1", "order-1", "DONE", 11_000L),
                tx("t2", "pk-2", "order-2", "DONE", 11_000L)));
        when(paymentGateway.getTransactions(PG_START, PG_END, "t2", 2))
                .thenThrow(new PaymentGatewayException("timeout"))
                .thenReturn(List.of(tx("t3", "pk-3", "order-3", "DONE", 11_000L)));

        assertEquals("FAILED", reconciliationService.run(TARGET).status());
        assertEquals(2, count("SELECT COUNT(*) FROM payment_reconciliation_items"));

        assertEquals("COMPLETED", reconciliationService.run(TARGET).status());
        assertEquals(3, count("SELECT COUNT(*) FROM payment_reconciliation_items"));
        assertEquals(0, count("SELECT COUNT(*) FROM payment_reconciliation_items WHERE result <> 'MATCHED'"));
        // 첫 페이지는 한 번만 읽었다(재시작이 처음부터 다시 읽지 않음).
        verify(paymentGateway, org.mockito.Mockito.times(1)).getTransactions(eq(PG_START), eq(PG_END), isNull(), anyInt());
    }

    @Test
    @DisplayName("오늘·미래 날짜는 실행하지 않는다(거래가 아직 쌓이는 중)")
    void rejectsTodayAndFuture() {
        assertThrows(IllegalArgumentException.class, () -> reconciliationService.run(LocalDate.now().plusDays(1)));
        verify(paymentGateway, never()).getTransactions(any(), any(), any(), anyInt());
    }

    private int count(String sql) {
        Integer value = jdbcTemplate.queryForObject(sql, Integer.class);
        return value == null ? 0 : value;
    }

    private Payment approved(String orderId, String paymentKey) {
        User user = new User(orderId + "@test.com", "encoded-password", "tester", APPROVED_AT.minusSeconds(600));
        ReservationGroup group = new ReservationGroup(user, APPROVED_AT.minusSeconds(600), APPROVED_AT.plusSeconds(600));
        Payment payment = new Payment(group, 10_000, APPROVED_AT.minusSeconds(600), orderId, "KRW");
        payment.confirming("pay-key", APPROVED_AT.minusSeconds(10));
        payment.approve(paymentKey, "CARD", "DONE", APPROVED_AT);
        group.confirm();
        entityManager.persist(user);
        entityManager.persist(group);
        entityManager.persist(payment);
        return payment;
    }

    private void canceled(String orderId, String paymentKey) {
        Payment payment = approved(orderId, paymentKey);
        payment.startCanceling(CANCELED_AT.minusSeconds(10));
        payment.cancel(CANCELED_AT);
        payment.getReservationGroup().cancel();
    }

    private static PaymentGatewayTransaction tx(String key, String paymentKey, String orderId, String status, long amount) {
        return new TossTransactionResponse(key, paymentKey, orderId, "카드", status, "2026-11-01T12:00:00+09:00", "KRW", amount);
    }
}
