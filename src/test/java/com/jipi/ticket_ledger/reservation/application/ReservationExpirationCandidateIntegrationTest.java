package com.jipi.ticket_ledger.reservation.application;

import com.jipi.ticket_ledger.event.domain.Event;
import com.jipi.ticket_ledger.event.domain.Schedule;
import com.jipi.ticket_ledger.payment.domain.Payment;
import com.jipi.ticket_ledger.reservation.domain.Reservation;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroup;
import com.jipi.ticket_ledger.seat.domain.Seat;
import com.jipi.ticket_ledger.support.PostgresTestContainerSupport;
import com.jipi.ticket_ledger.user.domain.User;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;

// 만료 후보 단계에서 CONFIRMING 결제 그룹을 제외하는지 검증한다.
// batch-size 1 에서 가장 오래된 후보가 CONFIRMING 이면, 제외 전에는 그 그룹만 조회·건너뛰어 다음 그룹이 영영 만료되지 않았다.
@SpringBootTest(properties = {
        "app.scheduling.enabled=false",
        "reservation.expire-scheduler.batch-size=1"
})
class ReservationExpirationCandidateIntegrationTest extends PostgresTestContainerSupport {

    @Autowired
    private ReservationExpirationService reservationExpirationService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @PersistenceContext
    private EntityManager entityManager;

    @Test
    @DisplayName("가장 오래된 만료 후보가 CONFIRMING 이어도 다음 READY 그룹을 만료한다")
    void expireAllSkipsConfirmingGroupsAtCandidateStage() {
        jdbcTemplate.execute("TRUNCATE TABLE users, events, schedules, seats, reservation_groups, "
                + "reservations, payments RESTART IDENTITY CASCADE");
        Fixture fixture = new TransactionTemplate(transactionManager).execute(status -> persistFixture());

        int expired = reservationExpirationService.expireAll();

        assertEquals(1, expired);
        // CONFIRMING 그룹은 보정 담당이라 그대로 남는다.
        assertEquals("PENDING", statusOf("reservation_groups", fixture.confirmingGroupId()));
        assertEquals("HELD", statusOf("seats", fixture.confirmingSeatId()));
        assertEquals("CONFIRMING", statusOf("payments", fixture.confirmingPaymentId()));
        // 그다음 READY 그룹은 같은 주기에 만료된다.
        assertEquals("EXPIRED", statusOf("reservation_groups", fixture.readyGroupId()));
        assertEquals("AVAILABLE", statusOf("seats", fixture.readySeatId()));
        assertEquals("FAILED", statusOf("payments", fixture.readyPaymentId()));
    }

    private String statusOf(String table, Long id) {
        return jdbcTemplate.queryForObject("SELECT status FROM " + table + " WHERE id = ?", String.class, id);
    }

    private Fixture persistFixture() {
        Instant now = Instant.now();
        User user = new User("expiration-candidate@test.com", "encoded-password", "expiration candidate", now);
        Event event = new Event("expiration candidate event", "fixture", "test venue", now.minusSeconds(600), now);
        Schedule schedule = new Schedule(event, LocalDateTime.now().plusDays(1),
                LocalDateTime.now().plusDays(1).plusHours(2), now);

        // 더 오래 만료된 그룹: 결제 승인 회색지대(CONFIRMING)
        Seat confirmingSeat = new Seat(schedule, "CONFIRMING-1", "VIP", 100_000, now);
        confirmingSeat.hold();
        ReservationGroup confirmingGroup = new ReservationGroup(user, now.minusSeconds(300), now.minusSeconds(120));
        Reservation confirmingReservation = new Reservation(user, confirmingSeat, confirmingGroup,
                now.minusSeconds(300), now.minusSeconds(120));
        Payment confirmingPayment = new Payment(confirmingGroup, 100_000, now.minusSeconds(300), "confirming-order");
        confirmingPayment.confirming(now.minusSeconds(130));

        // 그다음 만료된 그룹: 결제 준비(READY)만 한 이탈
        Seat readySeat = new Seat(schedule, "READY-1", "VIP", 100_000, now);
        readySeat.hold();
        ReservationGroup readyGroup = new ReservationGroup(user, now.minusSeconds(300), now.minusSeconds(60));
        Reservation readyReservation = new Reservation(user, readySeat, readyGroup,
                now.minusSeconds(300), now.minusSeconds(60));
        Payment readyPayment = new Payment(readyGroup, 100_000, now.minusSeconds(300), "ready-order");

        for (Object entity : new Object[]{user, event, schedule, confirmingSeat, confirmingGroup, confirmingReservation,
                confirmingPayment, readySeat, readyGroup, readyReservation, readyPayment}) {
            entityManager.persist(entity);
        }
        entityManager.flush();
        return new Fixture(confirmingGroup.getId(), confirmingSeat.getId(), confirmingPayment.getId(),
                readyGroup.getId(), readySeat.getId(), readyPayment.getId());
    }

    private record Fixture(Long confirmingGroupId, Long confirmingSeatId, Long confirmingPaymentId,
                           Long readyGroupId, Long readySeatId, Long readyPaymentId) {
    }
}
