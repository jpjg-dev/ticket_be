package com.jipi.ticket_ledger.reservation.domain;

import jakarta.persistence.EntityNotFoundException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 결제 준비·승인·취소가 공유하는 "예약 필수 조회" 헬퍼의 계약(예외 타입·메시지)을 고정한다. */
class ReservationRepositoryRequireWithSeatTest {

    private final ReservationRepository repository = mock(ReservationRepository.class);

    @Test
    @DisplayName("예약이 없으면 EntityNotFoundException(404, '예매를 찾을 수 없습니다.')")
    void throwsWhenNoReservations() {
        when(repository.findByReservationGroupIdWithSeat(1L)).thenReturn(List.of());

        EntityNotFoundException exception = assertThrows(EntityNotFoundException.class,
                () -> ReservationRepository.requireWithSeat(repository, 1L));
        assertEquals("예매를 찾을 수 없습니다.", exception.getMessage());
    }

    @Test
    @DisplayName("예약이 있으면 조회 결과를 그대로 돌려준다")
    void returnsReservations() {
        List<Reservation> reservations = List.of(mock(Reservation.class));
        when(repository.findByReservationGroupIdWithSeat(1L)).thenReturn(reservations);

        assertSame(reservations, ReservationRepository.requireWithSeat(repository, 1L));
    }
}
