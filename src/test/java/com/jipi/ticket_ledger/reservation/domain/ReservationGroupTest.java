package com.jipi.ticket_ledger.reservation.domain;

import com.jipi.ticket_ledger.event.domain.Event;
import com.jipi.ticket_ledger.event.domain.Schedule;
import com.jipi.ticket_ledger.seat.domain.Seat;
import com.jipi.ticket_ledger.seat.domain.SeatStatus;
import com.jipi.ticket_ledger.user.domain.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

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
        Reservation reservation = new Reservation(user, seat, group, NOW, NOW.plusSeconds(300));

        Instant afterExpiry = NOW.plusSeconds(300 + secondsAfterExpiry);
        assertThrows(IllegalStateException.class,
                () -> group.validateReadyPayment(List.of(reservation), afterExpiry));

        assertEquals(ReservationGroupStatus.PENDING, group.getStatus());
        assertEquals(ReservationStatus.PENDING, reservation.getStatus());
        assertEquals(SeatStatus.HELD, seat.getStatus());
    }
}
