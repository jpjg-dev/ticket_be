package com.jipi.ticket_ledger.reservation.application;

import com.jipi.ticket_ledger.event.domain.Event;
import com.jipi.ticket_ledger.event.domain.Schedule;
import com.jipi.ticket_ledger.payment.domain.Payment;
import com.jipi.ticket_ledger.payment.domain.PaymentReviewReason;
import com.jipi.ticket_ledger.reservation.domain.Reservation;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroup;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroupRepository;
import com.jipi.ticket_ledger.seat.domain.Seat;
import com.jipi.ticket_ledger.support.PostgresTestContainerSupport;
import com.jipi.ticket_ledger.user.domain.User;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

// 만료 후보 단계에서 CONFIRMING/CONFIRM_REVIEW 결제 그룹을 제외하는지 검증한다.
// batch-size 1 에서 가장 오래된 후보가 회색지대(또는 수동 확인)면, 제외 전에는 그 그룹만 조회되거나(CONFIRMING)
// 좌석이 풀려(CONFIRM_REVIEW) 이중 판매 위험이 생긴다.
@SpringBootTest(properties = {
        "app.scheduling.enabled=false",
        "reservation.expire-scheduler.batch-size=1"
})
class ReservationExpirationCandidateIntegrationTest extends PostgresTestContainerSupport {

    @Autowired
    private ReservationExpirationService reservationExpirationService;

    @Autowired
    private ReservationExpirationTransactionService expirationTransactionService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private ReservationGroupRepository reservationGroupRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @PersistenceContext
    private EntityManager entityManager;

    @Test
    @DisplayName("가장 오래된 만료 후보가 CONFIRMING 이어도 다음 READY 그룹을 만료한다")
    void expireAllSkipsConfirmingGroupsAtCandidateStage() {
        truncate();
        Fixture fixture = new TransactionTemplate(transactionManager).execute(status -> persistFixture(false));

        int expired = reservationExpirationService.expireAll();

        assertEquals(1, expired);
        // CONFIRMING 그룹은 보정 담당이라 그대로 남는다.
        assertEquals("PENDING", statusOf("reservation_groups", fixture.blockedGroupId()));
        assertEquals("HELD", statusOf("seats", fixture.blockedSeatId()));
        assertEquals("CONFIRMING", statusOf("payments", fixture.blockedPaymentId()));
        // 그다음 READY 그룹은 같은 주기에 만료된다.
        assertEquals("EXPIRED", statusOf("reservation_groups", fixture.readyGroupId()));
        assertEquals("AVAILABLE", statusOf("seats", fixture.readySeatId()));
        assertEquals("FAILED", statusOf("payments", fixture.readyPaymentId()));
    }

    @Test
    @DisplayName("CONFIRM_REVIEW 그룹은 만료 후보·만료 트랜잭션 모두 건너뛰어 좌석 HELD 를 유지하고 다음 READY 그룹을 만료한다")
    void expireAllSkipsConfirmReviewGroups() {
        truncate();
        Fixture fixture = new TransactionTemplate(transactionManager).execute(status -> persistFixture(true));

        int expired = reservationExpirationService.expireAll();
        // 후보 조회 직후 경합을 가정해 만료 트랜잭션에 직접 넣어도 가드가 막는다.
        int directlyExpired = expirationTransactionService.expireGroup(fixture.blockedGroupId(), "SCHEDULER");

        assertEquals(1, expired);
        assertEquals(0, directlyExpired);
        assertEquals("PENDING", statusOf("reservation_groups", fixture.blockedGroupId()));
        assertEquals("PENDING", statusOf("reservations", fixture.blockedReservationId()));
        assertEquals("HELD", statusOf("seats", fixture.blockedSeatId()));
        assertEquals("CONFIRM_REVIEW", statusOf("payments", fixture.blockedPaymentId()));
        assertEquals("EXPIRED", statusOf("reservation_groups", fixture.readyGroupId()));
        assertEquals("AVAILABLE", statusOf("seats", fixture.readySeatId()));
        assertEquals("FAILED", statusOf("payments", fixture.readyPaymentId()));
    }

    @Test
    @DisplayName("만료 후보 쿼리는 expiresAt <= 기준시각만 고른다(1초 전·정각 포함, 1초 후 제외)")
    void candidateQueryUsesExpiresAtBoundary() {
        truncate();
        Instant time = Instant.parse("2026-12-04T00:00:00Z");
        Long[] groupIds = new TransactionTemplate(transactionManager).execute(status -> {
            User user = new User("expiration-boundary@test.com", "encoded-password", "expiration boundary", time);
            entityManager.persist(user);
            Long[] ids = new Long[3];
            long[] offsets = {-1, 0, 1};
            for (int index = 0; index < offsets.length; index++) {
                ReservationGroup group = new ReservationGroup(user, time.minusSeconds(600), time.plusSeconds(offsets[index]));
                entityManager.persist(group);
                ids[index] = group.getId();
            }
            entityManager.flush();
            return ids;
        });

        List<Long> candidates = reservationGroupRepository.findExpiredPendingIds(time, PageRequest.of(0, 10));

        assertEquals(List.of(groupIds[0], groupIds[1]), candidates);
    }

