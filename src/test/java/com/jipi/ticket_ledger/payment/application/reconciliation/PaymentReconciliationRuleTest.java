package com.jipi.ticket_ledger.payment.application.reconciliation;

import com.jipi.ticket_ledger.payment.domain.Payment;
import com.jipi.ticket_ledger.payment.domain.PaymentReconciliationResult;
import com.jipi.ticket_ledger.payment.infrastructure.TossTransactionResponse;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroup;
import com.jipi.ticket_ledger.user.domain.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

// 거래 대사 판정 규칙(#101). 기준 = 모두 일치하는 승인·취소 행, 각 테스트는 조건 하나만 어긋나게 한다.
class PaymentReconciliationRuleTest {

    private static final Instant NOW = Instant.parse("2026-12-05T03:00:00Z");
    private static final String ORDER_ID = "order-recon-1";
    private static final String PAYMENT_KEY = "pay-key-recon-1";
    private static final long TOTAL = 11_000L; // 좌석 10,000 + VAT

    @Test
    @DisplayName("승인 행: 우리 APPROVED·결제키·금액 모두 같으면 MATCHED")
    void approvalMatches() {
        assertDecision(PaymentReconciliationResult.MATCHED, "APPROVAL_MATCHED", tx("DONE", TOTAL), approved());
    }

    @Test
    @DisplayName("승인 행: 그날 승인 뒤 취소된 결제(CANCELED)도 승인은 있었으므로 MATCHED")
    void approvalMatchesLaterCanceledPayment() {
        assertDecision(PaymentReconciliationResult.MATCHED, "APPROVAL_MATCHED", tx("DONE", TOTAL), canceled());
    }

    @Test
    @DisplayName("우리 주문이 없으면 TOSS_ONLY")
    void tossOnlyWhenOrderMissing() {
        assertDecision(PaymentReconciliationResult.TOSS_ONLY, "ORDER_NOT_FOUND", tx("DONE", TOTAL), null);
    }

    @Test
    @DisplayName("같은 주문에 결제키가 다르면 STATUS_MISMATCH(결제키 불일치), 금액은 보지 않는다")
    void paymentKeyMismatch() {
        TossTransactionResponse other = new TossTransactionResponse("tx-1", "other-key", ORDER_ID, "카드", "DONE",
                "2026-12-05T12:00:00+09:00", "KRW", TOTAL + 1);
        assertDecision(PaymentReconciliationResult.STATUS_MISMATCH, "PAYMENT_KEY_MISMATCH", other, approved());
    }

    @Test
    @DisplayName("승인 행 금액이 1원 많거나 적으면 AMOUNT_MISMATCH")
    void approvalAmountMismatch() {
        assertDecision(PaymentReconciliationResult.AMOUNT_MISMATCH, "APPROVAL_AMOUNT_MISMATCH", tx("DONE", TOTAL + 1), approved());
        assertDecision(PaymentReconciliationResult.AMOUNT_MISMATCH, "APPROVAL_AMOUNT_MISMATCH", tx("DONE", TOTAL - 1), approved());
    }

    @Test
    @DisplayName("PG 는 승인했는데 우리는 승인 전(CONFIRMING)이면 STATUS_MISMATCH")
    void approvalWhilePaymentNotApproved() {
        assertDecision(PaymentReconciliationResult.STATUS_MISMATCH, "PG_APPROVED_BUT_NOT_APPROVED", tx("DONE", TOTAL), confirming());
    }

    @Test
    @DisplayName("취소 행: 우리 CANCELED·금액 같으면 MATCHED(금액 부호는 무시)")
    void cancelMatches() {
        assertDecision(PaymentReconciliationResult.MATCHED, "CANCEL_MATCHED", tx("CANCELED", TOTAL), canceled());
        assertDecision(PaymentReconciliationResult.MATCHED, "CANCEL_MATCHED", tx("CANCELED", -TOTAL), canceled());
    }

    @Test
    @DisplayName("PG 는 취소됐는데 우리는 아직 APPROVED 면 STATUS_MISMATCH")
    void cancelWhilePaymentStillApproved() {
        assertDecision(PaymentReconciliationResult.STATUS_MISMATCH, "PG_CANCELED_BUT_NOT_CANCELED", tx("CANCELED", TOTAL), approved());
    }

    @Test
    @DisplayName("취소 행 금액이 다르면 AMOUNT_MISMATCH")
    void cancelAmountMismatch() {
        assertDecision(PaymentReconciliationResult.AMOUNT_MISMATCH, "CANCEL_AMOUNT_MISMATCH", tx("CANCELED", TOTAL - 1), canceled());
    }

    @Test
    @DisplayName("부분 취소 행은 우리가 만들지 않으므로 STATUS_MISMATCH(우리 CANCELED 여도)")
    void partialCancelIsMismatch() {
        assertDecision(PaymentReconciliationResult.STATUS_MISMATCH, "PARTIAL_CANCEL", tx("PARTIAL_CANCELED", 5_000L), canceled());
    }

    @Test
    @DisplayName("실패 행(ABORTED): 우리 FAILED 면 MATCHED, 우리가 승인 상태면 STATUS_MISMATCH")
    void failureRow() {
        assertDecision(PaymentReconciliationResult.MATCHED, "FAILURE_MATCHED", tx("ABORTED", TOTAL), failed());
        assertDecision(PaymentReconciliationResult.STATUS_MISMATCH, "PG_FAILED_BUT_APPROVED", tx("ABORTED", TOTAL), approved());
    }

    @Test
    @DisplayName("진행 중(IN_PROGRESS) 같은 거래 행은 지원하지 않는 상태로 STATUS_MISMATCH")
    void unsupportedPgStatus() {
        assertDecision(PaymentReconciliationResult.STATUS_MISMATCH, "UNSUPPORTED_PG_STATUS", tx("IN_PROGRESS", TOTAL), approved());
    }

    private static void assertDecision(PaymentReconciliationResult result, String reason,
                                       TossTransactionResponse transaction, Payment payment) {
        PaymentReconciliationRule.Decision decision = PaymentReconciliationRule.decide(transaction, payment);
        assertEquals(result, decision.result());
        assertEquals(reason, decision.reason());
    }

    private static TossTransactionResponse tx(String status, long amount) {
        return new TossTransactionResponse("tx-" + status, PAYMENT_KEY, ORDER_ID, "카드", status,
                "2026-12-05T12:00:00+09:00", "KRW", amount);
    }

    private static Payment ready() {
        User user = new User("recon@test.com", "pw", "tester", NOW);
        return new Payment(new ReservationGroup(user, NOW, NOW.plusSeconds(600)), 10_000, NOW, ORDER_ID, "KRW");
    }

    private static Payment confirming() {
        Payment payment = ready();
        payment.confirming("pay-key", NOW);
        return payment;
    }

    private static Payment approved() {
        Payment payment = confirming();
        payment.approve(PAYMENT_KEY, "CARD", "DONE", NOW);
        return payment;
    }

    private static Payment canceled() {
        Payment payment = approved();
        payment.startCanceling(NOW);
        payment.cancel(NOW);
        return payment;
    }

    private static Payment failed() {
        Payment payment = confirming();
        payment.fail();
        return payment;
    }
}
