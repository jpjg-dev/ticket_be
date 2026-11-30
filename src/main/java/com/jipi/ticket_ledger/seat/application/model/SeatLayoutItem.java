package com.jipi.ticket_ledger.seat.application.model;

/** 좌석 레이아웃의 좌석 하나. 판매 상태는 담지 않는다(실시간 잔여석은 ScheduleSeatAvailabilityResponse). */
public record SeatLayoutItem(
        Long id,
        String seatNumber,
        String grade,
        Integer price
) {
}
