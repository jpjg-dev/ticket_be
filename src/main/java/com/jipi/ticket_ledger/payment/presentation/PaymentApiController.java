package com.jipi.ticket_ledger.payment.presentation;

import com.jipi.ticket_ledger.global.log.LogEvents;
import com.jipi.ticket_ledger.payment.application.PaymentService;
import com.jipi.ticket_ledger.payment.application.model.PaymentStatusResult;
import com.jipi.ticket_ledger.payment.application.model.ReadyPaymentResult;
import com.jipi.ticket_ledger.payment.domain.PaymentStatus;
import com.jipi.ticket_ledger.payment.presentation.dto.CancelPaymentRequest;
import com.jipi.ticket_ledger.payment.presentation.dto.CancelPaymentResponse;
import com.jipi.ticket_ledger.payment.presentation.dto.ConfirmPaymentRequest;
import com.jipi.ticket_ledger.payment.presentation.dto.ConfirmPaymentResponse;
import com.jipi.ticket_ledger.payment.presentation.dto.PaymentFailRedirectRequest;
import com.jipi.ticket_ledger.payment.presentation.dto.ReadyPaymentRequest;
import com.jipi.ticket_ledger.payment.presentation.dto.ReadyPaymentResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/payments")
@RequiredArgsConstructor
@Tag(name = "Payment API", description = "결제 관련 API")
@Slf4j
public class PaymentApiController {
    private final PaymentService paymentService;

    @Operation(summary = "결제 준비", description = "예약 식별자로 결제 요청 정보를 생성합니다.")
    @PostMapping("/ready")
    public ReadyPaymentResponse readyPayment(@RequestBody @Valid ReadyPaymentRequest request,
                                             @AuthenticationPrincipal Long userId) {
        ReadyPaymentResult result = paymentService.readyPaymentResult(request.reservationGroupId(), userId);
        return ReadyPaymentResponse.from(result);
    }

    @Operation(summary = "결제 승인 확인", description = "토스 결제 성공 후 paymentKey, orderId, amount로 결제를 승인합니다. 본인 주문이 아니면 403.")
    @PostMapping("/confirm")
    public ConfirmPaymentResponse confirmPayment(@RequestBody @Valid ConfirmPaymentRequest request,
                                                 @AuthenticationPrincipal Long userId) {
        // 소유자 검증(403) → 승인 → 실패 시 동기 재조회 흐름은 PaymentService 가 맡는다.
        PaymentStatusResult result = paymentService.confirmPaymentResult(
                request.paymentKey(),
                request.orderId(),
                request.amount(),
                userId
        );
        return ConfirmPaymentResponse.from(result);
    }

    @Operation(summary = "결제 상태 조회", description = "결제 식별자로 현재 결제/예약/좌석 상태를 조회합니다.")
    @GetMapping("/{paymentId}/status")
    public ConfirmPaymentResponse getPaymentStatus(@PathVariable Long paymentId,
                                                   @AuthenticationPrincipal Long userId) {
        return ConfirmPaymentResponse.from(paymentService.getPaymentStatusResult(paymentId, userId));
    }

    @Operation(summary = "결제 실패 리다이렉트 기록", description = "failUrl로 전달된 code, message, orderId를 백엔드 로그에 기록합니다.")
    @PostMapping("/fail-redirect")
    public void recordFailRedirect(@RequestBody @Valid PaymentFailRedirectRequest request) {
        // 필드는 DTO 의 세 개만 받고(그 밖의 키 무시), 길이는 @Size 로 제한, 개행·제어문자는 지운 뒤 로그에 남긴다.
        log.info("event={} orderId={} reason={} message={}",
                LogEvents.PAYMENT_FAIL_REDIRECT_RECEIVED,
                PaymentFailRedirectRequest.sanitize(request.orderId(), "N/A"),
                PaymentFailRedirectRequest.sanitize(request.code(), "UNKNOWN_FAIL_CODE"),
                PaymentFailRedirectRequest.sanitize(request.message(), "N/A"));
    }

    @Operation(summary = "결제 취소",
            description = "결제 식별자로 결제를 취소합니다. 요청 바디 {\"cancelReason\": \"...\"}(1~200자). "
                    + "확정 시 CANCELED, PG 미확정 시 CANCELING 을 반환합니다.")
    @PostMapping("/{paymentId}/cancel")
    public CancelPaymentResponse cancelPayment(@PathVariable Long paymentId,
                                               @RequestBody @Valid CancelPaymentRequest request,
                                               @AuthenticationPrincipal Long userId) {
        PaymentStatus paymentStatus = paymentService.cancelPayment(paymentId, request.cancelReason(), userId);
        return new CancelPaymentResponse(paymentId, paymentStatus);
    }

}
