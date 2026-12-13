package com.jipi.ticket_ledger.payment.application.recovery;

import com.jipi.ticket_ledger.event.domain.Event;
import com.jipi.ticket_ledger.event.domain.Schedule;
import com.jipi.ticket_ledger.payment.application.cancel.PaymentCancelService;
import com.jipi.ticket_ledger.payment.application.confirm.PaymentConfirmService;
import com.jipi.ticket_ledger.payment.application.confirm.PaymentConfirmTransactionService;
import com.jipi.ticket_ledger.payment.application.confirm.PaymentConfirmValidator;
import com.jipi.ticket_ledger.payment.application.observability.PaymentRecoveryMetrics;
import com.jipi.ticket_ledger.payment.application.PaymentPreparationService;
import com.jipi.ticket_ledger.payment.application.PaymentQueryService;
import com.jipi.ticket_ledger.payment.application.PaymentService;
import com.jipi.ticket_ledger.payment.application.event.PaymentEvent;
import com.jipi.ticket_ledger.payment.presentation.PaymentApiController;
import com.jipi.ticket_ledger.payment.presentation.dto.ConfirmPaymentRequest;
import com.jipi.ticket_ledger.payment.presentation.dto.ConfirmPaymentResponse;
import com.jipi.ticket_ledger.payment.application.event.PaymentEventSource;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentEventOutbox;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGateway;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayCircuitState;
import com.jipi.ticket_ledger.payment.domain.Payment;
import com.jipi.ticket_ledger.payment.domain.PaymentRepository;
import com.jipi.ticket_ledger.payment.domain.PaymentStatus;
import com.jipi.ticket_ledger.payment.infrastructure.TossPaymentLookupResponse;
import com.jipi.ticket_ledger.reservation.application.ReservationExpirationTransactionService;
import com.jipi.ticket_ledger.reservation.domain.Reservation;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroup;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroupRepository;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroupStatus;
import com.jipi.ticket_ledger.reservation.domain.ReservationRepository;
import com.jipi.ticket_ledger.reservation.domain.ReservationStatus;
import com.jipi.ticket_ledger.seat.domain.Seat;
import com.jipi.ticket_ledger.seat.domain.SeatStatus;
import com.jipi.ticket_ledger.user.domain.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #88 좌석 보류 유효 판단의 일관성. 결제 성공 인정 시점은 승인 요청 진입(READY → CONFIRMING)이고,
 * 진입 뒤에는 보류 시간(expiresAt)이 지나도 좌석을 보호한다. 만료 보호(만료 스케줄러)·정상 승인(applyApproved)·
 * 보정(스냅샷·APPROVE 재검증)이 같은 입력에 같은 판단을 내리는지, 보정과 재시도 승인이 겹쳐도
 * "PG 환불 + 내부 APPROVED" 조합이 나오지 않는지 mock 으로 순서를 고정해 확인한다.
 */
class SeatHoldPolicyConsistencyTest {

    private static final Instant NOW = Instant.parse("2026-12-03T00:00:00Z");
    private static final Long PAYMENT_ID = 10L;
    private static final Long GROUP_ID = 20L;
    private static final String ORDER_ID = "order-88";
    private static final String PAYMENT_KEY = "pay-key-88";
    private static final Long USER_ID = 30L;

    private final PaymentRepository paymentRepository = mock(PaymentRepository.class);
    private final ReservationRepository reservationRepository = mock(ReservationRepository.class);
    private final ReservationGroupRepository reservationGroupRepository = mock(ReservationGroupRepository.class);
    private final PaymentEventOutbox paymentEventOutbox = mock(PaymentEventOutbox.class);
    private final PaymentGateway paymentGateway = mock(PaymentGateway.class);
    private final PaymentGatewayCircuitState circuitState = mock(PaymentGatewayCircuitState.class);
    private final PaymentGatewayCircuitState.ConfirmCallPermit permit = mock(PaymentGatewayCircuitState.ConfirmCallPermit.class);
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    private ReservationExpirationTransactionService expirationService;
    private PaymentConfirmTransactionService confirmTransactionService;
    private PaymentConfirmService confirmService;
    private PaymentRecoveryTransactionService recoveryTransactionService;
    private PaymentRecoveryService recoveryService;

    private Payment payment;
    private ReservationGroup group;
    private Reservation reservation;
    private Seat seat;

