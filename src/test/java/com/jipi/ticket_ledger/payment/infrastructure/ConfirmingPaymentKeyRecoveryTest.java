package com.jipi.ticket_ledger.payment.infrastructure;

import com.jipi.ticket_ledger.event.domain.Event;
import com.jipi.ticket_ledger.event.domain.Schedule;
import com.jipi.ticket_ledger.payment.application.PaymentPreparationService;
import com.jipi.ticket_ledger.payment.application.PaymentQueryService;
import com.jipi.ticket_ledger.payment.application.PaymentService;
import com.jipi.ticket_ledger.payment.application.cancel.PaymentCancelService;
import com.jipi.ticket_ledger.payment.application.confirm.PaymentConfirmService;
import com.jipi.ticket_ledger.payment.application.confirm.PaymentConfirmTransactionService;
import com.jipi.ticket_ledger.payment.application.confirm.PaymentConfirmValidator;
import com.jipi.ticket_ledger.payment.application.observability.PaymentRecoveryMetrics;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentEventOutbox;
import com.jipi.ticket_ledger.payment.application.recovery.PaymentRecoverySchedulerProperties;
import com.jipi.ticket_ledger.payment.application.recovery.PaymentRecoveryService;
import com.jipi.ticket_ledger.payment.application.recovery.PaymentRecoveryTransactionService;
import com.jipi.ticket_ledger.payment.domain.Payment;
import com.jipi.ticket_ledger.payment.domain.PaymentRepository;
import com.jipi.ticket_ledger.payment.domain.PaymentReviewReason;
import com.jipi.ticket_ledger.payment.domain.PaymentStatus;
import com.jipi.ticket_ledger.reservation.domain.Reservation;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroup;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroupStatus;
import com.jipi.ticket_ledger.reservation.domain.ReservationRepository;
import com.jipi.ticket_ledger.reservation.domain.ReservationStatus;
import com.jipi.ticket_ledger.seat.domain.Seat;
import com.jipi.ticket_ledger.seat.domain.SeatStatus;
import com.jipi.ticket_ledger.user.domain.User;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * #105 가짜·다른 주문의 paymentKey 로 CONFIRMING 과 좌석이 묶이지 않는지, 그러면서 승인됐을 수 있는 결제를 FAILED 로
 * 만들지 않는지 확인한다. 실제 TossPaymentClient 의 HTTP 응답 해석부터 승인·동기 재조회·스케줄러 보정까지 실제 서비스로 잇는다.
 * 스텁하지 않은 PG 요청이 나가면 바로 실패하므로, 취소·환불이나 다른 키 조회가 없다는 것도 함께 확인된다.
 */
class ConfirmingPaymentKeyRecoveryTest {

    private static final Instant NOW = Instant.parse("2026-12-13T00:00:00Z");
    private static final Long PAYMENT_ID = 10L;
    private static final Long GROUP_ID = 20L;
    private static final Long USER_ID = 30L;
    private static final String ORDER_ID = "order-105";
    private static final String KEY = "pay-key-105";
    private static final int AMOUNT = 11000;
    private static final String NOT_FOUND_PAYMENT = "{\"code\":\"NOT_FOUND_PAYMENT\",\"message\":\"존재하지 않는 결제 정보 입니다.\"}";
    private static final String NOT_FOUND_SESSION = "{\"code\":\"NOT_FOUND_PAYMENT_SESSION\",\"message\":\"결제 시간이 만료되어 결제 진행 데이터가 존재하지 않습니다.\"}";
    private static final String CONFIRM = "POST /v1/payments/confirm";
    private static final String LOOKUP_KEY = "GET /v1/payments/" + KEY;
    private static final String LOOKUP_ORDER = "GET /v1/payments/orders/" + ORDER_ID;

    private final PaymentRepository paymentRepository = mock(PaymentRepository.class);
    private final ReservationRepository reservationRepository = mock(ReservationRepository.class);
    private final PaymentEventOutbox outbox = mock(PaymentEventOutbox.class);
    private final MutableClock clock = new MutableClock(NOW);
    private final Map<String, Reply> pg = new HashMap<>();
    private final List<String> requests = new ArrayList<>();

