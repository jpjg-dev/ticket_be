package com.jipi.ticket_ledger.reservation.application;

import com.jipi.ticket_ledger.event.domain.Event;
import com.jipi.ticket_ledger.event.domain.EventRepository;
import com.jipi.ticket_ledger.event.domain.Schedule;
import com.jipi.ticket_ledger.event.domain.ScheduleRepository;
import com.jipi.ticket_ledger.seat.domain.Seat;
import com.jipi.ticket_ledger.seat.domain.SeatRepository;
import com.jipi.ticket_ledger.support.PostgresTestContainerSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

// Seat @Version 을 실제 Postgres 로 검증한다(#92 R2). Redis 좌석 락이 유실돼도 최후 방어선은
// 이 낙관적 락과 활성 좌석 유니크 인덱스(V7)다. 여기선 유니크 인덱스를 거치지 않는 순수 좌석 갱신 경합을 본다.
@SpringBootTest(properties = "app.scheduling.enabled=false")
class SeatVersionIntegrationTest extends PostgresTestContainerSupport {

    @Autowired
    private SeatRepository seatRepository;

    @Autowired
    private EventRepository eventRepository;

    @Autowired
    private ScheduleRepository scheduleRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("R2: 같은 좌석을 두 트랜잭션이 읽고 각각 hold 하면 늦게 flush 한 쪽이 @Version 충돌로 실패한다")
    void seatVersionRejectsLostUpdate() {
        Long seatId = createSeat();
        TransactionTemplate outer = new TransactionTemplate(transactionManager);
        TransactionTemplate inner = new TransactionTemplate(transactionManager);
        inner.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        outer.executeWithoutResult(status -> {
            Seat staleSeat = seatRepository.findById(seatId).orElseThrow();
            // 다른 트랜잭션이 먼저 같은 좌석을 hold 하고 커밋한다.
            inner.executeWithoutResult(innerStatus -> seatRepository.findById(seatId).orElseThrow().hold());

            staleSeat.hold();
            assertThrows(ObjectOptimisticLockingFailureException.class, seatRepository::flush);
            status.setRollbackOnly();
        });

        // 먼저 커밋한 한 번의 갱신만 반영된다(version 0 → 1).
        assertEquals("HELD", jdbcTemplate.queryForObject(
                "SELECT status FROM seats WHERE id = ?", String.class, seatId));
        assertEquals(1L, jdbcTemplate.queryForObject(
                "SELECT version FROM seats WHERE id = ?", Long.class, seatId));
    }

    private Long createSeat() {
        LocalDateTime now = LocalDateTime.now();
        Event event = eventRepository.save(new Event("seat version " + System.nanoTime(), "fixture", "test venue",
                now.minusDays(1), now));
        Schedule schedule = scheduleRepository.save(new Schedule(event, now.plusDays(1), now.plusDays(1).plusHours(2), now));
        return seatRepository.save(new Seat(schedule, "V-1", "VIP", 100_000, now)).getId();
    }
}
