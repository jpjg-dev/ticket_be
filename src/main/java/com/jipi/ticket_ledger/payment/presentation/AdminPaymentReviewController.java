package com.jipi.ticket_ledger.payment.presentation;

import com.jipi.ticket_ledger.payment.application.review.PaymentReviewAdminService;
import com.jipi.ticket_ledger.payment.presentation.dto.PaymentReviewResolveRequest;
import com.jipi.ticket_ledger.payment.presentation.dto.PaymentReviewResolveResponse;
import com.jipi.ticket_ledger.payment.presentation.dto.PaymentReviewResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@Tag(name = "Admin Payment Review API", description = "관리자용 결제 수동 확인(회색지대 격리) 조치 API")
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/admin/payments")
public class AdminPaymentReviewController {

    private final PaymentReviewAdminService paymentReviewAdminService;

    @Operation(
            summary = "수동 확인 대기 결제 목록",
            description = "CONFIRM_REVIEW/CANCEL_REVIEW 결제를 회색지대 진입 시각 오름차순으로 최대 100건 조회합니다. amount 는 VAT 포함 PG 청구 금액입니다."
    )
    @GetMapping("/reviews")
    public List<PaymentReviewResponse> reviews() {
        return paymentReviewAdminService.findReviews().stream()
                .map(PaymentReviewResponse::from)
                .toList();
    }

    @Operation(
            summary = "수동 확인 결제 종결",
            description = "PG 를 호출하지 않습니다. 환불이 필요하면 토스 콘솔에서 먼저 처리한 뒤 호출하세요. "
                    + "CONFIRM_REVIEW → FAILED(예매 EXPIRED, 좌석 HELD→AVAILABLE), "
                    + "CANCEL_REVIEW → CANCELED(예매 CANCELED, 좌석 BOOKED→AVAILABLE, PaymentCanceled source=MANUAL). "
                    + "REVIEW 상태가 아니면 409, 결제가 없으면 404, 사유 누락/200자 초과는 400."
    )
    @PostMapping("/{paymentId}/resolve")
    public PaymentReviewResolveResponse resolve(
            @PathVariable Long paymentId,
            @AuthenticationPrincipal Long adminUserId,
            @Valid @RequestBody PaymentReviewResolveRequest request
    ) {
        return PaymentReviewResolveResponse.from(
                paymentReviewAdminService.resolve(paymentId, adminUserId, request.reason())
        );
    }
}
