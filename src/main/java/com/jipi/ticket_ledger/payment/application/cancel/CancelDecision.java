package com.jipi.ticket_ledger.payment.application.cancel;

import com.jipi.ticket_ledger.payment.domain.PaymentReviewReason;

import java.util.Objects;

/**
 * 순수 정책(PaymentCancelPolicy.decide)의 결과. action 과 HOLD_MANUAL 인 경우의 수동 확인 사유를 담는다.
 */
record CancelDecision(CancelAction action, PaymentReviewReason reviewReason) {

    static CancelDecision finalizeCancel() {
        return new CancelDecision(CancelAction.FINALIZE, null);
    }

    static CancelDecision cancelAgain() {
        return new CancelDecision(CancelAction.CANCEL_AGAIN, null);
    }

    static CancelDecision holdManual(PaymentReviewReason reviewReason) {
        return new CancelDecision(CancelAction.HOLD_MANUAL,
                Objects.requireNonNull(reviewReason, "수동 확인 사유는 필수입니다."));
    }
}