    private PaymentService paymentService;
    private PaymentRecoveryService recoveryService;
    private Payment payment;
    private ReservationGroup group;
    private Reservation reservation;
    private Seat seat;

    private interface Reply {
        ClientHttpResponse get() throws IOException;
    }

    @BeforeEach
    void setUp() {
        RestClient restClient = RestClient.builder().requestInterceptor((request, body, execution) -> {
            String key = request.getMethod() + " " + request.getURI().getPath();
            requests.add(key);
            Reply reply = pg.get(key);
            if (reply == null) {
                throw new AssertionError("예상하지 않은 PG 요청: " + key);
            }
            return reply.get();
        }).build();
        CircuitBreakerRegistry registry = CircuitBreakerRegistry.ofDefaults();
        TossPaymentClient gateway = new TossPaymentClient(restClient, "test-secret", registry);
        Resilience4jPaymentGatewayCircuitState circuitState = new Resilience4jPaymentGatewayCircuitState(registry);

        PaymentConfirmService confirmService = new PaymentConfirmService(gateway, circuitState,
                new PaymentConfirmTransactionService(paymentRepository, reservationRepository,
                        new PaymentConfirmValidator(), outbox, clock));
        recoveryService = new PaymentRecoveryService(paymentRepository, gateway, circuitState,
                new PaymentRecoveryTransactionService(paymentRepository, reservationRepository, outbox, clock),
                mock(PaymentCancelService.class), mock(PaymentRecoveryMetrics.class),
                new PaymentRecoverySchedulerProperties(60_000L, 20, 60_000L, Duration.ofMinutes(40)), clock);
        paymentService = new PaymentService(mock(PaymentPreparationService.class),
                new PaymentQueryService(paymentRepository, reservationRepository),
                confirmService, mock(PaymentCancelService.class), recoveryService);

        User user = new User("user@test.com", "password", "테스터", NOW);
        ReflectionTestUtils.setField(user, "id", USER_ID);
        Event event = new Event("공연", "설명", "장소", NOW, NOW);
        Schedule schedule = new Schedule(event,
                LocalDateTime.of(2026, 12, 20, 19, 0), LocalDateTime.of(2026, 12, 20, 21, 0), NOW);
        seat = new Seat(schedule, "A-1", "VIP", 10000, NOW);
        seat.hold();
        group = new ReservationGroup(user, NOW.minusSeconds(60), NOW.plusSeconds(240));
        ReflectionTestUtils.setField(group, "id", GROUP_ID);
        reservation = new Reservation(seat, group, NOW.minusSeconds(60));
        payment = new Payment(group, 10000, NOW.minusSeconds(30), ORDER_ID);
        ReflectionTestUtils.setField(payment, "id", PAYMENT_ID);

        when(paymentRepository.findOwnerUserIdByOrderId(ORDER_ID)).thenReturn(Optional.of(USER_ID));
        when(paymentRepository.findByOrderId(ORDER_ID)).thenReturn(Optional.of(payment));
        when(paymentRepository.findByOrderIdForUpdate(ORDER_ID)).thenReturn(Optional.of(payment));
        when(paymentRepository.findById(PAYMENT_ID)).thenReturn(Optional.of(payment));
        when(paymentRepository.findByIdForUpdate(PAYMENT_ID)).thenReturn(Optional.of(payment));
        when(paymentRepository.findStaleConfirmingIds(any(), anyLong(), any())).thenReturn(List.of(PAYMENT_ID));
        when(reservationRepository.findByReservationGroupIdWithSeat(GROUP_ID)).thenReturn(List.of(reservation));
    }