    @BeforeEach
    void setUp() {
        expirationService = new ReservationExpirationTransactionService(
                reservationRepository, paymentRepository, reservationGroupRepository, clock);
        confirmTransactionService = new PaymentConfirmTransactionService(
                paymentRepository, reservationRepository, new PaymentConfirmValidator(), paymentEventOutbox, clock);
        when(circuitState.acquireConfirmPermit()).thenReturn(permit);
        when(permit.execute(any())).thenAnswer(invocation -> ((Supplier<?>) invocation.getArgument(0)).get());
        confirmService = new PaymentConfirmService(paymentGateway, circuitState, confirmTransactionService);
        recoveryTransactionService = new PaymentRecoveryTransactionService(
                paymentRepository, reservationRepository, paymentEventOutbox, clock);
        recoveryService = new PaymentRecoveryService(paymentRepository, paymentGateway, circuitState,
                recoveryTransactionService, mock(PaymentCancelService.class), mock(PaymentRecoveryMetrics.class),
                new PaymentRecoverySchedulerProperties(60_000L, 20, 60_000L, java.time.Duration.ofMinutes(30)), clock);
    }

    /** 보류 시간이 이미 지났고(만료 60초 전), 승인 요청 진입(CONFIRMING)은 그 전에 일어난 결제. */
    private void confirmingAfterHoldExpiry() {
        User user = new User("user@test.com", "password", "테스터", NOW);
        Event event = new Event("공연", "설명", "장소", NOW, NOW);
        Schedule schedule = new Schedule(event,
                LocalDateTime.of(2026, 12, 10, 19, 0), LocalDateTime.of(2026, 12, 10, 21, 0), NOW);
        seat = new Seat(schedule, "A-1", "VIP", 10000, NOW);
        seat.hold();
        group = new ReservationGroup(user, NOW.minusSeconds(360), NOW.minusSeconds(60));
        ReflectionTestUtils.setField(group, "id", GROUP_ID);
        reservation = new Reservation(seat, group, NOW.minusSeconds(360));
        payment = new Payment(group, 10000, NOW.minusSeconds(300), ORDER_ID);
        ReflectionTestUtils.setField(payment, "id", PAYMENT_ID);
        payment.confirming(PAYMENT_KEY, NOW.minusSeconds(120));
        assertTrue(group.isExpiredAt(NOW));

        when(paymentRepository.findById(PAYMENT_ID)).thenAnswer(invocation -> Optional.of(payment));
        when(paymentRepository.findByIdForUpdate(PAYMENT_ID)).thenAnswer(invocation -> Optional.of(payment));
        when(paymentRepository.findByOrderId(ORDER_ID)).thenAnswer(invocation -> Optional.of(payment));
        when(paymentRepository.findByOrderIdForUpdate(ORDER_ID)).thenAnswer(invocation -> Optional.of(payment));
        when(paymentRepository.findByReservationGroupIdForUpdate(GROUP_ID)).thenAnswer(invocation -> Optional.of(payment));
        when(reservationGroupRepository.findByIdForUpdate(GROUP_ID)).thenAnswer(invocation -> Optional.of(group));
        when(reservationRepository.findByReservationGroupIdWithSeat(GROUP_ID)).thenAnswer(invocation -> List.of(reservation));
    }

    private TossPaymentLookupResponse done(int amount) {
        return new TossPaymentLookupResponse(PAYMENT_KEY, ORDER_ID, "DONE", "CARD", amount, "KRW");
    }

