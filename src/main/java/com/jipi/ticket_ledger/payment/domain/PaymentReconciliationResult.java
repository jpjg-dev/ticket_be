package com.jipi.ticket_ledger.payment.domain;

/** 거래 대사 판정 결과(#101). MATCHED 외에는 관리자 검토 대상이다(자동 보정 없음). */
public enum PaymentReconciliationResult {
    MATCHED,
    /** PG 에만 있는 거래: 우리 DB 에 그 주문이 없다. */
    TOSS_ONLY,
    /** 우리에만 있는 거래: 우리는 승인·취소했는데 그날 PG 거래 기록에 없다. */
    OURS_ONLY,
    AMOUNT_MISMATCH,
    STATUS_MISMATCH
}
