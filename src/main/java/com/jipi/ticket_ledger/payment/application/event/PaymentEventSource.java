package com.jipi.ticket_ledger.payment.application.event;

public enum PaymentEventSource {
    NORMAL,
    RECOVERY,
    MANUAL // 관리자 수동 확인 종결(resolve)
}
