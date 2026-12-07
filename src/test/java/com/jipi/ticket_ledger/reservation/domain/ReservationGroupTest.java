package com.jipi.ticket_ledger.reservation.domain;

import com.jipi.ticket_ledger.event.domain.Event;
import com.jipi.ticket_ledger.event.domain.Schedule;
import com.jipi.ticket_ledger.seat.domain.Seat;
import com.jipi.ticket_ledger.seat.domain.SeatStatus;
import com.jipi.ticket_ledger.user.domain.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ReservationGroupTest {
    private static final Instant NOW = Instant.parse("2026-09-09T00:00:00Z");

    @ParameterizedTest(name = "만료 시각 + {0}초")
    @ValueSource(longs = {0, 1})
    @DisplayName("validateReadyPayment: 만료 시각 이후(경계 포함) 그룹은 예외만 던지고 그룹·예약·좌석 상태를 바꾸지 않는다(만료는 스케줄러 전담)")
    void validateReadyPaymentOnExpiredGroupDoesNotMutate(long secondsAfterExpiry) {
        User user = new User("user@test.com", "password", "테스터", NOW);
        Event event = new Event("공연", "설명", "장소", NOW, NOW);
        Schedule schedule = new Schedule(event,
                LocalDateTime.of(2026, 9, 10, 19, 0), LocalDateTime.of(2026, 9, 10, 21, 0), NOW);
        Seat seat = new Seat(schedule, "A-1", "VIP", 10000, NOW);
        seat.hold();
        ReservationGroup group = new ReservationGroup(user, NOW, NOW.plusSeconds(300));
        Reservation reservation = new Reservation(seat, group, NOW);

        Instant afterExpiry = NOW.plusSeconds(300 + secondsAfterExpiry);
        assertThrows(IllegalStateException.class,
                () -> group.validateReadyPayment(List.of(reservation), afterExpiry));

        assertEquals(ReservationGroupStatus.PENDING, group.getStatus());
        assertEquals(ReservationStatus.PENDING, reservation.getStatus());
        assertEquals(SeatStatus.HELD, seat.getStatus());
    }

    enum ChainTransition {
        CONFIRM((group, reservations) -> group.confirmWith(reservations)),
        CANCEL((group, reservations) -> group.cancelWith(reservations, NOW)),
        EXPIRE((group, reservations) -> group.expireWith(reservations)),
        EXPIRE_SKIPPING_BROKEN((group, reservations) -> group.expireWithSkippingBroken(reservations));

        private final BiConsumer<ReservationGroup, List<Reservation>> apply;

        ChainTransition(BiConsumer<ReservationGroup, List<Reservation>> apply) {
            this.apply = apply;
        }
    }

    @ParameterizedTest
    @EnumSource(ChainTransition.class)
    @DisplayName("연쇄 전이: 다른 그룹의 예약을 넘기면 거절하고 어느 쪽 상태도 바꾸지 않는다")
    void chainTransitionRejectsReservationOfOtherGroup(ChainTransition transition) {
        ReservationGroup group = newGroup();
        Seat otherSeat = heldSeat();
        Reservation otherReservation = new Reservation(otherSeat, newGroup(), NOW);

        assertThrows(IllegalArgumentException.class, () -> transition.apply.accept(group, List.of(otherReservation)));

        assertEquals(ReservationGroupStatus.PENDING, group.getStatus());
        assertEquals(ReservationStatus.PENDING, otherReservation.getStatus());
        assertEquals(SeatStatus.HELD, otherSeat.getStatus());
    }

    @Test
    @DisplayName("연쇄 전이: 지연 로딩 프록시처럼 인스턴스가 달라도 id 가 같으면 같은 그룹으로 본다")
    void chainTransitionAcceptsSameIdDifferentInstance() {
        ReservationGroup group = newGroup();
        ReservationGroup sameGroupOtherInstance = newGroup();
        ReflectionTestUtils.setField(group, "id", 7L);
        ReflectionTestUtils.setField(sameGroupOtherInstance, "id", 7L);
        Seat seat = heldSeat();
        Reservation reservation = new Reservation(seat, sameGroupOtherInstance, NOW);

        group.confirmWith(List.of(reservation));

        assertEquals(ReservationGroupStatus.CONFIRMED, group.getStatus());
        assertEquals(ReservationStatus.CONFIRMED, reservation.getStatus());
        assertEquals(SeatStatus.BOOKED, seat.getStatus());
    }

    @Test
    @DisplayName("관대한 만료: 보류가 온전하면 건너뜀 없음(false), 이미 만료된 예약이 있으면 건너뛰고 true 로 알린다(호출자 log.error)")
    void expireWithSkippingBrokenReportsSkips() {
        ReservationGroup intact = newGroup();
        assertEquals(false, intact.expireWithSkippingBroken(List.of(new Reservation(heldSeat(), intact, NOW))));

        ReservationGroup drifted = newGroup();
        Reservation alreadyExpired = new Reservation(heldSeat(), drifted, NOW);
        alreadyExpired.expire();
        assertEquals(true, drifted.expireWithSkippingBroken(List.of(alreadyExpired)));
        assertEquals(ReservationGroupStatus.EXPIRED, drifted.getStatus());
    }

    private static ReservationGroup newGroup() {
        return new ReservationGroup(new User("user@test.com", "password", "테스터", NOW), NOW, NOW.plusSeconds(300));
    }

    private static Seat heldSeat() {
        Event event = new Event("공연", "설명", "장소", NOW, NOW);
        Schedule schedule = new Schedule(event,
                LocalDateTime.of(2026, 9, 10, 19, 0), LocalDateTime.of(2026, 9, 10, 21, 0), NOW);
        Seat seat = new Seat(schedule, "A-1", "VIP", 10000, NOW);
        seat.hold();
        return seat;
    }
}
