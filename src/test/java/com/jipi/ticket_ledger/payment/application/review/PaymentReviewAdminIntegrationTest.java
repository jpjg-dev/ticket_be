package com.jipi.ticket_ledger.payment.application.review;

import com.jipi.ticket_ledger.event.domain.Event;
import com.jipi.ticket_ledger.event.domain.Schedule;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGateway;
import com.jipi.ticket_ledger.payment.domain.Payment;
import com.jipi.ticket_ledger.payment.domain.PaymentReviewReason;
import com.jipi.ticket_ledger.payment.domain.PaymentStatus;
import com.jipi.ticket_ledger.payment.infrastructure.outbox.PaymentOutboxEvent;
import com.jipi.ticket_ledger.payment.infrastructure.outbox.PaymentOutboxEventRepository;
import com.jipi.ticket_ledger.reservation.domain.Reservation;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroup;
import com.jipi.ticket_ledger.seat.domain.Seat;
import com.jipi.ticket_ledger.support.PostgresTestContainerSupport;
import com.jipi.ticket_ledger.user.domain.User;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityNotFoundException;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.verifyNoInteractions;

// 공유 Postgres 컨테이너는 클래스마다 재기동되므로, 같은 설정의 캐시된 컨텍스트를 재사용하지 않도록 고유 설정 + AFTER_CLASS 로 둔다.
@SpringBootTest(properties = {
        "spring.jpa.show-sql=false",
        "logging.level.org.hibernate.SQL=OFF",
        "app.scheduling.enabled=false"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PaymentReviewAdminIntegrationTest extends PostgresTestContainerSupport {

    private static final Long ADMIN_ID = 1L;

    @MockitoBean
    private PaymentGateway paymentGateway;

    @Autowired
    private PaymentReviewAdminService service;

    @Autowired
    private PaymentOutboxEventRepository outboxRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @PersistenceContext
    private EntityManager entityManager;

    @BeforeEach
    void truncate() {
        jdbcTemplate.execute("TRUNCATE TABLE users, events, schedules, seats, reservation_groups, reservations, "
                + "payments, payment_outbox_events, payment_manual_resolution_audit RESTART IDENTITY CASCADE");
    }

    @Test
    @DisplayName("resolve CONFIRM_REVIEW: FAILED / EXPIRED / EXPIRED / AVAILABLE, 사유 유지, Outbox 없음, 감사 1건, PG 미호출")
    void resolveConfirmReview() {
        Instant now = Instant.now();
        Ids ids = persistConfirmReview("c1", now.minusSeconds(300));

        service.resolve(ids.paymentId(), ADMIN_ID, "토스 콘솔 미승인 확인");

        assertEquals("FAILED", statusOf("payments", ids.paymentId()));
        assertEquals("ORDER_ID_MISMATCH", jdbcTemplate.queryForObject(
                "SELECT review_reason FROM payments WHERE id = ?", String.class, ids.paymentId()));
        assertEquals("EXPIRED", statusOf("reservation_groups", ids.groupId()));
        assertEquals("EXPIRED", statusOf("reservations", ids.reservationId()));
        assertEquals("AVAILABLE", statusOf("seats", ids.seatId()));
        assertEquals(0, outboxRepository.findAllByPaymentIdOrderByIdAsc(ids.paymentId()).size());

        Map<String, Object> audit = jdbcTemplate.queryForMap(
                "SELECT * FROM payment_manual_resolution_audit WHERE payment_id = ?", ids.paymentId());
        assertEquals("CONFIRM_REVIEW", audit.get("from_status"));
        assertEquals("FAILED", audit.get("to_status"));
        assertEquals("ORDER_ID_MISMATCH", audit.get("review_reason"));
        assertEquals(ADMIN_ID, ((Number) audit.get("admin_user_id")).longValue());
        assertEquals("토스 콘솔 미승인 확인", audit.get("reason"));
        verifyNoInteractions(paymentGateway);
    }

    @Test
    @DisplayName("resolve CANCEL_REVIEW: CANCELED / CANCELED / CANCELED / AVAILABLE + PaymentCanceled(source=MANUAL)")
    void resolveCancelReview() {
        Instant now = Instant.now();
        Ids ids = persistCancelReview("k1", now.minusSeconds(1000), now.minusSeconds(200));

        service.resolve(ids.paymentId(), ADMIN_ID, "토스 콘솔 전액 환불 확인");

        assertEquals("CANCELED", statusOf("payments", ids.paymentId()));
        assertEquals("CANCELED", statusOf("reservation_groups", ids.groupId()));
        assertEquals("CANCELED", statusOf("reservations", ids.reservationId()));
        assertEquals("AVAILABLE", statusOf("seats", ids.seatId()));
        List<PaymentOutboxEvent> events = outboxRepository.findAllByPaymentIdOrderByIdAsc(ids.paymentId());
        assertEquals(1, events.size());
        assertEquals("PaymentCanceled", events.getFirst().getEventType());
        assertEquals("MANUAL", events.getFirst().getPayload().path("source").asText());
        assertEquals(1, auditCount(ids.paymentId()));
        verifyNoInteractions(paymentGateway);
    }

    @Test
    @DisplayName("resolve 재호출은 409(IllegalStateException)이고 감사 행은 1건만 남는다")
    void resolveTwiceIsConflict() {
        Ids ids = persistConfirmReview("c2", Instant.now().minusSeconds(300));
        service.resolve(ids.paymentId(), ADMIN_ID, "첫 종결");

        assertThrows(IllegalStateException.class, () -> service.resolve(ids.paymentId(), ADMIN_ID, "두 번째"));

        assertEquals(1, auditCount(ids.paymentId()));
        assertEquals("FAILED", statusOf("payments", ids.paymentId()));
    }

    @Test
    @DisplayName("resolve: 없는 결제는 404(EntityNotFoundException)이고 감사 행이 없다")
    void resolveMissingPayment() {
        assertThrows(EntityNotFoundException.class, () -> service.resolve(999_999L, ADMIN_ID, "사유"));

        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payment_manual_resolution_audit", Integer.class));
    }

    @Test
    @DisplayName("findReviews: REVIEW 만, 진입 시각(confirm=confirming_at, cancel=canceling_at) 오름차순으로 반환한다")
    void findReviewsOrdersByGrayZoneEnteredAt() {
        Instant now = Instant.now();
        // 먼저 저장(id 작음) + confirming_at 이 가장 오래됐지만, 진입 시각(canceling_at)은 가장 최근이다.
        Ids cancelReview = persistCancelReview("k2", now.minusSeconds(1000), now.minusSeconds(100));
        Ids confirmReview = persistConfirmReview("c3", now.minusSeconds(300));
        persistConfirming("c4", now.minusSeconds(900)); // CONFIRMING 은 대상 아님

        List<PaymentReviewItem> items = service.findReviews();

        assertEquals(2, items.size());
        assertEquals(confirmReview.paymentId(), items.get(0).paymentId());
        assertEquals(PaymentStatus.CONFIRM_REVIEW, items.get(0).status());
        assertEquals(cancelReview.paymentId(), items.get(1).paymentId());
        assertEquals(PaymentStatus.CANCEL_REVIEW, items.get(1).status());
        assertEquals(PaymentReviewReason.PG_RESPONSE_MISMATCH, items.get(1).reviewReason());
        assertEquals(110_000, items.get(1).amount());
    }

    private Ids persistConfirmReview(String suffix, Instant confirmingAt) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            Instant now = Instant.now();
            Base base = base(suffix, now);
            Seat seat = new Seat(base.schedule(), "R-" + suffix, "VIP", 100_000, now);
            seat.hold();
            ReservationGroup group = new ReservationGroup(base.user(), now.minusSeconds(900), now.minusSeconds(60));
            Reservation reservation = new Reservation(base.user(), seat, group, now.minusSeconds(900), now.minusSeconds(60));
            Payment payment = new Payment(group, 100_000, now.minusSeconds(900), "order-" + suffix);
            payment.confirming(confirmingAt);
            payment.holdForConfirmReview(PaymentReviewReason.ORDER_ID_MISMATCH);
            persistAll(base.user(), base.event(), base.schedule(), seat, group, reservation, payment);
            return new Ids(payment.getId(), group.getId(), reservation.getId(), seat.getId());
        });
    }

    private Ids persistCancelReview(String suffix, Instant confirmingAt, Instant cancelingAt) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            Instant now = Instant.now();
            Base base = base(suffix, now);
            Seat seat = new Seat(base.schedule(), "R-" + suffix, "VIP", 100_000, now);
            seat.hold();
            seat.book();
            ReservationGroup group = new ReservationGroup(base.user(), now.minusSeconds(1200), now.plusSeconds(300));
            Reservation reservation = new Reservation(base.user(), seat, group, now.minusSeconds(1200), now.plusSeconds(300));
            reservation.confirm();
            group.confirm();
            Payment payment = new Payment(group, 100_000, now.minusSeconds(1200), "order-" + suffix);
            payment.confirming(confirmingAt);
            payment.approve("pay-key-" + suffix, "CARD", "DONE", confirmingAt.plusSeconds(1));
            payment.startCanceling(cancelingAt);
            payment.holdForCancelReview(PaymentReviewReason.PG_RESPONSE_MISMATCH);
            persistAll(base.user(), base.event(), base.schedule(), seat, group, reservation, payment);
            return new Ids(payment.getId(), group.getId(), reservation.getId(), seat.getId());
        });
    }

    private void persistConfirming(String suffix, Instant confirmingAt) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            Instant now = Instant.now();
            Base base = base(suffix, now);
            Seat seat = new Seat(base.schedule(), "R-" + suffix, "VIP", 100_000, now);
            seat.hold();
            ReservationGroup group = new ReservationGroup(base.user(), now.minusSeconds(900), now.plusSeconds(300));
            Reservation reservation = new Reservation(base.user(), seat, group, now.minusSeconds(900), now.plusSeconds(300));
            Payment payment = new Payment(group, 100_000, now.minusSeconds(900), "order-" + suffix);
            payment.confirming(confirmingAt);
            persistAll(base.user(), base.event(), base.schedule(), seat, group, reservation, payment);
        });
    }

    private Base base(String suffix, Instant now) {
        User user = new User("review-" + suffix + "@test.com", "encoded-password", "review " + suffix, now);
        Event event = new Event("review event " + suffix, "fixture", "venue", now.minusSeconds(3600), now);
        Schedule schedule = new Schedule(event, LocalDateTime.now().plusDays(1),
                LocalDateTime.now().plusDays(1).plusHours(2), now);
        return new Base(user, event, schedule);
    }

    private void persistAll(Object... entities) {
        for (Object entity : entities) {
            entityManager.persist(entity);
        }
        entityManager.flush();
    }

    private String statusOf(String table, Long id) {
        return jdbcTemplate.queryForObject("SELECT status FROM " + table + " WHERE id = ?", String.class, id);
    }

    private int auditCount(Long paymentId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payment_manual_resolution_audit WHERE payment_id = ?", Integer.class, paymentId);
    }

    private record Base(User user, Event event, Schedule schedule) {
    }

    private record Ids(Long paymentId, Long groupId, Long reservationId, Long seatId) {
    }
}
