package com.jipi.ticket_ledger.payment.application.cancel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayPayment;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayState;
import com.jipi.ticket_ledger.payment.domain.PaymentReviewReason;
import com.jipi.ticket_ledger.payment.infrastructure.TossCancelResponse;
import com.jipi.ticket_ledger.payment.infrastructure.TossPaymentLookupResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

// #91 P6: Toss 취소·조회 응답(Payment 객체) JSON 계약 → 취소 정책 판정까지.
// 필드는 Toss 코어 API 문서(https://docs.tosspayments.com/reference, Payment 객체·결제 취소) 기준.
// 취소 API 는 Payment 객체를 돌려주고, balanceAmount 는 취소 후 남은 취소 가능 금액, totalAmount 는 취소 후에도 최초 결제 금액이다.
// 역직렬화는 RestClient 기본 Jackson 컨버터와 같은 설정(Jackson2ObjectMapperBuilder, 모르는 필드 무시)으로 한다.
class TossCancelResponseContractTest {

    private static final ObjectMapper OBJECT_MAPPER = Jackson2ObjectMapperBuilder.json().build();
    private static final CancelingPaymentSnapshot SNAPSHOT =
            new CancelingPaymentSnapshot(1L, "order-1", 10L, "pay-key-1", 11000, "KRW", 100L, false);

    @Test
    @DisplayName("전액 취소 응답(balanceAmount 0)은 취소·조회 응답 모두 FINALIZE")
    void fullCancelFinalizes() throws Exception {
        String json = payment("CANCELED", "\"balanceAmount\": 0,", "\"isPartialCancelable\": true,");

        TossCancelResponse cancel = OBJECT_MAPPER.readValue(json, TossCancelResponse.class);
        TossPaymentLookupResponse lookup = OBJECT_MAPPER.readValue(json, TossPaymentLookupResponse.class);

        assertFields(cancel, 0, PaymentGatewayState.CANCELED);
        assertFields(lookup, 0, PaymentGatewayState.CANCELED);
        assertEquals(CancelAction.FINALIZE, decide(cancel).action());
        assertEquals(CancelAction.FINALIZE, decide(lookup).action());
    }

    @Test
    @DisplayName("balanceAmount 가 빠진 CANCELED 응답은 잔액을 추정하지 않고(null) REFUND_NOT_CONFIRMED 로 보류")
    void missingBalanceIsNotInferred() throws Exception {
        String json = payment("CANCELED", "", "");

        TossCancelResponse cancel = OBJECT_MAPPER.readValue(json, TossCancelResponse.class);

        assertNull(cancel.balanceAmount());
        assertEquals(CancelDecision.holdManual(PaymentReviewReason.REFUND_NOT_CONFIRMED), decide(cancel));
    }

    @Test
    @DisplayName("부분 취소 응답(PARTIAL_CANCELED, 잔액 남음)은 REFUND_NOT_CONFIRMED 로 보류")
    void partialCancelHolds() throws Exception {
        String json = payment("PARTIAL_CANCELED", "\"balanceAmount\": 6000,", "\"isPartialCancelable\": true,");

        TossCancelResponse cancel = OBJECT_MAPPER.readValue(json, TossCancelResponse.class);

        assertFields(cancel, 6000, PaymentGatewayState.CANCELED);
        assertEquals(CancelDecision.holdManual(PaymentReviewReason.REFUND_NOT_CONFIRMED), decide(cancel));
    }

    private static CancelDecision decide(PaymentGatewayPayment response) {
        return PaymentCancelPolicy.decide(SNAPSHOT, PgCancelState.from(response));
    }

    private static void assertFields(PaymentGatewayPayment response, Integer balanceAmount, PaymentGatewayState state) {
        assertEquals("pay-key-1", response.paymentKey());
        assertEquals(11000, response.totalAmount());
        assertEquals(balanceAmount, response.balanceAmount());
        assertEquals("KRW", response.currency());
        assertEquals(state, response.state());
    }

    // Toss Payment 객체 형태. 판정에 안 쓰는 필드(cancels·vat·method 등)도 넣어 모르는 필드에 깨지지 않음을 함께 본다.
    private static String payment(String status, String balanceField, String extraField) {
        return """
                {
                  "mId": "tosspayments",
                  "version": "2022-11-16",
                  "paymentKey": "pay-key-1",
                  "orderId": "order-1",
                  "status": "%s",
                  "method": "카드",
                  "totalAmount": 11000,
                  %s
                  %s
                  "suppliedAmount": 0,
                  "vat": 0,
                  "currency": "KRW",
                  "cancels": [
                    {
                      "cancelAmount": 11000,
                      "cancelReason": "사용자 요청",
                      "refundableAmount": 0,
                      "canceledAt": "2026-12-07T12:00:00+09:00",
                      "transactionKey": "tx-cancel-1",
                      "cancelStatus": "DONE"
                    }
                  ]
                }
                """.formatted(status, balanceField, extraField);
    }
}
