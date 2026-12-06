package com.jipi.ticket_ledger.payment.application.port.out;

import java.time.LocalDateTime;
import java.util.List;

public interface PaymentGateway {

    PaymentGatewayPayment confirm(String paymentKey, String orderId, Integer amount, String idempotencyKey);

    PaymentGatewayPayment cancel(String paymentKey, String cancelReason, String currency, String idempotencyKey);

    PaymentGatewayPayment getPaymentByPaymentKey(String paymentKey);

    PaymentGatewayPayment getPaymentByOrderId(String orderId);

    /**
     * 기간 거래 기록 한 페이지(#101 거래 대사). startingAfter 가 null 이면 처음부터, 아니면 그 거래 다음부터 읽는다.
     * 기간은 PG 거래 처리 시각(transactionAt) 기준이며 서비스 타임존의 로컬 시각으로 넘긴다.
     */
    List<PaymentGatewayTransaction> getTransactions(LocalDateTime startDate, LocalDateTime endDate,
                                                    String startingAfter, int limit);
}
