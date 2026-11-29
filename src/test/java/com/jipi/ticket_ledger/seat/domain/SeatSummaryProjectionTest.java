package com.jipi.ticket_ledger.seat.domain;

import com.jipi.ticket_ledger.event.domain.Event;
import com.jipi.ticket_ledger.event.domain.EventRepository;
import com.jipi.ticket_ledger.event.domain.Schedule;
import com.jipi.ticket_ledger.event.domain.ScheduleRepository;
import com.jipi.ticket_ledger.support.PostgresTestContainerSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

// record 생성자 표현식(select new) projection 이 실제 PostgreSQL 에서 동작하는지 확인한다.
@SpringBootTest(properties = {
        "spring.jpa.show-sql=false",
        "logging.level.org.hibernate.SQL=OFF"
})
class SeatSummaryProjectionTest extends PostgresTestContainerSupport {

    @Autowired
    private EventRepository eventRepository;

    @Autowired
    private ScheduleRepository scheduleRepository;

    @Autowired
    private SeatRepository seatRepository;

    @Test
    @DisplayName("AVAILABLE 좌석만 id 오름차순 record 로 반환한다")
    void findAvailableSeatSummariesReturnsRecordsOfAvailableSeatsOnly() {
        LocalDateTime now = LocalDateTime.now();
        String runId = String.valueOf(System.nanoTime());

        Event event = eventRepository.save(new Event("projection-" + runId, "desc", "hall", now, now));
        Schedule schedule = scheduleRepository.save(new Schedule(event, now.plusDays(1), now.plusDays(1).plusHours(2), now));

        Seat first = seatRepository.save(new Seat(schedule, "A-1-" + runId, "VIP", 100000, now));
        Seat held = new Seat(schedule, "A-2-" + runId, "VIP", 100000, now);
        held.hold();
        seatRepository.save(held);
        Seat third = seatRepository.save(new Seat(schedule, "A-3-" + runId, "R", 80000, now));

        List<SeatRepository.SeatSummary> summaries = seatRepository.findAvailableSeatSummariesByScheduleId(schedule.getId());

        assertEquals(List.of(
                new SeatRepository.SeatSummary(first.getId(), "A-1-" + runId, "VIP", 100000, SeatStatus.AVAILABLE),
                new SeatRepository.SeatSummary(third.getId(), "A-3-" + runId, "R", 80000, SeatStatus.AVAILABLE)
        ), summaries);

        // 상태 집계도 record 생성자 표현식으로 받는다(순서 무관 비교).
        List<SeatRepository.SeatStatusCount> counts = seatRepository.countStatusesByScheduleIds(List.of(schedule.getId()));
        assertEquals(java.util.Set.of(
                new SeatRepository.SeatStatusCount(schedule.getId(), SeatStatus.AVAILABLE, 2),
                new SeatRepository.SeatStatusCount(schedule.getId(), SeatStatus.HELD, 1)
        ), java.util.Set.copyOf(counts));
    }
}