    @ParameterizedTest(name = "승인 응답 {0}")
    @ValueSource(strings = {NOT_FOUND_PAYMENT, NOT_FOUND_SESSION})
    @DisplayName("가짜 paymentKey: 승인이 404 없는 결제·세션이고 조회도 404 NOT_FOUND_PAYMENT 면 바로 FAILED 로 끝내고 좌석을 푼다")
    void unknownPaymentKeyFailsAndReleasesSeat(String confirmBody) {
        pg.put(CONFIRM, error(404, confirmBody));
        pg.put(LOOKUP_KEY, error(404, NOT_FOUND_PAYMENT));
        pg.put(LOOKUP_ORDER, error(404, NOT_FOUND_PAYMENT));

        assertEquals(PaymentStatus.FAILED, confirm(KEY));

        assertFailedAndReleased();
    }

    @ParameterizedTest(name = "다른 주문 결제 상태 {0}")
    @MethodSource("otherOrderStatuses")
    @DisplayName("다른 주문의 paymentKey: 우리 결제만 FAILED 로 끝내고 좌석을 푼다. 그 결제는 취소·환불하지 않는다")
    void otherOrdersPaymentKeyFailsWithoutTouchingThatPayment(String otherStatus) {
        pg.put(CONFIRM, error(400, "{\"code\":\"ALREADY_PROCESSED_PAYMENT\",\"message\":\"이미 처리된 결제 입니다.\"}"));
        pg.put(LOOKUP_KEY, found("order-of-someone-else", otherStatus));
        pg.put(LOOKUP_ORDER, error(404, NOT_FOUND_PAYMENT));

        assertEquals(PaymentStatus.FAILED, confirm(KEY));

        assertFailedAndReleased();
        assertEquals(0, requests.stream().filter(request -> request.endsWith("/cancel")).count());
    }

    private static Stream<String> otherOrderStatuses() {
        return Stream.of("DONE", "IN_PROGRESS", "CANCELED", "NEW_UNKNOWN_STATUS");
    }

    @Test
    @DisplayName("CONFIRMING 재진입: 다른 paymentKey 면 PG 를 전혀 부르지 않고 409 로 거절하고 진행 중인 승인을 그대로 둔다")
    void reentryWithDifferentKeyIsRejectedWithoutPgCall() {
        leaveConfirmingByTimeout();
        requests.clear();

        assertThrows(IllegalStateException.class, () -> confirm("another-key"));

        assertEquals(List.of(), requests);
        assertStillConfirming();
        assertEquals(KEY, payment.getRequestedPaymentKey());
    }

    @Test
    @DisplayName("CONFIRMING 재진입: 같은 paymentKey 면 PG 승인을 다시 요청해 확정한다")
    void reentryWithSameKeyConfirms() {
        leaveConfirmingByTimeout();
        pg.put(CONFIRM, found(ORDER_ID, "DONE"));

        assertEquals(PaymentStatus.APPROVED, confirm(KEY));

        assertEquals(KEY, payment.getPaymentKey());
        assertEquals(SeatStatus.BOOKED, seat.getStatus());
    }

    @Test
    @DisplayName("CONFIRMING 재진입: 저장된 키가 없는 기존 행은 어떤 키로도 PG 를 부르지 않고 거절한다(보정이 orderId 로 수렴)")
    void reentryOnLegacyRowIsRejected() {
        legacyConfirming();

        assertThrows(IllegalStateException.class, () -> confirm(KEY));

        assertEquals(List.of(), requests);
        assertStillConfirming();
    }

    @Test
    @DisplayName("승인 타임아웃 직후 조회가 404 여도 승인 처리 중일 수 있어 FAILED 로 만들지 않고, 기다리는 시간(40분)이 지난 뒤에만 끝낸다")
    void notFoundAfterTimeoutWaitsUntilPaymentCannotBeApproved() {
        pg.put(CONFIRM, timeout());
        pg.put(LOOKUP_KEY, error(404, NOT_FOUND_PAYMENT));
        pg.put(LOOKUP_ORDER, error(404, NOT_FOUND_PAYMENT));

        assertEquals(PaymentStatus.CONFIRMING, confirm(KEY));
        assertStillConfirming();

        clock.set(NOW.plus(Duration.ofMinutes(40)).minusNanos(1));
        assertEquals(0, recoverBatch());
        assertStillConfirming();

        clock.set(NOW.plus(Duration.ofMinutes(40)));
        assertEquals(1, recoverBatch());
        assertFailedAndReleased();
    }

