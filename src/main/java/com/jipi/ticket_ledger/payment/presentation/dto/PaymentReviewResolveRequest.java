package com.jipi.ticket_ledger.payment.presentation.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record PaymentReviewResolveRequest(
        @NotBlank
        @Size(max = 200)
        String reason
) {
}
