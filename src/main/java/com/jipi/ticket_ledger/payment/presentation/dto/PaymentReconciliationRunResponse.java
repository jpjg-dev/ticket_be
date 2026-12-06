package com.jipi.ticket_ledger.payment.presentation.dto;

import com.jipi.ticket_ledger.payment.application.reconciliation.PaymentReconciliationService.PaymentReconciliationRun;

import java.time.LocalDate;

public record PaymentReconciliationRunResponse(LocalDate targetDate, String status, String exitCode) {

    public static PaymentReconciliationRunResponse from(PaymentReconciliationRun run) {
        return new PaymentReconciliationRunResponse(run.targetDate(), run.status(), run.exitCode());
    }
}
