package com.jipi.ticket_ledger.user.presentation.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.nio.charset.StandardCharsets;

/**
 * 회원 가입 요청. 길이 상한은 DB 컬럼과 맞춘다(users.email 100, users.name 50) — 넘으면 DB 예외(500) 대신 400.
 * 비밀번호는 최소 8자, 최대 72바이트(UTF-8): bcrypt 는 72바이트 이후를 잘라 버려 그 뒤가 달라도 같은 해시가 되므로 거부한다.
 */
public record RequestSignUpDTO(
        @NotBlank
        @Email
        @Size(max = 100)
        String email,
        @NotBlank
        @Size(max = 50)
        String name,
        @NotBlank
        @Size(min = PASSWORD_MIN_LENGTH, message = "비밀번호는 8자 이상이어야 합니다.")
        String password) {

    public static final int PASSWORD_MIN_LENGTH = 8;
    public static final int PASSWORD_MAX_BYTES = 72;

    // 글자 수가 아니라 UTF-8 바이트 기준(한글 1자 = 3바이트). null/blank 는 @NotBlank 가 맡는다.
    @JsonIgnore
    @Schema(hidden = true)
    @AssertTrue(message = "비밀번호는 72바이트(UTF-8)를 넘을 수 없습니다.")
    public boolean isPasswordWithinBcryptLimit() {
        return password == null || password.getBytes(StandardCharsets.UTF_8).length <= PASSWORD_MAX_BYTES;
    }
}
