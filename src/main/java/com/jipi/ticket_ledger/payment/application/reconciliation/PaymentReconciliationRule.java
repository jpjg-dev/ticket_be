package com.jipi.ticket_ledger.payment.application.reconciliation;

import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayState;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayTransaction;
import com.jipi.ticket_ledger.payment.domain.Payment;
import com.jipi.ticket_ledger.payment.domain.PaymentReconciliationResult;
import com.jipi.ticket_ledger.payment.domain.PaymentStatus;

import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * Toss 거래 한 행과 우리 결제 한 건을 비교하는 순수 판정 규칙(#101). DB·PG 호출 없이 입력만 보고 판정한다.
 * <p>
 * 판정 순서: 주문 없음 → 결제키 → (행 종류별) 상태 → 금액. 앞에서 어긋나면 뒤는 보지 않는다
 * (결제키가 다르면 다른 결제라 금액 비교가 의미 없다).
 */
final class PaymentReconciliationRule {

    // 승인 거래가 "있었던" 결제의 현재 상태. 승인 뒤 취소가 진행·완료·격리됐어도 그날 승인 행과는 맞는다.
    private static final Set<PaymentStatus> APPROVED_AT_LEAST_ONCE = EnumSet.of(
            PaymentStatus.APPROVED, PaymentStatus.CANCELING, PaymentStatus.CANCELED, PaymentStatus.CANCEL_REVIEW);

    private PaymentReconciliationRule() {
    }

    static Decision decide(PaymentGatewayTransaction transaction, Payment payment) {
        if (payment == null) {
            // PG 에는 거래가 있는데 우리 주문이 없다: 우리 쪽 기록 유실·다른 시스템 결제 등 사람이 봐야 한다.
            return Decision.of(PaymentReconciliationResult.TOSS_ONLY, "ORDER_NOT_FOUND");
        }
        if (payment.getPaymentKey() != null && !Objects.equals(payment.getPaymentKey(), transaction.paymentKey())) {
            // orderId 는 같은데 결제키가 다르면 같은 주문에 다른 결제가 붙은 것이다.
            return Decision.of(PaymentReconciliationResult.STATUS_MISMATCH, "PAYMENT_KEY_MISMATCH");
        }

        PaymentGatewayState state = transaction.state();
        return switch (state) {
            case APPROVED -> decideApproval(transaction, payment);
            case CANCELED -> decideCancel(transaction, payment);
            case FAILED -> decideFailure(payment);
            case PENDING, UNKNOWN -> Decision.of(PaymentReconciliationResult.STATUS_MISMATCH, "UNSUPPORTED_PG_STATUS");
        };
    }

    // 승인 행(DONE): 우리도 승인된 적이 있어야 하고, 금액은 PG 승인 금액(부가세 포함 total)과 같아야 한다.
    private static Decision decideApproval(PaymentGatewayTransaction transaction, Payment payment) {
        if (!APPROVED_AT_LEAST_ONCE.contains(payment.getStatus())) {
            // PG 는 승인했는데 우리는 READY/CONFIRMING/FAILED/CONFIRM_REVIEW: 돈은 빠졌는데 예매 확정이 안 됐을 수 있다.
            return Decision.of(PaymentReconciliationResult.STATUS_MISMATCH, "PG_APPROVED_BUT_NOT_APPROVED");
        }
        if (!sameAmount(transaction, payment)) {
            return Decision.of(PaymentReconciliationResult.AMOUNT_MISMATCH, "APPROVAL_AMOUNT_MISMATCH");
        }
        return Decision.of(PaymentReconciliationResult.MATCHED, "APPROVAL_MATCHED");
    }

    // 취소 행: 우리는 전액 취소만 하므로 부분 취소 행 자체가 이상이다. 우리 결제는 CANCELED 로 확정돼 있어야 한다.
    private static Decision decideCancel(PaymentGatewayTransaction transaction, Payment payment) {
        if (transaction.partialCancel()) {
            return Decision.of(PaymentReconciliationResult.STATUS_MISMATCH, "PARTIAL_CANCEL");
        }
        if (payment.getStatus() != PaymentStatus.CANCELED) {
            // PG 는 취소됐는데 우리는 아직 APPROVED/CANCELING 등: 환불은 됐는데 좌석·예매가 살아 있을 수 있다.
            return Decision.of(PaymentReconciliationResult.STATUS_MISMATCH, "PG_CANCELED_BUT_NOT_CANCELED");
        }
        if (!sameAmount(transaction, payment)) {
            return Decision.of(PaymentReconciliationResult.AMOUNT_MISMATCH, "CANCEL_AMOUNT_MISMATCH");
        }
        return Decision.of(PaymentReconciliationResult.MATCHED, "CANCEL_MATCHED");
    }

    // 실패·만료 행(ABORTED/EXPIRED): 우리가 승인 상태로 갖고 있으면 PG 에 없는 돈을 확정한 것이다.
    private static Decision decideFailure(Payment payment) {
        if (APPROVED_AT_LEAST_ONCE.contains(payment.getStatus())) {
            return Decision.of(PaymentReconciliationResult.STATUS_MISMATCH, "PG_FAILED_BUT_APPROVED");
        }
        return Decision.of(PaymentReconciliationResult.MATCHED, "FAILURE_MATCHED");
    }

    // 취소 행 금액의 부호는 Toss 문서에 명시가 없어 절대값으로 비교한다(실제 응답으로 확인 전까지의 방어).
    private static boolean sameAmount(PaymentGatewayTransaction transaction, Payment payment) {
        return transaction.amount() != null
                && Math.abs(transaction.amount()) == payment.totalAmountWithVat().longValue();
    }

    record Decision(PaymentReconciliationResult result, String reason) {
        static Decision of(PaymentReconciliationResult result, String reason) {
            return new Decision(result, reason);
        }
    }
}
