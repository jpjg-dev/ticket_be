package com.jipi.ticket_ledger.payment.presentation.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 결제 취소 요청. 사유는 Toss 취소 API 의 cancelReason 으로 그대로 전달되므로 같은 상한(200자)을 둔다.
 * <p>
 * 앞뒤 공백은 생성 시점에 한 번만 {@link String#strip()}(유니코드 공백 포함)으로 지운다 — 검증도 지운 값으로 한다.
 * {@code @NotBlank} 는 ASCII 공백만 보므로, 검증 뒤에 지우면 전각 공백(U+3000)만 있는 사유가 통과한 뒤 빈 문자열이 되어
 * APPROVED→CANCELING 커밋 후 PG 가 거절하는 회색지대로 들어갈 수 있다.
 */
public record CancelPaymentRequest(
        @NotBlank(message = "취소 사유는 비어 있을 수 없습니다.")
        @Size(max = 200, message = "취소 사유는 200자를 넘을 수 없습니다.")
        String cancelReason
) {
    public CancelPaymentRequest {
        cancelReason = cancelReason == null ? null : cancelReason.strip();
    }
}
