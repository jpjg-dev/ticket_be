package com.jipi.ticket_ledger.payment.application.cancel;

import com.jipi.ticket_ledger.event.domain.Event;
import com.jipi.ticket_ledger.event.domain.Schedule;
import com.jipi.ticket_ledger.global.exception.ForbiddenAccessException;
import com.jipi.ticket_ledger.payment.domain.Payment;
import com.jipi.ticket_ledger.payment.application.event.PaymentEventSource;
import com.jipi.ticket_ledger.payment.application.event.PaymentEvent;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentEventOutbox;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;

@ExtendWith(MockitoExtension.class)
class PaymentCancelTransactionServiceTest {

    private static final Long OWNER_ID = 100L;
    private static final Long PAYMENT_ID = 1L;
    private static final Instant NOW = Instant.parse("2026-09-09T00:00:00Z");

    @Mock
    private PaymentRepository paymentRepository;

    @Mock
    private ReservationRepository reservationRepository;

    @Mock
    private PaymentEventOutbox paymentEventOutbox;

    private PaymentCancelTransactionService transactionService;

    @BeforeEach
    void setUp() {
        transactionService = new PaymentCancelTransactionService(
                paymentRepository,
                reservationRepository,
                paymentEventOutbox,
                new RefundDeadlinePolicy(Duration.ofMinutes(5), "Asia/Seoul"),
                Clock.fixed(NOW, ZoneOffset.UTC)
        );
    }

    @Test
    @DisplayName("markCanceling: APPROVED 결제를 CANCELING 으로 마킹하고 스냅샷을 반환한다")
    void markCancelingFromApproved() {
        Reservation reservation = approvedReservation();
        Payment payment = approvedPayment(reservation);

        when(paymentRepository.findByIdForUpdate(PAYMENT_ID)).thenReturn(Optional.of(payment));
        when(reservationRepository.findByReservationGroupIdWithSeat(10L)).thenReturn(List.of(reservation));

        CancelingPaymentSnapshot snapshot = transactionService.markCanceling(PAYMENT_ID, OWNER_ID);

        assertEquals(PaymentStatus.CANCELING, payment.getStatus());
        assertEquals(NOW, payment.getCancelingAt());
        assertFalse(snapshot.alreadyCanceled());
        assertEquals("pay-key-1", snapshot.paymentKey());
        assertEquals(11000, snapshot.totalAmount());
        assertEquals("KRW", snapshot.currency());
        assertEquals(OWNER_ID, snapshot.ownerUserId());
    }

    @Test
    @DisplayName("markCanceling: 이미 CANCELED 면 멱등 종료 신호(alreadyCanceled)를 반환하고 상태를 유지한다")
    void markCancelingAlreadyCanceled() {
        Reservation reservation = approvedReservation();
        Payment payment = approvedPayment(reservation);
        payment.startCanceling(java.time.Instant.now());
        payment.cancel(java.time.Instant.now());

        when(paymentRepository.findByIdForUpdate(PAYMENT_ID)).thenReturn(Optional.of(payment));

        CancelingPaymentSnapshot snapshot = transactionService.markCanceling(PAYMENT_ID, OWNER_ID);

        assertTrue(snapshot.alreadyCanceled());
        assertEquals(PaymentStatus.CANCELED, payment.getStatus());
    }

    @Test
    @DisplayName("markCanceling: 이미 CANCELING(재진입)이면 추가 마킹 없이 스냅샷을 반환한다")
    void markCancelingReentry() {
        Reservation reservation = approvedReservation();
        Payment payment = approvedPayment(reservation);
        payment.startCanceling(java.time.Instant.now());
        java.time.Instant cancelingAtBefore = payment.getCancelingAt();

        when(paymentRepository.findByIdForUpdate(PAYMENT_ID)).thenReturn(Optional.of(payment));

        CancelingPaymentSnapshot snapshot = transactionService.markCanceling(PAYMENT_ID, OWNER_ID);

        assertFalse(snapshot.alreadyCanceled());
        assertEquals(PaymentStatus.CANCELING, payment.getStatus());
        assertEquals(cancelingAtBefore, payment.getCancelingAt());
    }

    @Test
    @DisplayName("markCanceling: READY 등 취소 불가 상태면 예외가 발생한다")
    void markCancelingRejectsReady() {
        Reservation reservation = approvedReservation();
        Payment payment = new Payment(reservation.getReservationGroup(), 10000, java.time.Instant.now(), "order-1", "KRW");
        ReflectionTestUtils.setField(payment, "id", PAYMENT_ID);
        ReflectionTestUtils.setField(payment, "paymentKey", "pay-key-1"); // status 는 READY, key 는 있지만 상태로 거절

        when(paymentRepository.findByIdForUpdate(PAYMENT_ID)).thenReturn(Optional.of(payment));

        assertThrows(IllegalStateException.class, () -> transactionService.markCanceling(PAYMENT_ID, OWNER_ID));
        assertEquals(PaymentStatus.READY, payment.getStatus());
    }

