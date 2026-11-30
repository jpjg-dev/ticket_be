package com.jipi.ticket_ledger.payment.application.recovery;

import com.jipi.ticket_ledger.payment.domain.PaymentReviewReason;

import java.util.Objects;

/**
 * 순수 정책(RecoveryPolicy.decide)의 결과. action, (환불이 필요한 경우) 환불 사유,
 * (HOLD_MANUAL 인 경우) 수동 확인 사유를 담는다.
 */
record RecoveryDecision(RecoveryAction action, String refundReason, PaymentReviewReason reviewReason) {

    static RecoveryDecision approve() {
        return new RecoveryDecision(RecoveryAction.APPROVE, null, null);
    }

    static RecoveryDecision fail() {
        return new RecoveryDecision(RecoveryAction.FAIL, null, null);
    }

    static RecoveryDecision refundThenFail(String reason) {
        return new RecoveryDecision(RecoveryAction.REFUND_THEN_FAIL, reason, null);
    }

    static RecoveryDecision retryLater() {
        return new RecoveryDecision(RecoveryAction.RETRY_LATER, null, null);
    }

    static RecoveryDecision holdManual(PaymentReviewReason reviewReason) {
        return new RecoveryDecision(RecoveryAction.HOLD_MANUAL, null,
                Objects.requireNonNull(reviewReason, "수동 확인 사유는 필수입니다."));
    }
}
