package com.jipi.ticket_ledger.payment.application.reconciliation;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;

/**
 * 대상일 하루의 비교 구간. Toss 는 서비스 타임존(KST) 로컬 시각으로 기간을 받고(예: 2022-01-01T00:00:00),
 * 우리 DB 는 Instant 로 저장하므로 같은 하루를 두 형태로 들고 다닌다.
 *
 * @param pgStart Toss startDate (D 00:00:00)
 * @param pgEnd   Toss endDate (D 23:59:59, 초 단위라 하루 끝까지 포함)
 * @param from    우리 결제 조회 하한(포함)
 * @param to      우리 결제 조회 상한(제외, D+1 00:00)
 */
record ReconciliationWindow(LocalDate targetDate, LocalDateTime pgStart, LocalDateTime pgEnd, Instant from, Instant to) {

    static ReconciliationWindow of(LocalDate targetDate, ZoneId zone) {
        return new ReconciliationWindow(
                targetDate,
                targetDate.atStartOfDay(),
                targetDate.atTime(LocalTime.of(23, 59, 59)),
                targetDate.atStartOfDay(zone).toInstant(),
                targetDate.plusDays(1).atStartOfDay(zone).toInstant()
        );
    }
}
