package com.jipi.ticket_ledger.payment.presentation.dto;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ConfirmPaymentRequestTest {

    @Test
    @DisplayName("#105 결제키는 컬럼 길이(200자)까지만 받는다. 넘으면 저장 실패(5xx)가 아니라 400 검증 오류다")
    void paymentKeyLengthIsLimitedToColumnLength() {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            Validator validator = factory.getValidator();

            assertEquals(0, validator.validate(new ConfirmPaymentRequest("k".repeat(200), "order-1", 1000)).size());
            assertEquals("결제키는 200자 이하여야 합니다.",
                    validator.validate(new ConfirmPaymentRequest("k".repeat(201), "order-1", 1000))
                            .iterator().next().getMessage());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {".", "..", "a/b", "../orders/x", "a\\b", "a%2Fb", "a?b", "a#b", "a;b", "a b", "a\u0000", "a\n", "키"})
    @DisplayName("#105 PG 조회 주소를 바꾸거나 저장할 수 없는 문자가 든 결제키는 400 검증 오류다(CONFIRMING 에 들어가지 않는다)")
    void paymentKeyThatBreaksLookupPathIsRejected(String paymentKey) {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            assertEquals("결제키 형식이 올바르지 않습니다.", factory.getValidator()
                    .validate(new ConfirmPaymentRequest(paymentKey, "order-1", 1000)).iterator().next().getMessage());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"tviva20240929114147ABcd1", "5EnNZRJGvaBX7zk2yd8ydw26XvwXkLrx9POLqKQjmAw4b0e1", "pay-key_1.2~3=", "a..b"})
    @DisplayName("#105 주소를 바꾸지 않는 결제키는 받는다")
    void ordinaryPaymentKeyIsAccepted(String paymentKey) {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            assertEquals(0, factory.getValidator()
                    .validate(new ConfirmPaymentRequest(paymentKey, "order-1", 1000)).size());
        }
    }
}
