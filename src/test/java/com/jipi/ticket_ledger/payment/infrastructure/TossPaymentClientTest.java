package com.jipi.ticket_ledger.payment.infrastructure;

import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayException;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayRejectedException;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayTemporarilyUnavailableException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withBadRequest;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

@ExtendWith(OutputCaptureExtension.class)
class TossPaymentClientTest {

    private static final String SECRET_KEY = "super-secret-toss-key";

    private TossPaymentClient clientBoundTo(MockRestServiceServer[] serverHolder) {
        return clientBoundTo(serverHolder, CircuitBreakerRegistry.ofDefaults());
    }

    private TossPaymentClient clientBoundTo(MockRestServiceServer[] serverHolder,
                                             CircuitBreakerRegistry circuitBreakerRegistry) {
        RestClient.Builder builder = RestClient.builder();
        serverHolder[0] = MockRestServiceServer.bindTo(builder).build();
        return new TossPaymentClient(builder.build(), SECRET_KEY, circuitBreakerRegistry);
    }

    @Test
    @DisplayName("confirm 실패 시 표준 형식으로 로깅하고(operation/outcome/마스킹) 원래 예외를 재전파한다")
    void confirmFailureLogsStandardFields(CapturedOutput output) {
        MockRestServiceServer[] serverHolder = new MockRestServiceServer[1];
        TossPaymentClient client = clientBoundTo(serverHolder);
        serverHolder[0].expect(requestTo("/v1/payments/confirm")).andRespond(withServerError());

        assertThrows(PaymentGatewayException.class,
                () -> client.confirm("test_pk_123456789", "order-1", 1000, "confirm:order-1"));

        serverHolder[0].verify();
        String logs = output.getOut();
        assertThat(logs).contains("event=TOSS_CALL_FAIL");
        assertThat(logs).contains("operation=CONFIRM");
        assertThat(logs).contains("orderId=order-1");
        assertThat(logs).contains("outcome=HTTP_ERROR");
        assertThat(logs).contains("httpStatus=500");
        // 결제키는 앞 6자만 노출, 나머지는 마스킹
        assertThat(logs).contains("paymentKeyMasked=test_p");
        assertThat(logs).doesNotContain("test_pk_123456789");
        // 비밀키/인증헤더는 절대 로그에 남지 않는다
        assertThat(logs).doesNotContain(SECRET_KEY);
    }

    @Test
    @DisplayName("cancel 실패 시 operation=CANCEL, orderId 미보유는 N/A 로 남긴다")
    void cancelFailureLogsOperationAndNaOrderId(CapturedOutput output) {
        MockRestServiceServer[] serverHolder = new MockRestServiceServer[1];
        TossPaymentClient client = clientBoundTo(serverHolder);
        serverHolder[0].expect(requestTo("/v1/payments/test_pk_9999/cancel")).andRespond(withServerError());

        assertThrows(PaymentGatewayException.class,
                () -> client.cancel("test_pk_9999", "reason", "KRW", "cancel:1"));

        serverHolder[0].verify();
        String logs = output.getOut();
        assertThat(logs).contains("event=TOSS_CALL_FAIL");
        assertThat(logs).contains("operation=CANCEL");
        assertThat(logs).contains("orderId=N/A");
        assertThat(logs).contains("idempotencyKey=cancel:1");
        assertThat(logs).doesNotContain(SECRET_KEY);
    }

