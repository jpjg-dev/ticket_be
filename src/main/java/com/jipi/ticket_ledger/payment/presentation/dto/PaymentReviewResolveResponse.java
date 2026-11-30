package com.jipi.ticket_ledger.payment.presentation.dto;

import com.jipi.ticket_ledger.payment.application.review.PaymentManualResolution;
import com.jipi.ticket_ledger.payment.domain.PaymentStatus;

import java.time.Instant;

public record PaymentReviewResolveResponse(
        Long paymentId,
        PaymentStatus fromStatus,
        PaymentStatus toStatus,
        Instant resolvedAt
) {
    public static PaymentReviewResolveResponse from(PaymentManualResolution resolution) {
        return new PaymentReviewResolveResponse(resolution.paymentId(), resolution.fromStatus(),
                resolution.toStatus(), resolution.resolvedAt());
    }
}
