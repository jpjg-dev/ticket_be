package com.jipi.ticket_ledger.seat.infrastructure.cache;

public final class SeatCacheNames {

    // 키: scheduleId. 값: SeatLayoutResponse. Redis 키는 ticketledger:cache:seat:layout::{scheduleId}.
    public static final String SEAT_LAYOUT = "seat:layout";

    private SeatCacheNames() {
    }
}
