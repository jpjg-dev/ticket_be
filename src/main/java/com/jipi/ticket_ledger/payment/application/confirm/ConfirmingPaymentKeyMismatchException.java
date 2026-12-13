package com.jipi.ticket_ledger.payment.application.confirm;

/**
 * 이미 CONFIRMING 인 결제에 처음과 다른 결제키로 승인을 다시 요청했다(409).
 * PG 호출도 동기 재조회도 하지 않고 그대로 거절한다 — 진행 중인 승인은 원래 요청과 보정이 끝낸다.
 */
public class ConfirmingPaymentKeyMismatchException extends IllegalStateException {

    public ConfirmingPaymentKeyMismatchException() {
        super("다른 결제 정보로 승인이 진행 중입니다. 잠시 후 결제 상태를 확인해 주세요.");
    }
}