    @Test
    @DisplayName("confirm/lookup/cancel breaker는 서로 열림 상태를 공유하지 않는다")
    void circuitBreakersAreIsolatedByOperation() {
        CircuitBreakerRegistry registry = CircuitBreakerRegistry.ofDefaults();
        MockRestServiceServer[] serverHolder = new MockRestServiceServer[1];
        TossPaymentClient client = clientBoundTo(serverHolder, registry);
        Resilience4jPaymentGatewayCircuitState circuitState =
                new Resilience4jPaymentGatewayCircuitState(registry);

        serverHolder[0].expect(requestTo("/v1/payments/pay-key"))
                .andRespond(withSuccess(
                        "{\"paymentKey\":\"pay-key\",\"orderId\":\"order-1\",\"status\":\"DONE\",\"method\":\"CARD\",\"totalAmount\":11000,\"currency\":\"KRW\"}",
                        MediaType.APPLICATION_JSON));
        serverHolder[0].expect(requestTo("/v1/payments/pay-key/cancel"))
                .andRespond(withSuccess(
                        "{\"paymentKey\":\"pay-key\",\"status\":\"CANCELED\",\"totalAmount\":11000,\"currency\":\"KRW\"}",
                        MediaType.APPLICATION_JSON));
        serverHolder[0].expect(requestTo("/v1/payments/pay-key/cancel"))
                .andRespond(withSuccess(
                        "{\"paymentKey\":\"pay-key\",\"status\":\"CANCELED\",\"totalAmount\":11000,\"currency\":\"KRW\"}",
                        MediaType.APPLICATION_JSON));

        registry.circuitBreaker(PaymentGatewayCircuitBreakers.CONFIRM).transitionToForcedOpenState();
        PaymentGatewayTemporarilyUnavailableException confirmBlocked =
                assertThrows(PaymentGatewayTemporarilyUnavailableException.class,
                        circuitState::acquireConfirmPermit);
        assertInstanceOf(CallNotPermittedException.class, confirmBlocked.getCause());
        assertEquals("DONE", client.getPaymentByPaymentKey("pay-key").status());
        assertEquals("CANCELED", client.cancel("pay-key", "reason", "KRW", "cancel:1").status());

        registry.circuitBreaker(PaymentGatewayCircuitBreakers.LOOKUP).transitionToForcedOpenState();
        PaymentGatewayException lookupBlocked = assertThrows(PaymentGatewayException.class,
                () -> client.getPaymentByPaymentKey("pay-key"));
        assertInstanceOf(CallNotPermittedException.class, lookupBlocked.getCause());
        assertEquals("CANCELED", client.cancel("pay-key", "reason", "KRW", "cancel:1").status());

        registry.circuitBreaker(PaymentGatewayCircuitBreakers.CANCEL).transitionToForcedOpenState();
        PaymentGatewayException cancelBlocked = assertThrows(PaymentGatewayException.class,
                () -> client.cancel("pay-key", "reason", "KRW", "cancel:1"));
        assertInstanceOf(CallNotPermittedException.class, cancelBlocked.getCause());

        assertEquals(CircuitBreaker.State.FORCED_OPEN,
                registry.circuitBreaker(PaymentGatewayCircuitBreakers.CONFIRM).getState());
        assertEquals(CircuitBreaker.State.FORCED_OPEN,
                registry.circuitBreaker(PaymentGatewayCircuitBreakers.LOOKUP).getState());
        assertEquals(CircuitBreaker.State.FORCED_OPEN,
                registry.circuitBreaker(PaymentGatewayCircuitBreakers.CANCEL).getState());
        serverHolder[0].verify();
    }

    @Test
    @DisplayName("PG 4xx 거절은 회로 실패율에 포함하지 않는다")
    void clientRejectionDoesNotIncreaseCircuitBreakerFailureRate() {
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .slidingWindowSize(2)
                .minimumNumberOfCalls(2)
                .failureRateThreshold(50)
                .ignoreExceptions(PaymentGatewayRejectedException.class)
                .build();
        CircuitBreakerRegistry registry = CircuitBreakerRegistry.of(config);
        MockRestServiceServer[] serverHolder = new MockRestServiceServer[1];
        TossPaymentClient client = clientBoundTo(serverHolder, registry);

        serverHolder[0].expect(requestTo("/v1/payments/pay-key"))
                .andRespond(withBadRequest());
        serverHolder[0].expect(requestTo("/v1/payments/pay-key"))
                .andRespond(withBadRequest());

        assertThrows(PaymentGatewayRejectedException.class,
                () -> client.getPaymentByPaymentKey("pay-key"));
        assertThrows(PaymentGatewayRejectedException.class,
                () -> client.getPaymentByPaymentKey("pay-key"));

        CircuitBreaker lookup = registry.circuitBreaker(PaymentGatewayCircuitBreakers.LOOKUP);
        assertEquals(CircuitBreaker.State.CLOSED, lookup.getState());
        assertEquals(0, lookup.getMetrics().getNumberOfFailedCalls());
        serverHolder[0].verify();
    }

    // "super-secret-toss-key:" 의 Base64. 운영 코드의 인코딩 로직을 복제하지 않도록 고정값으로 둔다.
    private static final String EXPECTED_BASIC_AUTH = "Basic c3VwZXItc2VjcmV0LXRvc3Mta2V5Og==";