    @Test
    @DisplayName("markCanceling: paymentKey 가 없으면 예외가 발생한다")
    void markCancelingRejectsBlankPaymentKey() {
        Reservation reservation = approvedReservation();
        Payment payment = new Payment(reservation.getReservationGroup(), 10000, java.time.Instant.now(), "order-1", "KRW");
        ReflectionTestUtils.setField(payment, "id", PAYMENT_ID);
        ReflectionTestUtils.setField(payment, "status", PaymentStatus.APPROVED); // paymentKey 없는 APPROVED

        when(paymentRepository.findByIdForUpdate(PAYMENT_ID)).thenReturn(Optional.of(payment));

        assertThrows(IllegalStateException.class, () -> transactionService.markCanceling(PAYMENT_ID, OWNER_ID));
        assertEquals(PaymentStatus.APPROVED, payment.getStatus());
    }

    @Test
    @DisplayName("markCanceling: 소유자가 아니면 예외가 발생하고 상태를 변경하지 않는다")
    void markCancelingRejectsNonOwner() {
        Reservation reservation = approvedReservation();
        Payment payment = approvedPayment(reservation);

        when(paymentRepository.findByIdForUpdate(PAYMENT_ID)).thenReturn(Optional.of(payment));

        assertThrows(ForbiddenAccessException.class, () -> transactionService.markCanceling(PAYMENT_ID, 999L));
        assertEquals(PaymentStatus.APPROVED, payment.getStatus());
    }

    @Test
    @DisplayName("loadCancelingSnapshot: CANCELING 결제면 primitive 스냅샷을 정확히 반환한다")
    void loadCancelingSnapshotFromCanceling() {
        Reservation reservation = approvedReservation();
        Payment payment = approvedPayment(reservation);
        payment.startCanceling(java.time.Instant.now());

        when(paymentRepository.findById(PAYMENT_ID)).thenReturn(Optional.of(payment));

        CancelingPaymentSnapshot snapshot = transactionService.loadCancelingSnapshot(PAYMENT_ID);

        assertEquals(PAYMENT_ID, snapshot.paymentId());
        assertEquals("order-1", snapshot.orderId());
        assertEquals(reservation.getReservationGroup().getId(), snapshot.reservationGroupId());
        assertEquals("pay-key-1", snapshot.paymentKey());
        assertEquals(11000, snapshot.totalAmount());
        assertEquals("KRW", snapshot.currency());
        assertEquals(OWNER_ID, snapshot.ownerUserId());
        assertFalse(snapshot.alreadyCanceled());
    }

    @Test
    @DisplayName("loadCancelingSnapshot: CANCELING 이 아니면(APPROVED 등) null 을 반환한다")
    void loadCancelingSnapshotReturnsNullWhenNotCanceling() {
        Reservation reservation = approvedReservation();
        Payment payment = approvedPayment(reservation); // APPROVED, CANCELING 아님

        when(paymentRepository.findById(PAYMENT_ID)).thenReturn(Optional.of(payment));

        assertNull(transactionService.loadCancelingSnapshot(PAYMENT_ID));
    }

    @Test
    @DisplayName("applyDecision: FINALIZE 면 결제/그룹/예약/좌석을 함께 취소 확정한다")
    void applyDecisionFinalize() {
        Reservation reservation = approvedReservation();
        Payment payment = approvedPayment(reservation);
        payment.startCanceling(java.time.Instant.now());

        when(paymentRepository.findByIdForUpdate(PAYMENT_ID)).thenReturn(Optional.of(payment));
        when(reservationRepository.findByReservationGroupIdWithSeat(reservation.getReservationGroup().getId()))
                .thenReturn(List.of(reservation));

        boolean applied = transactionService.applyDecision(
                PAYMENT_ID,
                CancelDecision.finalizeCancel(),
                PaymentEventSource.NORMAL
        );

        assertTrue(applied);
        assertEquals(PaymentStatus.CANCELED, payment.getStatus());
        assertEquals(NOW, payment.getCanceledAt());
        assertEquals(ReservationGroupStatus.CANCELED, reservation.getReservationGroup().getStatus());
        assertEquals(ReservationStatus.CANCELED, reservation.getStatus());
        assertEquals(NOW, reservation.getCanceledAt());
        assertEquals(SeatStatus.AVAILABLE, reservation.getSeat().getStatus());
        verify(paymentEventOutbox).append(any(PaymentEvent.class));
    }

