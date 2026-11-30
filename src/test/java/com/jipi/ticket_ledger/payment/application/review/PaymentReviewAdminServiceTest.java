package com.jipi.ticket_ledger.payment.application.review;

import com.jipi.ticket_ledger.event.domain.Event;
import com.jipi.ticket_ledger.event.domain.Schedule;
import com.jipi.ticket_ledger.global.exception.ForbiddenAccessException;
import com.jipi.ticket_ledger.payment.application.event.PaymentEvent;
import com.jipi.ticket_ledger.payment.application.event.PaymentEventSource;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentEventOutbox;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentManualResolutionAuditStore;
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
import jakarta.persistence.EntityNotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PaymentReviewAdminServiceTest {

    private static final Instant NOW = Instant.parse("2026-11-30T00:00:00Z");
    private static final Long PAYMENT_ID = 10L;
    private static final Long GROUP_ID = 20L;
    private static final Long ADMIN_ID = 1L;

    @Mock
    private PaymentRepository paymentRepository;

    @Mock
    private ReservationRepository reservationRepository;

    @Mock
    private PaymentEventOutbox paymentEventOutbox;

    @Mock
    private PaymentManualResolutionAuditStore auditStore;

    private PaymentReviewAdminService service;

    @BeforeEach
    void setUp() {
        service = new PaymentReviewAdminService(
                paymentRepository, reservationRepository, paymentEventOutbox, auditStore,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    @DisplayName("resolve CONFIRM_REVIEW: FAILED / EXPIRED / EXPIRED / HELD→AVAILABLE, Outbox 없음, 감사 1건")
    void resolveConfirmReview() {
        Fixture fixture = confirmReviewFixture();
        when(paymentRepository.findByIdForUpdate(PAYMENT_ID)).thenReturn(Optional.of(fixture.payment()));
        when(reservationRepository.findByReservationGroupIdWithSeat(GROUP_ID)).thenReturn(List.of(fixture.reservation()));

        PaymentManualResolution result = service.resolve(PAYMENT_ID, ADMIN_ID, "PG 미승인 확인");

        assertEquals(PaymentStatus.CONFIRM_REVIEW, result.fromStatus());
        assertEquals(PaymentStatus.FAILED, result.toStatus());
        assertEquals(PaymentStatus.FAILED, fixture.payment().getStatus());
        assertEquals(ReservationGroupStatus.EXPIRED, fixture.payment().getReservationGroup().getStatus());
        assertEquals(ReservationStatus.EXPIRED, fixture.reservation().getStatus());
        assertEquals(SeatStatus.AVAILABLE, fixture.reservation().getSeat().getStatus());
        verify(paymentEventOutbox, never()).append(any());

        ArgumentCaptor<PaymentManualResolution> captor = ArgumentCaptor.forClass(PaymentManualResolution.class);
        verify(auditStore).record(captor.capture());
        assertEquals(new PaymentManualResolution(PAYMENT_ID, PaymentStatus.CONFIRM_REVIEW, PaymentStatus.FAILED,
                PaymentReviewReason.ORDER_ID_MISMATCH, ADMIN_ID, "PG 미승인 확인", NOW), captor.getValue());
    }

    @Test
    @DisplayName("resolve CANCEL_REVIEW: CANCELED / CANCELED / CANCELED / BOOKED→AVAILABLE + PaymentCanceled(MANUAL)")
    void resolveCancelReview() {
        Fixture fixture = cancelReviewFixture();
        when(paymentRepository.findByIdForUpdate(PAYMENT_ID)).thenReturn(Optional.of(fixture.payment()));
        when(reservationRepository.findByReservationGroupIdWithSeat(GROUP_ID)).thenReturn(List.of(fixture.reservation()));

        PaymentManualResolution result = service.resolve(PAYMENT_ID, ADMIN_ID, "토스 콘솔 전액 환불 확인");

        assertEquals(PaymentStatus.CANCEL_REVIEW, result.fromStatus());
        assertEquals(PaymentStatus.CANCELED, result.toStatus());
        assertEquals(PaymentStatus.CANCELED, fixture.payment().getStatus());
        assertEquals(NOW, fixture.payment().getCanceledAt());
        assertEquals(ReservationGroupStatus.CANCELED, fixture.payment().getReservationGroup().getStatus());
        assertEquals(ReservationStatus.CANCELED, fixture.reservation().getStatus());
        assertEquals(SeatStatus.AVAILABLE, fixture.reservation().getSeat().getStatus());

        ArgumentCaptor<PaymentEvent> eventCaptor = ArgumentCaptor.forClass(PaymentEvent.class);
        verify(paymentEventOutbox).append(eventCaptor.capture());
        assertEquals("PaymentCanceled", eventCaptor.getValue().eventType());
        assertEquals(PaymentEventSource.MANUAL, eventCaptor.getValue().source());
        verify(auditStore).record(any(PaymentManualResolution.class));
    }

    @Test
    @DisplayName("resolve: REVIEW 상태가 아니면 IllegalStateException(409), 예약 조회·감사·Outbox 없음")
    void resolveRejectsNonReview() {
        Fixture fixture = confirmReviewFixture();
        fixture.payment().failFromReview(); // 이미 처리됨(FAILED)
        when(paymentRepository.findByIdForUpdate(PAYMENT_ID)).thenReturn(Optional.of(fixture.payment()));

        assertThrows(IllegalStateException.class, () -> service.resolve(PAYMENT_ID, ADMIN_ID, "재호출"));

        verify(reservationRepository, never()).findByReservationGroupIdWithSeat(any());
        verify(auditStore, never()).record(any());
        verify(paymentEventOutbox, never()).append(any());
    }

    @Test
    @DisplayName("resolve: 결제가 없으면 EntityNotFoundException(404)")
    void resolveMissingPayment() {
        when(paymentRepository.findByIdForUpdate(PAYMENT_ID)).thenReturn(Optional.empty());

        assertThrows(EntityNotFoundException.class, () -> service.resolve(PAYMENT_ID, ADMIN_ID, "사유"));
        verify(auditStore, never()).record(any());
    }

    @Test
    @DisplayName("resolve: 사유가 비었거나 200자를 넘으면 IllegalArgumentException(400), 결제를 조회하지 않는다")
    void resolveRejectsInvalidReason() {
        assertThrows(IllegalArgumentException.class, () -> service.resolve(PAYMENT_ID, ADMIN_ID, " "));
        assertThrows(IllegalArgumentException.class, () -> service.resolve(PAYMENT_ID, ADMIN_ID, null));
        assertThrows(IllegalArgumentException.class, () -> service.resolve(PAYMENT_ID, ADMIN_ID, "a".repeat(201)));
        verifyNoInteractions(paymentRepository, auditStore);
    }

    @Test
    @DisplayName("resolve: 관리자 식별자가 없으면 ForbiddenAccessException(403)")
    void resolveRequiresAdminId() {
        assertThrows(ForbiddenAccessException.class, () -> service.resolve(PAYMENT_ID, null, "사유"));
        verifyNoInteractions(paymentRepository, auditStore);
    }

    @Test
    @DisplayName("findReviews: REVIEW 두 상태를 최대 100건 조회하고 진입 시각·VAT 포함 금액으로 매핑한다")
    void findReviewsMapsItems() {
        Fixture confirmReview = confirmReviewFixture();
        Fixture cancelReview = cancelReviewFixture();
        // 취소 확인을 먼저 돌려줘도 진입 시각(confirm=NOW-300 < cancel=NOW-120) 순으로 합쳐진다.
        when(paymentRepository.findByStatusOrderByCancelingAtAscIdAsc(PaymentStatus.CANCEL_REVIEW, PageRequest.of(0, 100)))
                .thenReturn(List.of(cancelReview.payment()));
        when(paymentRepository.findByStatusOrderByConfirmingAtAscIdAsc(PaymentStatus.CONFIRM_REVIEW, PageRequest.of(0, 100)))
                .thenReturn(List.of(confirmReview.payment()));

        List<PaymentReviewItem> items = service.findReviews();

        assertEquals(2, items.size());
        assertEquals(new PaymentReviewItem(PAYMENT_ID, "order-review", PaymentStatus.CONFIRM_REVIEW,
                PaymentReviewReason.ORDER_ID_MISMATCH, NOW.minusSeconds(300), 110000), items.get(0));
        assertEquals(PaymentStatus.CANCEL_REVIEW, items.get(1).status());
        assertEquals(NOW.minusSeconds(120), items.get(1).grayZoneEnteredAt());
        assertEquals(PaymentReviewReason.PG_RESPONSE_MISMATCH, items.get(1).reviewReason());
    }

    private Fixture confirmReviewFixture() {
        User user = user();
        ReservationGroup group = new ReservationGroup(user, NOW.minusSeconds(600), NOW.minusSeconds(60));
        ReflectionTestUtils.setField(group, "id", GROUP_ID);
        Seat seat = seat();
        seat.hold();
        Reservation reservation = new Reservation(user, seat, group, NOW.minusSeconds(600), NOW.minusSeconds(60));
        Payment payment = new Payment(group, 100000, NOW.minusSeconds(600), "order-review", "KRW");
        ReflectionTestUtils.setField(payment, "id", PAYMENT_ID);
        payment.confirming(NOW.minusSeconds(300));
        payment.holdForConfirmReview(PaymentReviewReason.ORDER_ID_MISMATCH);
        return new Fixture(payment, reservation);
    }

    private Fixture cancelReviewFixture() {
        User user = user();
        ReservationGroup group = new ReservationGroup(user, NOW.minusSeconds(900), NOW.plusSeconds(300));
        ReflectionTestUtils.setField(group, "id", GROUP_ID);
        Seat seat = seat();
        seat.hold();
        seat.book();
        Reservation reservation = new Reservation(user, seat, group, NOW.minusSeconds(900), NOW.plusSeconds(300));
        reservation.confirm();
        group.confirm();
        Payment payment = new Payment(group, 100000, NOW.minusSeconds(900), "order-cancel-review", "KRW");
        ReflectionTestUtils.setField(payment, "id", PAYMENT_ID);
        payment.confirming(NOW.minusSeconds(800));
        payment.approve("pay-key-review", "CARD", "DONE", NOW.minusSeconds(790));
        payment.startCanceling(NOW.minusSeconds(120));
        payment.holdForCancelReview(PaymentReviewReason.PG_RESPONSE_MISMATCH);
        return new Fixture(payment, reservation);
    }

    private User user() {
        User user = new User("owner@test.com", "password", "소유자", LocalDateTime.now());
        ReflectionTestUtils.setField(user, "id", 100L);
        return user;
    }

    private Seat seat() {
        Event event = new Event("공연", "설명", "장소", LocalDateTime.now(), LocalDateTime.now());
        Schedule schedule = new Schedule(event, LocalDateTime.now().plusDays(1),
                LocalDateTime.now().plusDays(1).plusHours(2), LocalDateTime.now());
        return new Seat(schedule, "A-1", "VIP", 100000, LocalDateTime.now());
    }

    private record Fixture(Payment payment, Reservation reservation) {
    }
}