    @Test
    @DisplayName("아직 보류 시각이 남은 PENDING 그룹은 expireAll·직접 expireGroup 모두 만료하지 않는다(PENDING·HELD·READY 유지)")
    void expireAllLeavesUnexpiredPendingGroup() {
        truncate();
        Fixture fixture = new TransactionTemplate(transactionManager).execute(status -> persistUnexpiredFixture());

        // 후보 단계에서 이미 빠진다(expireAll 은 0건 그룹을 skipped 로만 세므로 반환값만으로는 후보 제외를 증명하지 못한다).
        assertEquals(List.of(), reservationGroupRepository.findExpiredPendingIds(Instant.now(), PageRequest.of(0, 10)));

        int expired = reservationExpirationService.expireAll();
        // 후보 쿼리를 통과했다고 가정해도 만료 트랜잭션의 시각 재확인이 막는다.
        int directlyExpired = expirationTransactionService.expireGroup(fixture.blockedGroupId(), "SCHEDULER");

        assertEquals(0, expired);
        assertEquals(0, directlyExpired);
        assertEquals("PENDING", statusOf("reservation_groups", fixture.blockedGroupId()));
        assertEquals("PENDING", statusOf("reservations", fixture.blockedReservationId()));
        assertEquals("HELD", statusOf("seats", fixture.blockedSeatId()));
        assertEquals("READY", statusOf("payments", fixture.blockedPaymentId()));
    }

    private Fixture persistUnexpiredFixture() {
        Instant now = Instant.now();
        User user = new User("expiration-unexpired@test.com", "encoded-password", "expiration unexpired", now);
        Event event = new Event("expiration unexpired event", "fixture", "test venue", now.minusSeconds(600), now);
        Schedule schedule = new Schedule(event, LocalDateTime.now().plusDays(1),
                LocalDateTime.now().plusDays(1).plusHours(2), now);
        Seat seat = new Seat(schedule, "UNEXPIRED-1", "VIP", 100_000, now);
        seat.hold();
        ReservationGroup group = new ReservationGroup(user, now.minusSeconds(60), now.plusSeconds(600));
        Reservation reservation = new Reservation(seat, group, now.minusSeconds(60));
        Payment payment = new Payment(group, 100_000, now.minusSeconds(60), "unexpired-order");
        for (Object entity : new Object[]{user, event, schedule, seat, group, reservation, payment}) {
            entityManager.persist(entity);
        }
        entityManager.flush();
        return new Fixture(group.getId(), reservation.getId(), seat.getId(), payment.getId(), null, null, null);
    }

    private void truncate() {
        jdbcTemplate.execute("TRUNCATE TABLE users, events, schedules, seats, reservation_groups, "
                + "reservations, payments RESTART IDENTITY CASCADE");
    }

    private String statusOf(String table, Long id) {
        return jdbcTemplate.queryForObject("SELECT status FROM " + table + " WHERE id = ?", String.class, id);
    }

    private Fixture persistFixture(boolean confirmReview) {
        Instant now = Instant.now();
        User user = new User("expiration-candidate@test.com", "encoded-password", "expiration candidate", now);
        Event event = new Event("expiration candidate event", "fixture", "test venue", now.minusSeconds(600), now);
        Schedule schedule = new Schedule(event, LocalDateTime.now().plusDays(1),
                LocalDateTime.now().plusDays(1).plusHours(2), now);

        // 더 오래 만료된 그룹: 결제 승인 회색지대(CONFIRMING) 또는 수동 확인(CONFIRM_REVIEW)
        Seat blockedSeat = new Seat(schedule, "BLOCKED-1", "VIP", 100_000, now);
        blockedSeat.hold();
        ReservationGroup blockedGroup = new ReservationGroup(user, now.minusSeconds(300), now.minusSeconds(120));
        Reservation blockedReservation = new Reservation(blockedSeat, blockedGroup, now.minusSeconds(300));
        Payment blockedPayment = new Payment(blockedGroup, 100_000, now.minusSeconds(300), "blocked-order");
        blockedPayment.confirming("pay-key", now.minusSeconds(130));
        if (confirmReview) {
            blockedPayment.holdForConfirmReview(PaymentReviewReason.ORDER_ID_MISMATCH);
        }

        // 그다음 만료된 그룹: 결제 준비(READY)만 한 이탈
        Seat readySeat = new Seat(schedule, "READY-1", "VIP", 100_000, now);
        readySeat.hold();
        ReservationGroup readyGroup = new ReservationGroup(user, now.minusSeconds(300), now.minusSeconds(60));
        Reservation readyReservation = new Reservation(readySeat, readyGroup, now.minusSeconds(300));
        Payment readyPayment = new Payment(readyGroup, 100_000, now.minusSeconds(300), "ready-order");

        for (Object entity : new Object[]{user, event, schedule, blockedSeat, blockedGroup, blockedReservation,
                blockedPayment, readySeat, readyGroup, readyReservation, readyPayment}) {
            entityManager.persist(entity);
        }
        entityManager.flush();
        return new Fixture(blockedGroup.getId(), blockedReservation.getId(), blockedSeat.getId(), blockedPayment.getId(),
                readyGroup.getId(), readySeat.getId(), readyPayment.getId());
    }

    private record Fixture(Long blockedGroupId, Long blockedReservationId, Long blockedSeatId, Long blockedPaymentId,
                           Long readyGroupId, Long readySeatId, Long readyPaymentId) {
    }
}
