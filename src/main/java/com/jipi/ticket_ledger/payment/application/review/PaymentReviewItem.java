package com.jipi.ticket_ledger.payment.application.review;

import com.jipi.ticket_ledger.payment.domain.PaymentReviewReason;
import com.jipi.ticket_ledger.payment.domain.PaymentStatus;

import java.time.Instant;

/**
 * 관리자 수동 확인 목록 항목. amount 는 PG 에 청구된 VAT 포함 금액(토스 콘솔 대조용)이다.
 */
public record PaymentReviewItem(
        Long paymentId,
        String orderId,
        PaymentStatus status,
        PaymentReviewReason reviewReason,
        Instant grayZoneEnteredAt,
        Integer amount
) {
}
