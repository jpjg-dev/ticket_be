package com.jipi.ticket_ledger.payment.presentation.dto;

import jakarta.validation.constraints.Size;

/**
 * Toss failUrl 로 전달된 실패 정보(로그 기록 전용). 받는 필드를 이 셋으로 제한하고(그 밖의 키는 무시) 길이에 상한을 둔다.
 * 로그에 남길 때는 {@link #sanitize(String, String)} 로 개행·제어문자를 지워 로그 주입을 막는다.
 */
public record PaymentFailRedirectRequest(
        @Size(max = 100, message = "orderId 는 100자를 넘을 수 없습니다.")
        String orderId,
        @Size(max = 100, message = "code 는 100자를 넘을 수 없습니다.")
        String code,
        @Size(max = 500, message = "message 는 500자를 넘을 수 없습니다.")
        String message
) {

    /**
     * 제어문자(C0·C1, NEL 포함)·서식 문자(방향 제어 U+202E 등)·줄/문단 구분자(U+2028/U+2029)를 공백 하나로 바꾸고
     * 앞뒤 공백을 지운다. 비어 있으면 fallback. 로그 한 줄을 위조하거나 화면에서 뒤집어 보이게 하는 입력을 막는다.
     */
    public static String sanitize(String value, String fallback) {
        if (value == null) {
            return fallback;
        }
        String cleaned = value.replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]+", " ").strip();
        return cleaned.isEmpty() ? fallback : cleaned;
    }
}