    @Test
    @DisplayName("applyDecision: 재락 시점에 CANCELING 이 아니면 no-op(멱등)")
    void applyDecisionNoopWhenNotCanceling() {
        Reservation reservation = approvedReservation();
        Payment payment = approvedPayment(reservation); // APPROVED, CANCELING 아님

        when(paymentRepository.findByIdForUpdate(PAYMENT_ID)).thenReturn(Optional.of(payment));

        boolean applied = transactionService.applyDecision(
                PAYMENT_ID,
                CancelDecision.finalizeCancel(),
                PaymentEventSource.NORMAL
        );

        assertFalse(applied);
        assertEquals(PaymentStatus.APPROVED, payment.getStatus());
        verify(paymentEventOutbox, never()).append(any());
    }

    @Test
    @DisplayName("applyDecision: HOLD_MANUAL(방어 분기, 정상 흐름에선 도달 불가)이면 무쓰기 false")
    void applyDecisionHoldManualNoWrite() {
        Reservation reservation = approvedReservation();
        Payment payment = approvedPayment(reservation);
        payment.startCanceling(java.time.Instant.now());

        when(paymentRepository.findByIdForUpdate(PAYMENT_ID)).thenReturn(Optional.of(payment));

        boolean applied = transactionService.applyDecision(
                PAYMENT_ID,
                CancelDecision.holdManual(PaymentReviewReason.PG_RESPONSE_MISMATCH),
                PaymentEventSource.NORMAL
        );

        assertFalse(applied);
        assertEquals(PaymentStatus.CANCELING, payment.getStatus());
        assertEquals(ReservationGroupStatus.CONFIRMED, reservation.getReservationGroup().getStatus());
        assertEquals(SeatStatus.BOOKED, reservation.getSeat().getStatus());
    }

    @Test
    @DisplayName("holdForReview: 락 후 CANCELING 이면 CANCEL_REVIEW 로 전이하고 예약·좌석·Outbox 는 그대로 둔다")
    void holdForReviewMovesCancelingToReview() {
        Reservation reservation = approvedReservation();
        Payment payment = approvedPayment(reservation);
        payment.startCanceling(NOW);
        when(paymentRepository.findByIdForUpdate(PAYMENT_ID)).thenReturn(Optional.of(payment));

        boolean held = transactionService.holdForReview(PAYMENT_ID, PaymentReviewReason.PG_RESPONSE_MISMATCH);

        assertTrue(held);
        assertEquals(PaymentStatus.CANCEL_REVIEW, payment.getStatus());
        assertEquals(PaymentReviewReason.PG_RESPONSE_MISMATCH, payment.getReviewReason());
        assertEquals(ReservationGroupStatus.CONFIRMED, reservation.getReservationGroup().getStatus());
        assertEquals(ReservationStatus.CONFIRMED, reservation.getStatus());
        assertEquals(SeatStatus.BOOKED, reservation.getSeat().getStatus());
        verify(paymentEventOutbox, never()).append(any());
    }

    @Test
    @DisplayName("holdForReview: 락 후 CANCELING 이 아니면 무쓰기 false")
    void holdForReviewNoopWhenNotCanceling() {
        Reservation reservation = approvedReservation();
        Payment payment = approvedPayment(reservation); // APPROVED
        when(paymentRepository.findByIdForUpdate(PAYMENT_ID)).thenReturn(Optional.of(payment));

        assertFalse(transactionService.holdForReview(PAYMENT_ID, PaymentReviewReason.PG_RESPONSE_MISMATCH));
        assertEquals(PaymentStatus.APPROVED, payment.getStatus());
    }

    @Test
    @DisplayName("holdForReview: 결제가 없으면 false")
    void holdForReviewNoopWhenMissing() {
        when(paymentRepository.findByIdForUpdate(PAYMENT_ID)).thenReturn(Optional.empty());

        assertFalse(transactionService.holdForReview(PAYMENT_ID, PaymentReviewReason.UNKNOWN_PG_STATUS));
    }

    // 공연 시작은 서비스 타임존(Asia/Seoul) 벽시계 2026-12-20 19:00 = 10:00Z. 마감은 5분 전인 09:55Z 다.
    private static final LocalDateTime SHOW_START = LocalDateTime.of(2026, 12, 20, 19, 0);
    private static final Instant REFUND_DEADLINE = Instant.parse("2026-12-20T09:55:00Z");

    @Test
    @DisplayName("#107 환불 마감: 공연 시작 5분 1초 전이면 취소를 시작한다")
    void refundAllowedJustBeforeDeadline() {
        Payment payment = approvedPaymentForShow();

        serviceAt(REFUND_DEADLINE.minusSeconds(1)).markCanceling(PAYMENT_ID, OWNER_ID);

        assertEquals(PaymentStatus.CANCELING, payment.getStatus());
    }

