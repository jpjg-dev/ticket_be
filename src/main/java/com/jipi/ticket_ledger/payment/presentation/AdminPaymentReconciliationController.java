package com.jipi.ticket_ledger.payment.presentation;

import com.jipi.ticket_ledger.payment.application.reconciliation.PaymentReconciliationService;
import com.jipi.ticket_ledger.payment.presentation.dto.PaymentReconciliationItemResponse;
import com.jipi.ticket_ledger.payment.presentation.dto.PaymentReconciliationRunResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;

@Tag(name = "Admin Payment Reconciliation API", description = "관리자용 PG 거래 대사(#101) 실행·결과 조회 API")
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/admin/payments/reconciliations")
public class AdminPaymentReconciliationController {

    private final PaymentReconciliationService reconciliationService;

    @Operation(
            summary = "거래 대사 실행",
            description = "대상일(yyyy-MM-dd, 어제 이전)의 Toss 거래와 우리 결제를 비교해 결과를 남깁니다. "
                    + "끝날 때까지 기다립니다. 이미 마친 날짜·실행 중인 날짜는 409, 오늘·미래는 400. 결제 상태는 바꾸지 않습니다."
    )
    @PostMapping("/{targetDate}")
    public PaymentReconciliationRunResponse run(
            @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate targetDate) {
        return PaymentReconciliationRunResponse.from(reconciliationService.run(targetDate));
    }

    @Operation(summary = "거래 대사 불일치 조회", description = "대상일의 불일치 결과(MATCHED 제외)를 id 순으로 조회합니다.")
    @GetMapping("/{targetDate}")
    public List<PaymentReconciliationItemResponse> mismatches(
            @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate targetDate) {
        return reconciliationService.findMismatches(targetDate).stream()
                .map(PaymentReconciliationItemResponse::from)
                .toList();
    }
}
