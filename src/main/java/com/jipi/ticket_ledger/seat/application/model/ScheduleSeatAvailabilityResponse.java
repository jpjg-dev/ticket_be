package com.jipi.ticket_ledger.seat.application.model;

import java.util.List;

/**
 * 회차 실시간 잔여석(캐시하지 않음). 예매 가능한 좌석 id 와 매진 여부, 현재 레이아웃 버전만 담는다.
 * 매진이면 availableSeatIds 는 빈 목록이다. 최종 중복 예매 방지는 예약 시점의 Redis 락 + 낙관적 락이 맡는다.
 */
public record ScheduleSeatAvailabilityResponse(
        Long scheduleId,
        boolean soldOut,
        long layoutVersion,
        List<Long> availableSeatIds
) {
}