    @ParameterizedTest(name = "마감 {0}초 뒤")
    @ValueSource(longs = {0, 1, 299, 300, 3600, 86_400})
    @DisplayName("#107 환불 마감: 정확히 5분 전부터 공연 시작 뒤까지 거절하고 결제·예매·좌석을 바꾸지 않는다")
    void refundRejectedFromDeadline(long secondsAfterDeadline) {
        Payment payment = approvedPaymentForShow();
        PaymentCancelTransactionService service = serviceAt(REFUND_DEADLINE.plusSeconds(secondsAfterDeadline));

        IllegalStateException rejected = assertThrows(IllegalStateException.class,
                () -> service.markCanceling(PAYMENT_ID, OWNER_ID));

        assertEquals("공연 시작 5분 전부터는 환불할 수 없습니다.", rejected.getMessage());
        assertEquals(PaymentStatus.APPROVED, payment.getStatus());
        assertNull(payment.getCancelingAt());
        assertEquals(ReservationGroupStatus.CONFIRMED, payment.getReservationGroup().getStatus());
    }

    @Test
    @DisplayName("#107 환불 마감: 마감 전에 시작한 취소(CANCELING)의 재진입은 공연이 시작됐어도 끝까지 진행한다")
    void deadlineDoesNotApplyToCancelingReentry() {
        Payment payment = approvedPaymentForShow();
        payment.startCanceling(REFUND_DEADLINE.minusSeconds(60));

        CancelingPaymentSnapshot snapshot =
                serviceAt(REFUND_DEADLINE.plusSeconds(3600)).markCanceling(PAYMENT_ID, OWNER_ID);

        assertFalse(snapshot.alreadyCanceled());
        assertEquals(PaymentStatus.CANCELING, payment.getStatus());
    }

    @Test
    @DisplayName("#107 환불 마감: 이미 CANCELED 인 결제의 멱등 응답은 공연이 시작됐어도 그대로다")
    void deadlineDoesNotApplyToAlreadyCanceled() {
        Payment payment = approvedPaymentForShow();
        payment.startCanceling(REFUND_DEADLINE.minusSeconds(60));
        payment.cancel(REFUND_DEADLINE.minusSeconds(50));

        assertTrue(serviceAt(REFUND_DEADLINE.plusSeconds(3600)).markCanceling(PAYMENT_ID, OWNER_ID).alreadyCanceled());
    }

    @Test
    @DisplayName("#107 환불 마감: 남의 결제는 마감 뒤에도 마감 안내가 아니라 403 이다")
    void ownerCheckComesBeforeDeadline() {
        approvedPaymentForShow();

        assertThrows(ForbiddenAccessException.class,
                () -> serviceAt(REFUND_DEADLINE.plusSeconds(60)).markCanceling(PAYMENT_ID, 999L));
    }

    private PaymentCancelTransactionService serviceAt(Instant now) {
        return new PaymentCancelTransactionService(
                paymentRepository, reservationRepository, paymentEventOutbox,
                new RefundDeadlinePolicy(Duration.ofMinutes(5), "Asia/Seoul"), Clock.fixed(now, ZoneOffset.UTC));
    }

    private Payment approvedPaymentForShow() {
        Reservation reservation = approvedReservation();
        Payment payment = approvedPayment(reservation);
        when(paymentRepository.findByIdForUpdate(PAYMENT_ID)).thenReturn(Optional.of(payment));
        lenient().when(reservationRepository.findByReservationGroupIdWithSeat(10L)).thenReturn(List.of(reservation));
        return payment;
    }

    private Reservation approvedReservation() {
        User owner = new User("owner@test.com", "password", "소유자", LocalDateTime.now());
        ReflectionTestUtils.setField(owner, "id", OWNER_ID);
        ReservationGroup group = new ReservationGroup(owner, NOW, NOW.plusSeconds(300));
        ReflectionTestUtils.setField(group, "id", 10L);

        Event event = new Event("공연", "설명", "장소", LocalDateTime.now(), LocalDateTime.now());
        Schedule schedule = new Schedule(event, SHOW_START, SHOW_START.plusHours(2), LocalDateTime.now());
        Seat seat = new Seat(schedule, "A-1", "VIP", 100000, LocalDateTime.now());
        seat.hold();
        seat.book();

        Reservation reservation = new Reservation(seat, group, NOW);
        reservation.confirm();
        group.confirm();
        return reservation;
    }

    private Payment approvedPayment(Reservation reservation) {
        Payment payment = new Payment(reservation.getReservationGroup(), 10000, NOW, "order-1", "KRW");
        ReflectionTestUtils.setField(payment, "id", PAYMENT_ID);
        payment.confirming("pay-key", NOW);
        payment.approve("pay-key-1", "CARD", "DONE", NOW);
        return payment;
    }
}