    @Test
    @DisplayName("confirm 은 POST + Basic 인증 + Idempotency-Key + 승인 바디(paymentKey/orderId/amount)로 보낸다")
    void confirmSendsMethodHeadersAndBody() {
        MockRestServiceServer[] serverHolder = new MockRestServiceServer[1];
        TossPaymentClient client = clientBoundTo(serverHolder);
        serverHolder[0].expect(requestTo("/v1/payments/confirm"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", EXPECTED_BASIC_AUTH))
                .andExpect(header("Idempotency-Key", "confirm:order-1"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(content().json(
                        "{\"paymentKey\":\"test_pk_1\",\"orderId\":\"order-1\",\"amount\":11000}",
                        JsonCompareMode.STRICT))
                .andRespond(withSuccess(
                        "{\"paymentKey\":\"test_pk_1\",\"orderId\":\"order-1\",\"status\":\"DONE\",\"method\":\"CARD\",\"totalAmount\":11000,\"currency\":\"KRW\"}",
                        MediaType.APPLICATION_JSON));

        TossConfirmResponse response = client.confirm("test_pk_1", "order-1", 11000, "confirm:order-1");

        assertEquals("DONE", response.status());
        serverHolder[0].verify();
    }

    @Test
    @DisplayName("cancel 은 POST + Basic 인증 + 결정적 Idempotency-Key(cancel:{paymentId}) + 취소 바디(cancelReason/currency)로 보낸다")
    void cancelSendsMethodHeadersAndBody() {
        MockRestServiceServer[] serverHolder = new MockRestServiceServer[1];
        TossPaymentClient client = clientBoundTo(serverHolder);
        serverHolder[0].expect(requestTo("/v1/payments/test_pk_1/cancel"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", EXPECTED_BASIC_AUTH))
                .andExpect(header("Idempotency-Key", "cancel:1"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(content().json(
                        "{\"cancelReason\":\"고객 요청\",\"currency\":\"KRW\"}",
                        JsonCompareMode.STRICT))
                .andRespond(withSuccess(
                        "{\"paymentKey\":\"test_pk_1\",\"status\":\"CANCELED\",\"totalAmount\":11000,\"currency\":\"KRW\"}",
                        MediaType.APPLICATION_JSON));

        TossCancelResponse response = client.cancel("test_pk_1", "고객 요청", "KRW", "cancel:1");

        assertEquals("CANCELED", response.status());
        serverHolder[0].verify();
    }

    @Test
    @DisplayName("거래 조회: GET /v1/transactions 에 문서 형식(yyyy-MM-dd'T'HH:mm:ss) 기간·limit·startingAfter·Basic 인증을 보내고 Transaction 배열을 읽는다(#101)")
    void getTransactionsSendsDocumentedQueryAndParsesRows() {
        MockRestServiceServer[] serverHolder = new MockRestServiceServer[1];
        TossPaymentClient client = clientBoundTo(serverHolder);
        serverHolder[0].expect(requestTo("/v1/transactions?startDate=2026-12-05T00:00:00&endDate=2026-12-05T23:59:59&limit=100&startingAfter=tx-prev"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("Authorization", EXPECTED_BASIC_AUTH))
                .andRespond(withSuccess("""
                        [{"mId":"tosspayments","transactionKey":"tx-1","paymentKey":"pk-1","orderId":"order-1",
                          "method":"카드","customerKey":null,"useEscrow":false,"receiptUrl":"https://x",
                          "status":"CANCELED","transactionAt":"2026-12-05T15:37:45+09:00","currency":"KRW","amount":11000}]
                        """, MediaType.APPLICATION_JSON));

        java.util.List<com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayTransaction> rows =
                client.getTransactions(java.time.LocalDateTime.parse("2026-12-05T00:00:00"),
                        java.time.LocalDateTime.parse("2026-12-05T23:59:59"), "tx-prev", 100);

        assertEquals(1, rows.size());
        assertEquals("tx-1", rows.getFirst().transactionKey());
        assertEquals("pk-1", rows.getFirst().paymentKey());
        assertEquals("order-1", rows.getFirst().orderId());
        assertEquals(11000L, rows.getFirst().amount());
        assertEquals(com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayState.CANCELED, rows.getFirst().state());
        serverHolder[0].verify();
    }

    @Test
    @DisplayName("거래 조회: 첫 페이지(startingAfter 없음)는 startingAfter 를 보내지 않는다")
    void getTransactionsFirstPageOmitsCursor() {
        MockRestServiceServer[] serverHolder = new MockRestServiceServer[1];
        TossPaymentClient client = clientBoundTo(serverHolder);
        serverHolder[0].expect(requestTo("/v1/transactions?startDate=2026-12-05T00:00:00&endDate=2026-12-05T23:59:59&limit=50"))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));

        assertEquals(0, client.getTransactions(java.time.LocalDateTime.parse("2026-12-05T00:00:00"),
                java.time.LocalDateTime.parse("2026-12-05T23:59:59"), null, 50).size());
        serverHolder[0].verify();
    }
}
