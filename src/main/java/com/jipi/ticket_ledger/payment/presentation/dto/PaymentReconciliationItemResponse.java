package com.jipi.ticket_ledger.payment.presentation.dto;

import com.jipi.ticket_ledger.payment.domain.PaymentReconciliationItem;
import com.jipi.ticket_ledger.payment.domain.PaymentReconciliationResult;

import java.time.LocalDate;

// paymentKey 는 응답에 넣지 않는다(PG 키 노출 최소화). 조사는 orderId·transactionKey 로 한다.
public record PaymentReconciliationItemResponse(
        Long id,
        LocalDate targetDate,
        String transactionKey,
        Long paymentId,
        String orderId,
        String pgStatus,
        Long pgAmount,
        String ourStatus,
        Integer ourAmount,
        PaymentReconciliationResult result,
        String reason
) {
    public static PaymentReconciliationItemResponse from(PaymentReconciliationItem item) {
        return new PaymentReconciliationItemResponse(item.getId(), item.getTargetDate(), item.getTransactionKey(),
                item.getPaymentId(), item.getOrderId(), item.getPgStatus(), item.getPgAmount(), item.getOurStatus(),
                item.getOurAmount(), item.getResult(), item.getReason());
    }
}
