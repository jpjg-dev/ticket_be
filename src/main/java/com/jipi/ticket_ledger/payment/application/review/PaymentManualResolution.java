package com.jipi.ticket_ledger.payment.application.review;

import com.jipi.ticket_ledger.payment.domain.PaymentReviewReason;
import com.jipi.ticket_ledger.payment.domain.PaymentStatus;

import java.time.Instant;

/**
 * 관리자 종결 1건. 응답 결과이자 감사 기록(payment_manual_resolution_audit) 쓰기 모델이다.
 */
public record PaymentManualResolution(
        Long paymentId,
        PaymentStatus fromStatus,
        PaymentStatus toStatus,
        PaymentReviewReason reviewReason,
        Long adminUserId,
        String reason,
        Instant resolvedAt
) {
}
