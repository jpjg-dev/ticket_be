package com.jipi.ticket_ledger.payment.application;

import com.jipi.ticket_ledger.event.domain.Event;
import com.jipi.ticket_ledger.event.domain.Schedule;
import com.jipi.ticket_ledger.reservation.domain.Reservation;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroup;
import com.jipi.ticket_ledger.seat.domain.Seat;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

// 결제 경로가 예매 그룹의 예약을 읽은 뒤 좌석을 건드릴 때 좌석마다 지연 로딩 쿼리(N+1)가 나가지 않는지 검증한다.
@SpringBootTest(properties = {
        "app.scheduling.enabled=false",
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "spring.jpa.properties.hibernate.session.events.log=false"
})
class PaymentReservationLoadingQueryCountTest extends PostgresTestContainerSupport {

    private static final int SEAT_COUNT = 3;

    @Autowired
    private PaymentQueryService paymentQueryService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @PersistenceContext
    private EntityManager entityManager;

    @Test
    @DisplayName("예약 목록 조회 후 좌석 가격을 읽어도 좌석 수와 무관하게 쿼리 1회다")
    void getReservationsLoadsSeatsInSingleQuery() {
        jdbcTemplate.execute("TRUNCATE TABLE users, events, schedules, seats, reservation_groups, "
                + "reservations, payments RESTART IDENTITY CASCADE");
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        Long groupId = transaction.execute(status -> persistGroupWithSeats());
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();

        long statements = transaction.execute(status -> {
            statistics.clear();
            List<Reservation> reservations = paymentQueryService.getReservations(groupId);
            int total = reservations.stream().mapToInt(reservation -> reservation.getSeat().getPrice()).sum();
            assertEquals(SEAT_COUNT * 10_000, total);
            return statistics.getPrepareStatementCount();
        });

        assertEquals(1, statements);
    }

    private Long persistGroupWithSeats() {
        Instant now = Instant.now();
        User user = new User("n-plus-one@test.com", "encoded-password", "n plus one", now);
        Event event = new Event("n+1 event", "fixture", "test venue", now.minusSeconds(60), now);
        Schedule schedule = new Schedule(event, LocalDateTime.now().plusDays(1),
                LocalDateTime.now().plusDays(1).plusHours(2), now);
        ReservationGroup group = new ReservationGroup(user, now, now.plusSeconds(300));
        entityManager.persist(user);
        entityManager.persist(event);
        entityManager.persist(schedule);
        entityManager.persist(group);
        for (int index = 1; index <= SEAT_COUNT; index++) {
            Seat seat = new Seat(schedule, "N1-" + index, "R", 10_000, now);
            seat.hold();
            entityManager.persist(seat);
            entityManager.persist(new Reservation(user, seat, group, now, now.plusSeconds(300)));
        }
        entityManager.flush();
        return group.getId();
    }
}