    private static Stream<Arguments> inconclusiveReplies() {
        return Stream.of(
                Arguments.of("401 인증 오류", error(401, "{\"code\":\"UNAUTHORIZED_KEY\",\"message\":\"\"}")),
                Arguments.of("403 반복 요청", error(403, "{\"code\":\"FORBIDDEN_CONSECUTIVE_REQUEST\",\"message\":\"\"}")),
                Arguments.of("429", error(429, "{\"code\":\"TOO_MANY_REQUESTS\",\"message\":\"\"}")),
                Arguments.of("500", error(500, "{\"code\":\"FAILED_PAYMENT_INTERNAL_SYSTEM_PROCESSING\",\"message\":\"\"}")),
                Arguments.of("404 다른 코드", error(404, "{\"code\":\"NOT_FOUND\",\"message\":\"존재하지 않는 정보 입니다.\"}")),
                Arguments.of("조회의 404 NOT_FOUND_PAYMENT_SESSION(승인 API 전용 코드)", error(404, NOT_FOUND_SESSION)),
                Arguments.of("404 빈 본문", error(404, "")),
                Arguments.of("404 JSON 아님", error(404, "<html>Not Found</html>")),
                Arguments.of("404 JSON 배열", error(404, "[]")),
                Arguments.of("404 아닌 상태의 NOT_FOUND_PAYMENT", error(400, NOT_FOUND_PAYMENT)),
                Arguments.of("타임아웃", timeout())
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("inconclusiveReplies")
    @DisplayName("PG 가 존재하지 않는다고 확정하지 않은 응답은 한 시간이 지나도 CONFIRMING·좌석 HELD 를 유지한다")
    void inconclusiveLookupNeverFailsPayment(String name, Reply reply) {
        pg.put(CONFIRM, reply);
        pg.put(LOOKUP_KEY, reply);
        pg.put(LOOKUP_ORDER, reply);

        assertEquals(PaymentStatus.CONFIRMING, confirm(KEY));
        clock.set(NOW.plus(Duration.ofHours(1)));
        assertEquals(0, recoverBatch());

        assertStillConfirming();
    }

    @Test
    @DisplayName("승인 API 가 404 라고 했어도 조회가 승인됨(DONE)이면 승인으로 확정한다(승인된 결제를 FAILED 로 만들지 않는다)")
    void approvedLookupWinsOverConfirmNotFound() {
        pg.put(CONFIRM, error(404, NOT_FOUND_PAYMENT));
        pg.put(LOOKUP_KEY, found(ORDER_ID, "DONE"));

        assertEquals(PaymentStatus.APPROVED, confirm(KEY));

        assertEquals(SeatStatus.BOOKED, seat.getStatus());
    }

    @Test
    @DisplayName("승인 API 가 404 라고 했어도 조회가 미확정(500)이면 CONFIRMING 을 유지한다")
    void confirmNotFoundAloneIsNotEnough() {
        pg.put(CONFIRM, error(404, NOT_FOUND_PAYMENT));
        pg.put(LOOKUP_KEY, error(500, ""));
        pg.put(LOOKUP_ORDER, error(500, ""));

        assertEquals(PaymentStatus.CONFIRMING, confirm(KEY));

        assertStillConfirming();
    }

    @Test
    @DisplayName("보정 스케줄러는 저장된 paymentKey 로 조회해 승인을 확정한다")
    void recoveryLooksUpBySavedKey() {
        leaveConfirmingByTimeout();
        requests.clear();
        pg.put(LOOKUP_KEY, found(ORDER_ID, "DONE"));

        assertEquals(1, recoverBatch());

        assertEquals(List.of(LOOKUP_KEY), requests);
        assertEquals(PaymentStatus.APPROVED, payment.getStatus());
    }

    @Test
    @DisplayName("저장된 키가 없는 기존 행은 orderId 로 조회하고, 404 여도 지금처럼 미확정으로 남긴다")
    void legacyRowKeepsOrderIdLookupAndStaysUnresolvedOnNotFound() {
        legacyConfirming();
        pg.put(LOOKUP_ORDER, error(404, NOT_FOUND_PAYMENT));
        clock.set(NOW.plus(Duration.ofHours(1)));

        assertEquals(0, recoverBatch());

        assertEquals(List.of(LOOKUP_ORDER), requests);
        assertStillConfirming();
    }

    @Test
    @DisplayName("저장된 키가 없는 기존 행의 주문 불일치는 지금처럼 CONFIRM_REVIEW 로 격리한다")
    void legacyRowOrderMismatchStillGoesToReview() {
        legacyConfirming();
        pg.put(LOOKUP_ORDER, found("order-of-someone-else", "DONE"));

        assertEquals(0, recoverBatch());

        assertEquals(PaymentStatus.CONFIRM_REVIEW, payment.getStatus());
        assertEquals(PaymentReviewReason.ORDER_ID_MISMATCH, payment.getReviewReason());
        assertEquals(SeatStatus.HELD, seat.getStatus());
    }

    private PaymentStatus confirm(String paymentKey) {
        return paymentService.confirmPaymentResult(paymentKey, ORDER_ID, AMOUNT, USER_ID).paymentStatus();
    }

    private int recoverBatch() {
        return recoveryService.reconcileStaleConfirmingPayments(Duration.ofMinutes(1), 20);
    }

    private void leaveConfirmingByTimeout() {
        pg.put(CONFIRM, timeout());
        pg.put(LOOKUP_KEY, timeout());
        pg.put(LOOKUP_ORDER, timeout());
        assertEquals(PaymentStatus.CONFIRMING, confirm(KEY));
    }

    /** V14 전에 CONFIRMING 으로 들어간 행: 요청한 결제키가 저장돼 있지 않다. */
    private void legacyConfirming() {
        ReflectionTestUtils.setField(payment, "status", PaymentStatus.CONFIRMING);
        ReflectionTestUtils.setField(payment, "confirmingAt", NOW);
    }

    private void assertFailedAndReleased() {
        assertEquals(PaymentStatus.FAILED, payment.getStatus());
        assertEquals(ReservationGroupStatus.EXPIRED, group.getStatus());
        assertEquals(ReservationStatus.EXPIRED, reservation.getStatus());
        assertEquals(SeatStatus.AVAILABLE, seat.getStatus());
        assertNull(payment.getPaymentKey());
    }

    private void assertStillConfirming() {
        assertEquals(PaymentStatus.CONFIRMING, payment.getStatus());
        assertEquals(ReservationGroupStatus.PENDING, group.getStatus());
        assertEquals(ReservationStatus.PENDING, reservation.getStatus());
        assertEquals(SeatStatus.HELD, seat.getStatus());
        // 검증 전 키는 유니크 컬럼(payment_key)에 넣지 않는다. 남의 정상 승인을 막을 수 있다.
        assertNull(payment.getPaymentKey());
    }

    private static Reply error(int status, String body) {
        return () -> response(status, body);
    }

    private static Reply found(String orderId, String status) {
        return () -> response(200, """
                {"paymentKey":"%s","orderId":"%s","status":"%s","method":"카드","totalAmount":%d,"balanceAmount":%d,"currency":"KRW"}
                """.formatted(KEY, orderId, status, AMOUNT, AMOUNT));
    }

    private static Reply timeout() {
        return () -> {
            throw new SocketTimeoutException("Read timed out");
        };
    }

    private static ClientHttpResponse response(int status, String body) {
        MockClientHttpResponse response = new MockClientHttpResponse(
                body.getBytes(StandardCharsets.UTF_8), HttpStatus.valueOf(status));
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        return response;
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        private MutableClock(Instant now) {
            this.now = now;
        }

        private void set(Instant now) {
            this.now = now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(now, zone);
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
