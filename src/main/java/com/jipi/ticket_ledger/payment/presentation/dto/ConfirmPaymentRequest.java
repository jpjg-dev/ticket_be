package com.jipi.ticket_ledger.payment.presentation.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record ConfirmPaymentRequest(@NotBlank(message = "Payment key must not be blank")
                                    @Size(max = 200, message = "결제키는 200자 이하여야 합니다.")
                                    // 키가 PG 조회 주소의 경로에 들어간다. 주소를 바꾸는 값(.., / 등)은 조회가 확정 응답을 못 받아
                                    // 좌석이 끝없이 묶이고, 제어문자는 저장에서 실패한다(#105). 토스가 문자 집합을 정하지 않아 그 밖은 막지 않는다.
                                    @Pattern(regexp = "(?!\\.{1,2}$)[\\x21-\\x7E&&[^/\\\\%?#;]]*", message = "결제키 형식이 올바르지 않습니다.")
                                    String paymentKey,

                                    @NotBlank(message = "Order ID must not be blank")
                                    String orderId,

                                    @NotNull(message = "Amount must not be null")
                                    Integer amount) {
}