    @Test
    @DisplayName("보류 시간 지남 + 좌석 HELD: 만료 보호는 건너뛰고, 보정 스냅샷은 보류 유효, 정상 승인은 확정 — 세 경로가 같은 판단")
    void threePathsAgreeWhenSeatHeldAfterExpiry() {
        confirmingAfterHoldExpiry();

        // 만료 보호: CONFIRMING 은 만료 스케줄러가 건드리지 않는다(PaymentStatus.blocksReservationExpiry).
        assertEquals(0, expirationService.expireGroup(GROUP_ID, "SCHEDULER"));
        assertTrue(payment.getStatus().blocksReservationExpiry());
        assertEquals(ReservationGroupStatus.PENDING, group.getStatus());

        // 보정: 스냅샷이 보류 유효로 보고, PG DONE + 일치면 APPROVE.
        RecoverySnapshot snapshot = recoveryTransactionService.loadRecoverySnapshot(PAYMENT_ID);
        assertTrue(snapshot.reservationHeld());
        assertEquals(RecoveryAction.APPROVE, RecoveryPolicy.decide(snapshot, done(payment.totalAmountWithVat())).action());

        // 정상 승인(CONFIRMING 재진입 → 같은 멱등키 PG 재호출 → 확정)도 같은 판단으로 승인한다.
        when(paymentGateway.confirm(PAYMENT_KEY, ORDER_ID, payment.totalAmountWithVat(), "confirm:" + ORDER_ID))
                .thenReturn(done(payment.totalAmountWithVat()));
        Payment approved = confirmService.confirm(PAYMENT_KEY, ORDER_ID, payment.totalAmountWithVat());

        assertEquals(PaymentStatus.APPROVED, approved.getStatus());
        assertEquals(ReservationGroupStatus.CONFIRMED, group.getStatus());
        assertEquals(ReservationStatus.CONFIRMED, reservation.getStatus());
        assertEquals(SeatStatus.BOOKED, seat.getStatus());
        verify(paymentGateway, never()).cancel(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("좌석이 실제로 HELD 가 아니면: 보정 스냅샷은 보류 무효(환불 분기), 정상 승인은 확정하지 않고 CONFIRMING 유지 — 같은 판단")
    void threePathsAgreeWhenSeatNotHeld() {
        confirmingAfterHoldExpiry();
        seat.release(); // 정상 흐름에선 없는 드리프트

        RecoverySnapshot snapshot = recoveryTransactionService.loadRecoverySnapshot(PAYMENT_ID);
        assertFalse(snapshot.reservationHeld());
        assertEquals(RecoveryAction.REFUND_THEN_FAIL,
                RecoveryPolicy.decide(snapshot, done(payment.totalAmountWithVat())).action());

        when(paymentGateway.confirm(PAYMENT_KEY, ORDER_ID, payment.totalAmountWithVat(), "confirm:" + ORDER_ID))
                .thenReturn(done(payment.totalAmountWithVat()));
        assertThrows(IllegalStateException.class,
                () -> confirmService.confirm(PAYMENT_KEY, ORDER_ID, payment.totalAmountWithVat()));
        // applyApproved 의 보류 확인이 빠지면 approve·group.confirm 이 먼저 실행돼 아래 상태가 바뀐다.
        assertEquals(PaymentStatus.CONFIRMING, payment.getStatus());
        assertEquals(ReservationGroupStatus.PENDING, group.getStatus());
        assertEquals(ReservationStatus.PENDING, reservation.getStatus());
        assertEquals(SeatStatus.AVAILABLE, seat.getStatus());
        verify(paymentEventOutbox, never()).append(any());
    }

    @Test
    @DisplayName("#88 경합: 보정이 PG 를 조회하는 사이 재시도 승인이 먼저 확정해도, 보정은 환불하지 않고 NOOP — 'PG 환불 + 내부 APPROVED' 없음")
    void recoveryDoesNotRefundWhenRetryApprovesInBetween() {
        confirmingAfterHoldExpiry();
        int amount = payment.totalAmountWithVat();
        when(paymentGateway.confirm(PAYMENT_KEY, ORDER_ID, amount, "confirm:" + ORDER_ID)).thenReturn(done(amount));
        // 보정의 스냅샷(CONFIRMING, 보류 유효) 직후, PG 조회 사이에 사용자의 재시도 승인이 끼어든다.
        when(paymentGateway.getPaymentByPaymentKey(PAYMENT_KEY)).thenAnswer(invocation -> {
            confirmService.confirm(PAYMENT_KEY, ORDER_ID, amount);
            return done(amount);
        });

        RecoveryOutcome outcome = recoveryService.recover(PAYMENT_ID);

        assertEquals(RecoveryOutcome.NOOP_NOT_CONFIRMING, outcome);
        assertEquals(PaymentStatus.APPROVED, payment.getStatus());
        assertEquals(SeatStatus.BOOKED, seat.getStatus());
        verify(paymentGateway, never()).cancel(anyString(), anyString(), anyString(), anyString());
        verify(paymentEventOutbox, times(1)).append(any());
    }

    @Test
    @DisplayName("#88 경합(반대 순서): 보정이 먼저 승인하면 재시도 승인은 이미 승인된 결제를 그대로 돌려준다 — 환불 없음")
    void retryAfterRecoveryApprovalIsIdempotent() {
        confirmingAfterHoldExpiry();
        int amount = payment.totalAmountWithVat();
        when(paymentGateway.getPaymentByPaymentKey(PAYMENT_KEY)).thenReturn(done(amount));

        assertEquals(RecoveryOutcome.APPROVED, recoveryService.recover(PAYMENT_ID));
        Payment retried = confirmService.confirm(PAYMENT_KEY, ORDER_ID, amount);

        assertEquals(PaymentStatus.APPROVED, retried.getStatus());
        assertEquals(SeatStatus.BOOKED, seat.getStatus());
        verify(paymentGateway, never()).confirm(anyString(), anyString(), any(), anyString());
        verify(paymentGateway, never()).cancel(anyString(), anyString(), anyString(), anyString());
        verify(paymentEventOutbox, times(1)).append(any());
    }

    @Test
    @DisplayName("금액 불일치: 보정은 환불하지 않고 CONFIRM_REVIEW(PG_AMOUNT_MISMATCH)로 격리하고 좌석은 HELD 로 둔다")
    void amountMismatchIsHeldForReviewWithoutRefund() {
        confirmingAfterHoldExpiry();
        when(paymentGateway.getPaymentByPaymentKey(PAYMENT_KEY)).thenReturn(done(payment.totalAmountWithVat() + 1));

        RecoveryOutcome outcome = recoveryService.recover(PAYMENT_ID);

        assertEquals(RecoveryOutcome.HELD_MANUAL, outcome);
        assertEquals(PaymentStatus.CONFIRM_REVIEW, payment.getStatus());
        assertEquals(com.jipi.ticket_ledger.payment.domain.PaymentReviewReason.PG_AMOUNT_MISMATCH, payment.getReviewReason());
        assertEquals(SeatStatus.HELD, seat.getStatus());
        verify(paymentGateway, never()).cancel(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("보정 APPROVE 의 부수효과: 보류 시간이 지난 CONFIRMING 을 승인 확정하고 RECOVERY 이벤트를 1회 남기며 PG 취소는 없다")
    void recoveryApproveAfterHoldExpiryHasFullSideEffects() {
        confirmingAfterHoldExpiry();
        when(paymentGateway.getPaymentByPaymentKey(PAYMENT_KEY)).thenReturn(done(payment.totalAmountWithVat()));

        RecoveryOutcome outcome = recoveryService.recover(PAYMENT_ID);

        assertEquals(RecoveryOutcome.APPROVED, outcome);
        assertEquals(PaymentStatus.APPROVED, payment.getStatus());
        assertEquals(PAYMENT_KEY, payment.getPaymentKey());
        assertEquals(ReservationGroupStatus.CONFIRMED, group.getStatus());
        assertEquals(ReservationStatus.CONFIRMED, reservation.getStatus());
        assertEquals(SeatStatus.BOOKED, seat.getStatus());
        ArgumentCaptor<PaymentEvent> event = ArgumentCaptor.forClass(PaymentEvent.class);
        verify(paymentEventOutbox, times(1)).append(event.capture());
        assertEquals(PaymentEventSource.RECOVERY, event.getValue().source());
        verify(paymentGateway, never()).cancel(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("좌석 유실 방어 분기: 환불(멱등키 cancel:{id}) 후 결제 FAILED, 아직 보류 상태인 그룹·예약만 EXPIRED, 이미 풀린 좌석은 그대로")
    void seatUnavailableRefundThenFailTransitionsOnlyHeldEntities() {
        confirmingAfterHoldExpiry();
        seat.release(); // 드리프트: CONFIRMING 인데 좌석이 AVAILABLE
        when(paymentGateway.getPaymentByPaymentKey(PAYMENT_KEY)).thenReturn(done(payment.totalAmountWithVat()));

        RecoveryOutcome outcome = recoveryService.recover(PAYMENT_ID);

        assertEquals(RecoveryOutcome.REFUNDED_FAILED, outcome);
        verify(paymentGateway, times(1)).cancel(PAYMENT_KEY, "SEAT_UNAVAILABLE", "KRW", "cancel:" + PAYMENT_ID);
        assertEquals(PaymentStatus.FAILED, payment.getStatus());
        assertEquals(ReservationGroupStatus.EXPIRED, group.getStatus());
        assertEquals(ReservationStatus.EXPIRED, reservation.getStatus());
        assertEquals(SeatStatus.AVAILABLE, seat.getStatus());
        verify(paymentEventOutbox, never()).append(any());
    }

    @ParameterizedTest(name = "만료 시각 = now {0}ns")
    @ValueSource(longs = {-1, 0})
    @DisplayName("승인 요청 진입 경계: 보류 시간이 now 이전이거나 정확히 now 면 READY 에서 거절 — CONFIRMING 미진입, PG 미호출")
    void entryRejectedAtOrAfterHoldExpiry(long expiresOffsetNanos) {
        readyWithHoldUntil(NOW.plusNanos(expiresOffsetNanos));

        assertThrows(IllegalStateException.class,
                () -> confirmService.confirm(PAYMENT_KEY, ORDER_ID, payment.totalAmountWithVat()));

        assertEquals(PaymentStatus.READY, payment.getStatus());
        assertEquals(SeatStatus.HELD, seat.getStatus());
        verify(paymentGateway, never()).confirm(anyString(), anyString(), any(), anyString());
    }

    @Test
    @DisplayName("승인 요청 진입 경계: 보류 시간이 now 보다 1ns 뒤면 진입해 PG 승인 후 확정된다")
    void entryAcceptedJustBeforeHoldExpiry() {
        readyWithHoldUntil(NOW.plusNanos(1));
        int amount = payment.totalAmountWithVat();
        when(paymentGateway.confirm(PAYMENT_KEY, ORDER_ID, amount, "confirm:" + ORDER_ID)).thenReturn(done(amount));

        Payment approved = confirmService.confirm(PAYMENT_KEY, ORDER_ID, amount);

        assertEquals(PaymentStatus.APPROVED, approved.getStatus());
        assertEquals(SeatStatus.BOOKED, seat.getStatus());
        verify(paymentGateway, times(1)).confirm(PAYMENT_KEY, ORDER_ID, amount, "confirm:" + ORDER_ID);
    }

    @Test
    @DisplayName("금액 불일치 격리는 이벤트를 남기지 않고 예약·그룹을 건드리지 않는다")
    void amountMismatchLeavesReservationUntouched() {
        confirmingAfterHoldExpiry();
        when(paymentGateway.getPaymentByPaymentKey(PAYMENT_KEY)).thenReturn(done(payment.totalAmountWithVat() + 1));

        recoveryService.recover(PAYMENT_ID);

        assertEquals(ReservationGroupStatus.PENDING, group.getStatus());
        assertEquals(ReservationStatus.PENDING, reservation.getStatus());
        verify(paymentEventOutbox, never()).append(any());
    }

    /** 아직 승인 요청 전(READY)이고 보류 시간이 expiresAt 까지인 결제. */
    private void readyWithHoldUntil(Instant expiresAt) {
        User user = new User("user@test.com", "password", "테스터", NOW);
        ReflectionTestUtils.setField(user, "id", USER_ID);
        Event event = new Event("공연", "설명", "장소", NOW, NOW);
        Schedule schedule = new Schedule(event,
                LocalDateTime.of(2026, 12, 10, 19, 0), LocalDateTime.of(2026, 12, 10, 21, 0), NOW);
        seat = new Seat(schedule, "A-1", "VIP", 10000, NOW);
        seat.hold();
        group = new ReservationGroup(user, NOW.minusSeconds(300), expiresAt);
        ReflectionTestUtils.setField(group, "id", GROUP_ID);
        reservation = new Reservation(seat, group, NOW.minusSeconds(300));
        payment = new Payment(group, 10000, NOW.minusSeconds(200), ORDER_ID);
        ReflectionTestUtils.setField(payment, "id", PAYMENT_ID);
        when(paymentRepository.findByOrderId(ORDER_ID)).thenAnswer(invocation -> Optional.of(payment));
        when(paymentRepository.findByOrderIdForUpdate(ORDER_ID)).thenAnswer(invocation -> Optional.of(payment));
        when(paymentRepository.findById(PAYMENT_ID)).thenAnswer(invocation -> Optional.of(payment));
        when(paymentRepository.findByIdForUpdate(PAYMENT_ID)).thenAnswer(invocation -> Optional.of(payment));
        when(paymentRepository.findOwnerUserIdByOrderId(ORDER_ID)).thenReturn(Optional.of(USER_ID));
        when(reservationRepository.findByReservationGroupIdWithSeat(GROUP_ID)).thenAnswer(invocation -> List.of(reservation));
    }

    @ParameterizedTest(name = "PG 조회 {0}")
    @ValueSource(strings = {"DONE", "CANCELED"})
    @DisplayName("리뷰 필수1: 우리 예약이 이미 PENDING 이 아니고 좌석을 다른 예약이 HELD 로 잡았으면, 결제 실패 처리가 그 좌석을 풀지 않는다(환불·FAIL 두 경로)")
    void failAndReleaseDoesNotReleaseSomeoneElsesHold(String pgStatus) {
        confirmingAfterHoldExpiry();
        reservation.expire();   // 우리 예약은 이미 끝났고
        seat.release();
        seat.hold();            // 다른 예약이 같은 좌석을 다시 HELD 로 잡은 상태
        when(paymentGateway.getPaymentByPaymentKey(PAYMENT_KEY)).thenReturn(
                new TossPaymentLookupResponse(PAYMENT_KEY, ORDER_ID, pgStatus, "CARD", payment.totalAmountWithVat(), "KRW"));

        RecoveryOutcome outcome = recoveryService.recover(PAYMENT_ID);

        assertEquals(PaymentStatus.FAILED, payment.getStatus());
        assertEquals(ReservationGroupStatus.EXPIRED, group.getStatus());
        assertEquals(ReservationStatus.EXPIRED, reservation.getStatus());
        assertEquals(SeatStatus.HELD, seat.getStatus()); // 다른 사람의 보류는 그대로
        if (pgStatus.equals("DONE")) {
            assertEquals(RecoveryOutcome.REFUNDED_FAILED, outcome);
            verify(paymentGateway, times(1)).cancel(PAYMENT_KEY, "SEAT_UNAVAILABLE", "KRW", "cancel:" + PAYMENT_ID);
        } else {
            assertEquals(RecoveryOutcome.FAILED_RELEASED, outcome);
            verify(paymentGateway, never()).cancel(anyString(), anyString(), anyString(), anyString());
        }
    }

    @Test
    @DisplayName("결제 실패 처리: 그룹·예약이 이미 만료된 드리프트면 결제만 FAILED 로 두고 나머지 전이는 건너뛴다(예외로 CONFIRMING 에 갇히지 않음)")
    void failAndReleaseSkipsAlreadyExpiredGroup() {
        confirmingAfterHoldExpiry();
        reservation.expire();
        seat.release();
        group.expire();
        when(paymentGateway.getPaymentByPaymentKey(PAYMENT_KEY)).thenReturn(
                new TossPaymentLookupResponse(PAYMENT_KEY, ORDER_ID, "CANCELED", "CARD", payment.totalAmountWithVat(), "KRW"));

        RecoveryOutcome outcome = recoveryService.recover(PAYMENT_ID);

        assertEquals(RecoveryOutcome.FAILED_RELEASED, outcome);
        assertEquals(PaymentStatus.FAILED, payment.getStatus());
        assertEquals(ReservationGroupStatus.EXPIRED, group.getStatus());
        assertEquals(ReservationStatus.EXPIRED, reservation.getStatus());
        assertEquals(SeatStatus.AVAILABLE, seat.getStatus());
    }

    @Test
    @DisplayName("리뷰 필수3: PG 승인 성공 → applyApproved 거절(보류 무효) → 컨트롤러 catch → 동기 재조회가 환불(cancel:{id} 1회) → FAILED 응답")
    void controllerReconcilesRejectedApprovalIntoRefund() {
        readyWithHoldUntil(NOW.plusSeconds(300));
        seat.release(); // 드리프트: 예약 PENDING 인데 좌석이 HELD 가 아니다(진입 검증은 통과)
        int amount = payment.totalAmountWithVat();
        when(paymentGateway.confirm(PAYMENT_KEY, ORDER_ID, amount, "confirm:" + ORDER_ID)).thenReturn(done(amount));
        when(paymentGateway.getPaymentByPaymentKey(PAYMENT_KEY)).thenReturn(done(amount));
        PaymentApiController controller = new PaymentApiController(
                new PaymentService(mock(PaymentPreparationService.class),
                        new PaymentQueryService(paymentRepository, reservationRepository),
                        confirmService, mock(com.jipi.ticket_ledger.payment.application.cancel.PaymentCancelService.class),
                        recoveryService));

        ConfirmPaymentResponse response = controller.confirmPayment(new ConfirmPaymentRequest(PAYMENT_KEY, ORDER_ID, amount), USER_ID);

        assertEquals(PaymentStatus.FAILED, response.paymentStatus());
        assertEquals(PaymentStatus.FAILED, payment.getStatus());
        verify(paymentGateway, times(1)).confirm(PAYMENT_KEY, ORDER_ID, amount, "confirm:" + ORDER_ID);
        verify(paymentGateway, times(1)).cancel(PAYMENT_KEY, "SEAT_UNAVAILABLE", "KRW", "cancel:" + PAYMENT_ID);
        verify(paymentEventOutbox, never()).append(any());
    }
}
