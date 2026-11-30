package com.jipi.ticket_ledger.payment.presentation.dto;

import com.jipi.ticket_ledger.payment.application.review.PaymentReviewItem;
import com.jipi.ticket_ledger.payment.domain.PaymentReviewReason;
import com.jipi.ticket_ledger.payment.domain.PaymentStatus;

import java.time.Instant;

public record PaymentReviewResponse(
        Long paymentId,
        String orderId,
        PaymentStatus status,
        PaymentReviewReason reviewReason,
        Instant grayZoneEnteredAt,
        Integer amount
) {
    public static PaymentReviewResponse from(PaymentReviewItem item) {
        return new PaymentReviewResponse(item.paymentId(), item.orderId(), item.status(),
                item.reviewReason(), item.grayZoneEnteredAt(), item.amount());
    }
}
