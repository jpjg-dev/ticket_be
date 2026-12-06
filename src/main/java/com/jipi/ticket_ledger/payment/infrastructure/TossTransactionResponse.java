package com.jipi.ticket_ledger.payment.infrastructure;

import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayState;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayTransaction;

/**
 * Toss 거래 조회(GET /v1/transactions) 응답의 Transaction 객체.
 * 문서: https://docs.tosspayments.com/reference#거래-조회 (대사에 쓰지 않는 mId·customerKey·receiptUrl 등은 받지 않는다)
 */
public record TossTransactionResponse(
        String transactionKey,
        String paymentKey,
        String orderId,
        String method,
        String status,
        String transactionAt,
        String currency,
        Long amount
) implements PaymentGatewayTransaction {

    @Override
    public PaymentGatewayState state() {
        return TossPaymentStatus.toGatewayState(status);
    }

    @Override
    public boolean partialCancel() {
        return TossPaymentStatus.isPartialCanceled(status);
    }
}
