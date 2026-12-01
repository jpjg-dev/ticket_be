package com.jipi.ticket_ledger.payment.presentation;

import com.jipi.ticket_ledger.auth.infrastructure.JwtTokenProvider;
import com.jipi.ticket_ledger.global.observability.JdbcBorrowerRoleContext;
import com.jipi.ticket_ledger.global.exception.ForbiddenAccessException;
import com.jipi.ticket_ledger.global.exception.GlobalExceptionHandler;
import com.jipi.ticket_ledger.global.security.CsrfOriginFilter;
import com.jipi.ticket_ledger.event.domain.Event;
import com.jipi.ticket_ledger.event.domain.Schedule;
import com.jipi.ticket_ledger.payment.application.PaymentService;
import com.jipi.ticket_ledger.payment.application.model.PaymentStatusResult;
import com.jipi.ticket_ledger.payment.application.model.ReadyPaymentResult;
import com.jipi.ticket_ledger.payment.application.recovery.PaymentRecoveryService;
import com.jipi.ticket_ledger.payment.domain.Payment;
import com.jipi.ticket_ledger.payment.domain.PaymentStatus;
import com.jipi.ticket_ledger.payment.presentation.dto.PaymentFailRedirectRequest;
import com.jipi.ticket_ledger.reservation.domain.Reservation;
import com.jipi.ticket_ledger.reservation.domain.ReservationStatus;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroup;
import com.jipi.ticket_ledger.seat.domain.Seat;
import com.jipi.ticket_ledger.seat.domain.SeatStatus;
import com.jipi.ticket_ledger.user.domain.User;
import com.jipi.ticket_ledger.user.domain.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = PaymentApiController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import(GlobalExceptionHandler.class)
class PaymentApiControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private PaymentService paymentService;

    @MockitoBean
    private PaymentRecoveryService paymentRecoveryService;

    @MockitoBean
    private JwtTokenProvider jwtTokenProvider;

    @MockitoBean
    private JdbcBorrowerRoleContext borrowerRoleContext;

    @MockitoBean
    private CsrfOriginFilter csrfOriginFilter;

    @MockitoBean
    private UserRepository userRepository;

    @BeforeEach
    void authenticateOwner() {
        authenticate(100L);
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("결제 준비 성공 시 200과 결제 응답을 반환한다")
    void readyPaymentSuccess() throws Exception {
        when(paymentService.readyPaymentResult(1L, 100L)).thenReturn(new ReadyPaymentResult(
                1L, "order-1", 110000, 100000, 10000, "테스트 공연 A-1", "KRW"));

        mockMvc.perform(post("/api/v1/payments/ready")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reservationGroupId\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentId").value(1L))
                .andExpect(jsonPath("$.orderId").value("order-1"))
                .andExpect(jsonPath("$.amount").value(110000))
                .andExpect(jsonPath("$.currency").value("KRW"));
    }

    @Test
    @DisplayName("결제 승인 확인 성공 시 200을 반환한다")
    void confirmPaymentSuccess() throws Exception {
        when(paymentService.confirmPaymentResult(anyString(), anyString(), anyInt(), eq(100L))).thenReturn(
                new PaymentStatusResult(1L, "order-1", PaymentStatus.APPROVED,
                        ReservationStatus.CONFIRMED, SeatStatus.BOOKED));

        mockMvc.perform(post("/api/v1/payments/confirm")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "paymentKey": "pay-key",
                                  "orderId": "order-1",
                                  "amount": 110000
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentStatus").value("APPROVED"))
                .andExpect(jsonPath("$.reservationStatus").value("CONFIRMED"))
                .andExpect(jsonPath("$.seatStatus").value("BOOKED"));
    }

    @Test
    @DisplayName("결제 상태 조회 성공 시 200과 현재 상태를 반환한다")
    void getPaymentStatusSuccess() throws Exception {
        when(paymentService.getPaymentStatusResult(1L, 100L)).thenReturn(
                new PaymentStatusResult(1L, "order-1", PaymentStatus.APPROVED,
                        ReservationStatus.CONFIRMED, SeatStatus.BOOKED));

        mockMvc.perform(get("/api/v1/payments/1/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentStatus").value("APPROVED"))
                .andExpect(jsonPath("$.reservationStatus").value("CONFIRMED"))
                .andExpect(jsonPath("$.seatStatus").value("BOOKED"));
    }

    @Test
    @DisplayName("다른 사용자의 예매로 결제를 준비하면 403을 반환한다")
    void readyPaymentForbidden() throws Exception {
        authenticate(200L);
        doThrow(new ForbiddenAccessException("잘못된 접근 입니다."))
                .when(paymentService).readyPaymentResult(1L, 200L);

        mockMvc.perform(post("/api/v1/payments/ready")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reservationGroupId\":1}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    @DisplayName("다른 사용자의 주문을 승인하면 403을 반환하고 동기 재조회(reconcile)를 타지 않는다")
    void confirmPaymentForbidden() throws Exception {
        doThrow(new ForbiddenAccessException("잘못된 접근 입니다."))
                .when(paymentService).confirmPaymentResult("pay-key", "order-1", 110000, 100L);

        mockMvc.perform(post("/api/v1/payments/confirm")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"paymentKey": "pay-key", "orderId": "order-1", "amount": 110000}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        verifyNoInteractions(paymentRecoveryService);
    }

    @Test
    @DisplayName("다른 사용자의 결제 상태를 조회하면 403을 반환한다")
    void getPaymentStatusForbidden() throws Exception {
        authenticate(200L);
        doThrow(new ForbiddenAccessException("잘못된 접근 입니다."))
                .when(paymentService).getPaymentStatusResult(1L, 200L);

        mockMvc.perform(get("/api/v1/payments/1/status"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    @DisplayName("결제 취소 성공 시 200을 반환한다")
    void cancelPaymentSuccess() throws Exception {
        when(paymentService.cancelPayment(eq(1L), eq("사용자 요청 취소"), eq(100L)))
                .thenReturn(PaymentStatus.CANCELED);

        mockMvc.perform(post("/api/v1/payments/1/cancel")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"cancelReason\":\"사용자 요청 취소\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentId").value(1))
                .andExpect(jsonPath("$.paymentStatus").value("CANCELED"));
    }

    @Test
    @DisplayName("PG 미확정 취소는 200과 CANCELING을 반환한다")
    void cancelPaymentPending() throws Exception {
        when(paymentService.cancelPayment(anyLong(), anyString(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(PaymentStatus.CANCELING);

        mockMvc.perform(post("/api/v1/payments/1/cancel")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"cancelReason\":\"사용자 요청 취소\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentStatus").value("CANCELING"));
    }

    @Test
    @DisplayName("잘못된 상태 전이는 409를 반환한다")
    void cancelPaymentConflict() throws Exception {
        doThrow(new IllegalStateException("승인된 결제만 취소할 수 있습니다."))
                .when(paymentService).cancelPayment(anyLong(), anyString(), org.mockito.ArgumentMatchers.any());

        mockMvc.perform(post("/api/v1/payments/1/cancel")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"cancelReason\":\"사용자 요청 취소\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ILLEGAL_STATE"));
    }

    @Test
    @DisplayName("소유자가 아니면 403을 반환한다")
    void cancelPaymentForbidden() throws Exception {
        doThrow(new ForbiddenAccessException("잘못된 접근 입니다."))
                .when(paymentService).cancelPayment(anyLong(), anyString(), org.mockito.ArgumentMatchers.any());

        mockMvc.perform(post("/api/v1/payments/1/cancel")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"cancelReason\":\"사용자 요청 취소\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    @DisplayName("결제 실패 리다이렉트 기록 성공 시 200을 반환한다")
    void failRedirectRecordSuccess() throws Exception {
        mockMvc.perform(post("/api/v1/payments/fail-redirect")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "orderId": "order-1",
                                  "code": "PAY_PROCESS_ABORTED",
                                  "message": "결제가 실패했습니다."
                                }
                                """))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("취소 사유가 비었거나(blank) 200자를 넘거나 바디 형식이 다르면 400, 서비스는 호출하지 않는다")
    void cancelPaymentRejectsInvalidReason() throws Exception {
        for (String body : List.of(
                "{\"cancelReason\":\"   \"}",
                "{\"cancelReason\":\"\u3000\u2003\"}", // 유니코드 공백만 — 검증 전에 strip 되어 blank 로 거부
                "{}",
                "{\"cancelReason\":\"" + "가".repeat(201) + "\"}",
                "\"사용자 요청 취소\"")) {
            mockMvc.perform(post("/api/v1/payments/1/cancel")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest());
        }
        verifyNoInteractions(paymentService);
    }

    @Test
    @DisplayName("결제 실패 리다이렉트: 필드 길이 상한을 넘으면 400")
    void failRedirectRejectsOversizedFields() throws Exception {
        for (String body : List.of(
                "{\"orderId\":\"" + "o".repeat(101) + "\"}",
                "{\"code\":\"" + "c".repeat(101) + "\"}",
                "{\"message\":\"" + "m".repeat(501) + "\"}")) {
            mockMvc.perform(post("/api/v1/payments/fail-redirect")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest());
        }
    }

    @Test
    @DisplayName("결제 실패 리다이렉트: 알 수 없는 필드는 무시하고, 로그용 값은 개행·제어문자를 지운다")
    void failRedirectIgnoresUnknownFieldsAndSanitizesForLog() throws Exception {
        mockMvc.perform(post("/api/v1/payments/fail-redirect")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":\"order-1\",\"message\":\"line1\\nevent=FAKE\",\"extra\":\"x\"}"))
                .andExpect(status().isOk());

        assertEquals("line1 event=FAKE", PaymentFailRedirectRequest.sanitize("line1\nevent=FAKE", "N/A"));
        assertEquals("a b", PaymentFailRedirectRequest.sanitize("a\r\tb", "N/A"));
        assertEquals("N/A", PaymentFailRedirectRequest.sanitize(" \n ", "N/A"));
        assertEquals("N/A", PaymentFailRedirectRequest.sanitize(null, "N/A"));
        // C1 제어(NEL)·줄/문단 구분자·방향 제어 문자도 공백으로 바뀐다.
        assertEquals("a b c d", PaymentFailRedirectRequest.sanitize("a\u0085b\u2028c\u202Ed", "N/A"));
    }
    private PaymentFixture createReadyPayment() {
        LocalDateTime now = LocalDateTime.now();
        java.time.Instant occurredAt = java.time.Instant.now();
        Event event = new Event("테스트 공연", "설명", "테스트홀", now, now);
        Schedule schedule = new Schedule(event, now.plusDays(1), now.plusDays(1).plusHours(2), now);
        Seat seat = new Seat(schedule, "A-1", "VIP", 100000, now);
        seat.hold();
        User user = new User("ready@test.com", "pw", "유저", now);
        ReservationGroup reservationGroup = new ReservationGroup(user, occurredAt, occurredAt.plusSeconds(300));
        org.springframework.test.util.ReflectionTestUtils.setField(reservationGroup, "id", 1L);
        Reservation reservation = new Reservation(user, seat, reservationGroup, occurredAt, reservationGroup.getExpiresAt());
        Payment payment = new Payment(reservationGroup, 100000, occurredAt, "order-1", "KRW");

        org.springframework.test.util.ReflectionTestUtils.setField(payment, "id", 1L);
        return new PaymentFixture(payment, List.of(reservation));
    }

    private PaymentFixture createApprovedPayment() {
        PaymentFixture fixture = createReadyPayment();
        Payment payment = fixture.payment();
        payment.confirming(java.time.Instant.now());
        payment.approve("pay-key", "CARD", "DONE", java.time.Instant.now());
        fixture.reservations().forEach(reservation -> {
            reservation.confirm();
            reservation.getSeat().book();
        });
        return fixture;
    }

    private record PaymentFixture(Payment payment, List<Reservation> reservations) {
    }

    private void authenticate(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(userId, null));
    }
}
