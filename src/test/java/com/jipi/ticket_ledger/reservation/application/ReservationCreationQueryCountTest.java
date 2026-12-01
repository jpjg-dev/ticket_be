package com.jipi.ticket_ledger.reservation.application;

import com.jipi.ticket_ledger.event.domain.Event;
import com.jipi.ticket_ledger.event.domain.Schedule;
import com.jipi.ticket_ledger.seat.domain.Seat;
import com.jipi.ticket_ledger.seat.domain.SeatRepository;
import com.jipi.ticket_ledger.seat.domain.SeatStatus;
import com.jipi.ticket_ledger.support.PostgresTestContainerSupport;
import com.jipi.ticket_ledger.user.domain.User;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.PersistenceContext;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 예약 생성(POST /reservations 의 DB 구간) SQL 수 회귀 테스트. 좌석 선점 락(Redis)과 무관한 서비스 트랜잭션만 잰다.
 * 기준 수치와 근거: docs/performance/query-optimization-round1.md (P2).
 */
@SpringBootTest(properties = {
        "app.scheduling.enabled=false",
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "spring.jpa.properties.hibernate.session.events.log=false"
})
class ReservationCreationQueryCountTest extends PostgresTestContainerSupport {

    // 좌석 2개 예약 기준 상한. 좌석+회차+공연 1회, 그룹·예약 INSERT, 좌석 UPDATE 만 남고 사용자 SELECT·지연 로딩 2회가 없다.
    private static final long MAX_STATEMENTS_FOR_TWO_SEATS = 6;

    @Autowired
    private ReservationService reservationService;

    @Autowired
    private SeatRepository seatRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @PersistenceContext
    private EntityManager entityManager;

    @Test
    @DisplayName("좌석 2개 예약 생성의 SQL 수가 상한 이하다(사용자 조회·회차/공연 지연 로딩 없음)")
    void createReservationStatementCount() {
        Fixture fixture = new TransactionTemplate(transactionManager).execute(status -> persistFixture());
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();

        statistics.clear();
        Long groupId = reservationService.createReservation(fixture.userId(), fixture.scheduleId(), fixture.seatIds());
        long statements = statistics.getPrepareStatementCount();
        System.out.println("RESERVATION_CREATE_SQL_COUNT statements=" + statements);

        assertNotNull(groupId);
        assertTrue(statements <= MAX_STATEMENTS_FOR_TWO_SEATS,
                () -> "Expected at most " + MAX_STATEMENTS_FOR_TWO_SEATS + " SQL statements but executed " + statements);
    }

    @Test
    @DisplayName("사용자를 SELECT 하지 않으므로, 없는 사용자로 서비스를 직접 부르면 FK 위반으로 실패하고 좌석 선점은 롤백된다")
    void unknownUserFailsWithForeignKeyAndRollsBack() {
        Fixture fixture = new TransactionTemplate(transactionManager).execute(status -> persistFixture());

        // HTTP 경로에서는 인증 필터가 존재·ACTIVE 사용자를 먼저 확인하므로 도달하지 않는다(삭제 경로도 없음).
        // 그룹 INSERT(FK) 에서 좌석 선점 전에 실패하므로, 아래 단언은 롤백보다 "좌석이 건드려지지 않음" 을 확인한다.
        // 이 클래스가 남긴 행은 다음 테스트 클래스 시작 시 TestDatabaseResetListener 가 비운다.
        assertThrows(DataIntegrityViolationException.class,
                () -> reservationService.createReservation(Long.MAX_VALUE, fixture.scheduleId(), fixture.seatIds()));

        for (Long seatId : fixture.seatIds()) {
            assertEquals(SeatStatus.AVAILABLE, seatRepository.findById(seatId).orElseThrow().getStatus());
        }
    }

    private Fixture persistFixture() {
        Instant now = Instant.now();
        String runId = String.valueOf(System.nanoTime());
        User user = new User("reserve-count-" + runId + "@test.com", "encoded-password", "count", now);
        Event event = new Event("count event " + runId, "fixture", "test venue", now.minusSeconds(60), now);
        Schedule schedule = new Schedule(event, LocalDateTime.now().plusDays(1),
                LocalDateTime.now().plusDays(1).plusHours(2), now);
        Seat first = new Seat(schedule, "C-1", "R", 10_000, now);
        Seat second = new Seat(schedule, "C-2", "R", 10_000, now);
        entityManager.persist(user);
        entityManager.persist(event);
        entityManager.persist(schedule);
        entityManager.persist(first);
        entityManager.persist(second);
        entityManager.flush();
        return new Fixture(user.getId(), schedule.getId(), List.of(first.getId(), second.getId()));
    }

    private record Fixture(Long userId, Long scheduleId, List<Long> seatIds) {
    }
}
