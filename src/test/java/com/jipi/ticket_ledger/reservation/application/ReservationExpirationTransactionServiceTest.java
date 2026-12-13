package com.jipi.ticket_ledger.reservation.application;

import com.jipi.ticket_ledger.event.domain.Event;
import com.jipi.ticket_ledger.event.domain.Schedule;
import com.jipi.ticket_ledger.payment.domain.Payment;
import com.jipi.ticket_ledger.payment.domain.PaymentRepository;
import com.jipi.ticket_ledger.payment.domain.PaymentReviewReason;
import com.jipi.ticket_ledger.payment.domain.PaymentStatus;
import com.jipi.ticket_ledger.reservation.domain.Reservation;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroup;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroupRepository;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroupStatus;
import com.jipi.ticket_ledger.reservation.domain.ReservationRepository;
import com.jipi.ticket_ledger.reservation.domain.ReservationStatus;
import com.jipi.ticket_ledger.seat.domain.Seat;
import com.jipi.ticket_ledger.seat.domain.SeatStatus;
import com.jipi.ticket_ledger.user.domain.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ReservationExpirationTransactionServiceTest {

    @Mock
    private ReservationRepository reservationRepository;

    @Mock
    private PaymentRepository paymentRepository;

    @Mock
    private ReservationGroupRepository reservationGroupRepository;

    @Spy
    private Clock clock = Clock.systemDefaultZone();

    @InjectMocks
    private ReservationExpirationTransactionService transactionService;

    @Test
    @DisplayName("expireGroup: 예약, 좌석, READY 결제를 함께 만료 처리한다")
    void expiresReservationGroup() {
        Fixture fixture = createFixture(3L);
        prepare(fixture);

        int expiredCount = transactionService.expireGroup(3L, "SCHEDULER");

        assertEquals(2, expiredCount);
        assertEquals(ReservationGroupStatus.EXPIRED, fixture.group().getStatus());
        assertEquals(PaymentStatus.FAILED, fixture.payment().getStatus());
        assertEquals(ReservationStatus.EXPIRED, fixture.reservations().getFirst().getStatus());
        assertEquals(SeatStatus.AVAILABLE, fixture.reservations().getFirst().getSeat().getStatus());
    }

    @Test
    @DisplayName("expireGroup: Payment, ReservationGroup 순서로 락을 획득한다")
    void locksPaymentBeforeReservationGroup() {
        Fixture fixture = createFixture(13L);
        prepare(fixture);

        transactionService.expireGroup(13L, "SCHEDULER");

        var inOrder = inOrder(paymentRepository, reservationGroupRepository, reservationRepository);
        inOrder.verify(paymentRepository).findByReservationGroupIdForUpdate(13L);
        inOrder.verify(reservationGroupRepository).findByIdForUpdate(13L);
        inOrder.verify(reservationRepository).findByReservationGroupIdWithSeat(13L);
    }

    @Test
    @DisplayName("expireGroup: CONFIRMING 결제는 보정 스케줄러에 맡기고 건너뛴다")
    void skipsConfirmingPayment() {
        Fixture fixture = createFixture(12L);
        fixture.payment().confirming("pay-key", java.time.Instant.now());
        when(paymentRepository.findByReservationGroupIdForUpdate(12L)).thenReturn(Optional.of(fixture.payment()));
        when(reservationGroupRepository.findByIdForUpdate(12L)).thenReturn(Optional.of(fixture.group()));

        int expiredCount = transactionService.expireGroup(12L, "SCHEDULER");

        assertEquals(0, expiredCount);
        assertEquals(ReservationGroupStatus.PENDING, fixture.group().getStatus());
        assertEquals(SeatStatus.HELD, fixture.reservations().getFirst().getSeat().getStatus());
        verify(reservationRepository, never()).findByReservationGroupIdWithSeat(12L);
    }

    @Test
    @DisplayName("expireGroup: CONFIRM_REVIEW 결제는 관리자 종결 대상이라 건너뛴다(좌석 HELD 유지)")
    void skipsConfirmReviewPayment() {
        Fixture fixture = createFixture(14L);
        fixture.payment().confirming("pay-key", java.time.Instant.now());
        fixture.payment().holdForConfirmReview(PaymentReviewReason.UNKNOWN_PG_STATUS);
        when(paymentRepository.findByReservationGroupIdForUpdate(14L)).thenReturn(Optional.of(fixture.payment()));
        when(reservationGroupRepository.findByIdForUpdate(14L)).thenReturn(Optional.of(fixture.group()));
        // 가드가 없으면 이 예약을 읽어 만료시킨다. 가드 도입 후에는 호출되지 않으므로 lenient.
        lenient().when(reservationRepository.findByReservationGroupIdWithSeat(14L)).thenReturn(fixture.reservations());

        int expiredCount = transactionService.expireGroup(14L, "SCHEDULER");

        assertEquals(0, expiredCount);
        assertEquals(PaymentStatus.CONFIRM_REVIEW, fixture.payment().getStatus());
        assertEquals(ReservationGroupStatus.PENDING, fixture.group().getStatus());
        assertEquals(SeatStatus.HELD, fixture.reservations().getFirst().getSeat().getStatus());
        verify(reservationRepository, never()).findByReservationGroupIdWithSeat(14L);
    }

    @Test
    @DisplayName("expireGroup: 결제가 없어도 예약 그룹을 만료 처리한다")
    void expiresGroupWithoutPayment() {
        Fixture fixture = createFixture(11L);
        when(paymentRepository.findByReservationGroupIdForUpdate(11L)).thenReturn(Optional.empty());
        when(reservationGroupRepository.findByIdForUpdate(11L)).thenReturn(Optional.of(fixture.group()));
        when(reservationRepository.findByReservationGroupIdWithSeat(11L)).thenReturn(fixture.reservations());

        int expiredCount = transactionService.expireGroup(11L, "SCHEDULER");

        assertEquals(2, expiredCount);
        assertEquals(ReservationGroupStatus.EXPIRED, fixture.group().getStatus());
    }

    @Test
    @DisplayName("expireGroup: 락 획득 전 이미 만료된 그룹은 다시 처리하지 않는다")
    void skipsAlreadyExpiredGroup() {
        Fixture fixture = createFixture(9L);
        fixture.group().expire();
        when(paymentRepository.findByReservationGroupIdForUpdate(9L)).thenReturn(Optional.of(fixture.payment()));
        when(reservationGroupRepository.findByIdForUpdate(9L)).thenReturn(Optional.of(fixture.group()));

        int expiredCount = transactionService.expireGroup(9L, "SCHEDULER");

        assertEquals(0, expiredCount);
        assertEquals(SeatStatus.HELD, fixture.reservations().getFirst().getSeat().getStatus());
        verify(reservationRepository, never()).findByReservationGroupIdWithSeat(9L);
    }

    @Test
    @DisplayName("expireGroup: 보류 시각이 now 보다 1ns 라도 남았으면 만료하지 않는다(PENDING·HELD·READY 유지)")
    void doesNotExpireGroupBeforeExpiresAt() {
        Instant now = Instant.parse("2026-12-04T00:00:00Z");
        ReservationExpirationTransactionService fixedClockService = new ReservationExpirationTransactionService(
                reservationRepository, paymentRepository, reservationGroupRepository, Clock.fixed(now, ZoneOffset.UTC));
        Fixture fixture = createFixture(21L, now, now.plusNanos(1));
        when(paymentRepository.findByReservationGroupIdForUpdate(21L)).thenReturn(Optional.of(fixture.payment()));
        when(reservationGroupRepository.findByIdForUpdate(21L)).thenReturn(Optional.of(fixture.group()));
        // 시각 가드가 없으면 이 예약을 읽어 만료시킨다. 가드가 있으면 호출되지 않으므로 lenient.
        lenient().when(reservationRepository.findByReservationGroupIdWithSeat(21L)).thenReturn(fixture.reservations());

        int expiredCount = fixedClockService.expireGroup(21L, "SCHEDULER");

        assertEquals(0, expiredCount);
        assertEquals(ReservationGroupStatus.PENDING, fixture.group().getStatus());
        assertEquals(PaymentStatus.READY, fixture.payment().getStatus());
        fixture.reservations().forEach(reservation -> {
            assertEquals(ReservationStatus.PENDING, reservation.getStatus());
            assertEquals(SeatStatus.HELD, reservation.getSeat().getStatus());
        });
        verify(reservationRepository, never()).findByReservationGroupIdWithSeat(21L);
    }

    @Test
    @DisplayName("expireGroup: 보류 시각이 정확히 now 면 만료한다(경계 포함)")
    void expiresGroupExactlyAtExpiresAt() {
        Instant now = Instant.parse("2026-12-04T00:00:00Z");
        ReservationExpirationTransactionService fixedClockService = new ReservationExpirationTransactionService(
                reservationRepository, paymentRepository, reservationGroupRepository, Clock.fixed(now, ZoneOffset.UTC));
        Fixture fixture = createFixture(22L, now.minusSeconds(600), now);
        prepare(fixture);

        int expiredCount = fixedClockService.expireGroup(22L, "SCHEDULER");

        assertEquals(2, expiredCount);
        assertEquals(ReservationGroupStatus.EXPIRED, fixture.group().getStatus());
        assertEquals(PaymentStatus.FAILED, fixture.payment().getStatus());
        fixture.reservations().forEach(reservation -> {
            assertEquals(ReservationStatus.EXPIRED, reservation.getStatus());
            assertEquals(SeatStatus.AVAILABLE, reservation.getSeat().getStatus());
        });
    }

    private void prepare(Fixture fixture) {
        Long groupId = fixture.group().getId();
        when(paymentRepository.findByReservationGroupIdForUpdate(groupId)).thenReturn(Optional.of(fixture.payment()));
        when(reservationGroupRepository.findByIdForUpdate(groupId)).thenReturn(Optional.of(fixture.group()));
        when(reservationRepository.findByReservationGroupIdWithSeat(groupId)).thenReturn(fixture.reservations());
    }

    private Fixture createFixture(Long groupId) {
        Instant occurredAt = clock.instant();
        return createFixture(groupId, occurredAt, occurredAt.minusSeconds(1));
    }

    private Fixture createFixture(Long groupId, Instant occurredAt, Instant expiresAt) {
        User user = new User("user@test.com", "password", "테스터", LocalDateTime.now());
        LocalDateTime now = LocalDateTime.now();
        ReservationGroup group = new ReservationGroup(user, occurredAt, expiresAt);
        ReflectionTestUtils.setField(group, "id", groupId);

        Event event = new Event("공연", "설명", "장소", now, now);
        Schedule schedule = new Schedule(event, now.plusDays(1), now.plusDays(1).plusHours(2), now);
        Seat seat1 = new Seat(schedule, "A-1", "VIP", 100000, now);
        Seat seat2 = new Seat(schedule, "A-2", "VIP", 100000, now);
        seat1.hold();
        seat2.hold();

        Reservation reservation1 = new Reservation(seat1, group, occurredAt);
        Reservation reservation2 = new Reservation(seat2, group, occurredAt);
        Payment payment = new Payment(group, 200000, occurredAt, "order-expire-group", "KRW");
        return new Fixture(group, List.of(reservation1, reservation2), payment);
    }

    private record Fixture(ReservationGroup group, List<Reservation> reservations, Payment payment) {
    }
}
