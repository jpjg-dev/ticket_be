package com.jipi.ticket_ledger.payment.domain;

/**
 * 보정이 자동 결정을 못 해 결제를 수동 확인(REVIEW) 상태로 격리한 사유.
 * DB 값은 payments_review_reason_check(V1__init_schema.sql) 와 일치해야 한다.
 */
public enum PaymentReviewReason {
    ORDER_ID_MISMATCH,    // confirm: PG 승인 건의 orderId 가 우리 주문과 다름
    UNKNOWN_PG_STATUS,    // confirm/cancel: 자동 판단 규칙 밖의 PG 상태
    PG_RESPONSE_MISMATCH, // cancel: PG 응답의 paymentKey/원결제 금액/통화 불일치
    REFUND_NOT_CONFIRMED  // cancel: 취소 상태지만 잔액이 남았거나 잔액 불명(전액 환불 미확인)
}
