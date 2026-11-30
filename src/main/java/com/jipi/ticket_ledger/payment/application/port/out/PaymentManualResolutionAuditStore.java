package com.jipi.ticket_ledger.payment.application.port.out;

import com.jipi.ticket_ledger.payment.application.review.PaymentManualResolution;

public interface PaymentManualResolutionAuditStore {

    /** 종결 전이와 같은 트랜잭션에서 감사 행을 append 한다(트랜잭션 밖 호출 금지). */
    void record(PaymentManualResolution resolution);
}
