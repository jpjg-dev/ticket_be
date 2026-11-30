package com.jipi.ticket_ledger.seat.application.model;

import java.util.List;

/**
 * 회차 좌석 레이아웃(정적, 캐시 대상). 좌석 구성·등급·가격만 담는다.
 * layoutVersion 이 잔여석 응답의 값과 다르면 클라이언트가 레이아웃을 다시 받는다.
 */
public record SeatLayoutResponse(
        Long scheduleId,
        long layoutVersion,
        List<SeatLayoutItem> seats
) {
}
