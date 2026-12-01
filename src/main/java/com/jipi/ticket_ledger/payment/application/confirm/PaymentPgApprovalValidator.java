package com.jipi.ticket_ledger.payment.application.confirm;

import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayPayment;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayState;

import java.util.Objects;

final class PaymentPgApprovalValidator {

    private PaymentPgApprovalValidator() {
    }

    static void validate(String requestedPaymentKey, ConfirmingPayment confirmingPayment, PaymentGatewayPayment approval) {
        if (!confirmingPayment.totalAmountWithVat().equals(approval.totalAmount())) {
            throw new IllegalStateException("PG 승인 금액이 일치하지 않습니다.");
        }

        if (!confirmingPayment.currency().equals(approval.currency())) {
            throw new IllegalStateException("PG 통화 코드가 일치하지 않습니다.");
        }

        if (!Objects.equals(requestedPaymentKey, approval.paymentKey())) {
            throw new IllegalStateException("PG 승인 응답 결제키가 일치하지 않습니다.");
        }

        if (!Objects.equals(confirmingPayment.orderId(), approval.orderId())) {
            throw new IllegalStateException("PG 승인 응답 주문번호가 일치하지 않습니다.");
        }

        if (approval.state() != PaymentGatewayState.APPROVED) {
            throw new IllegalStateException("PG 승인 상태가 유효하지 않습니다.");
        }
    }

    static boolean isApprovedLookup(ConfirmingPayment confirmingPayment, PaymentGatewayPayment approval) {
        return approval.state() == PaymentGatewayState.APPROVED
                && confirmingPayment.orderId().equals(approval.orderId())
                && confirmingPayment.totalAmountWithVat().equals(approval.totalAmount())
                && confirmingPayment.currency().equals(approval.currency());
    }
}
