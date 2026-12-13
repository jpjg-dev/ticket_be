package com.jipi.ticket_ledger.payment.application.recovery;

import com.jipi.ticket_ledger.payment.domain.Payment;
import com.jipi.ticket_ledger.payment.domain.PaymentRepository;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroup;
import com.jipi.ticket_ledger.support.PostgresTestContainerSupport;
import com.jipi.ticket_ledger.user.domain.User;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

// 보정 배치 대상(stale CONFIRMING/CANCELING) 조회의 grace 경계를 실제 Postgres 로 검증한다(#91 P5).
// 쿼리는 진입 시각 <= threshold(= now - grace) 만 고른다. grace 가 무시·반전되면 막 진입한 결제를 정상 흐름과 동시에 보정한다.
@SpringBootTest(properties = "app.scheduling.enabled=false")
class PaymentStaleQueryIntegrationTest extends PostgresTestContainerSupport {

    private static final Duration GRACE = Duration.ofMinutes(10);

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private PaymentRecoveryService paymentRecoveryService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @PersistenceContext
    private EntityManager entityManager;

    private final AtomicInteger sequence = new AtomicInteger();

    @BeforeEach
    void truncate() {
        jdbcTemplate.execute("TRUNCATE TABLE users, reservation_groups, reservations, payments RESTART IDENTITY CASCADE");
    }

    @Test
    @DisplayName("CONFIRMING: confirmingAt 이 threshold 이전·정각이면 포함, 1초 뒤면 제외, CONFIRMING 이 아니면 제외")
    void staleConfirmingQueryBoundary() {
        Instant threshold = Instant.parse("2026-12-04T00:00:00Z");
        List<Long> ids = persist(
                () -> confirming(threshold.minusSeconds(1)),
                () -> confirming(threshold),
                () -> confirming(threshold.plusSeconds(1)),
                () -> approved(threshold.minusSeconds(600))
        );

        List<Long> stale = paymentRepository.findStaleConfirmingIds(threshold, 0L, PageRequest.of(0, 20));

        assertEquals(List.of(ids.get(0), ids.get(1)), stale);
    }

    @Test
    @DisplayName("CONFIRMING: grace 10분이면 now-11분 진입은 보정 대상, now-9분 진입은 아직 대상 아님")
    void staleConfirmingServiceAppliesGrace() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        List<Long> ids = persist(
                () -> confirming(now.minus(Duration.ofMinutes(11))),
                () -> confirming(now.minus(Duration.ofMinutes(9)))
        );

        List<Long> stale = paymentRecoveryService.findStaleConfirmingPaymentIds(GRACE, 20);

        assertEquals(List.of(ids.get(0)), stale);
    }

    @Test
    @DisplayName("CANCELING: cancelingAt 이 threshold 이전·정각이면 포함, 1초 뒤면 제외, CANCELING 이 아니면 제외")
    void staleCancelingQueryBoundary() {
        Instant threshold = Instant.parse("2026-12-04T00:00:00Z");
        List<Long> ids = persist(
                () -> canceling(threshold.minusSeconds(1)),
                () -> canceling(threshold),
                () -> canceling(threshold.plusSeconds(1)),
                // cancelingAt 이 threshold 이전으로 채워진 비-CANCELING 행: 상태 조건이 없으면 포함돼 PG 취소를 다시 부른다.
                () -> canceled(threshold.minusSeconds(600))
        );

        List<Long> stale = paymentRepository.findStaleCancelingIds(threshold, 0L, PageRequest.of(0, 20));

        assertEquals(List.of(ids.get(0), ids.get(1)), stale);
    }

    @Test
    @DisplayName("CANCELING: grace 10분이면 now-11분 진입은 보정 대상, now-9분 진입은 아직 대상 아님")
    void staleCancelingServiceAppliesGrace() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        List<Long> ids = persist(
                () -> canceling(now.minus(Duration.ofMinutes(11))),
                () -> canceling(now.minus(Duration.ofMinutes(9)))
        );

        List<Long> stale = paymentRecoveryService.findStaleCancelingPaymentIds(GRACE, 20);

        assertEquals(List.of(ids.get(0)), stale);
    }

    @Test
    @DisplayName("#89: afterId 보다 큰 id 만 이어서 읽는다(CONFIRMING·CANCELING)")
    void staleQueriesResumeAfterCursor() {
        Instant threshold = Instant.parse("2026-12-04T00:00:00Z");
        List<Long> confirming = persist(
                () -> confirming(threshold.minusSeconds(3)),
                () -> confirming(threshold.minusSeconds(2)),
                () -> confirming(threshold.minusSeconds(1))
        );
        List<Long> canceling = persist(
                () -> canceling(threshold.minusSeconds(3)),
                () -> canceling(threshold.minusSeconds(2))
        );

        assertEquals(List.of(confirming.get(1), confirming.get(2)),
                paymentRepository.findStaleConfirmingIds(threshold, confirming.get(0), PageRequest.of(0, 20)));
        assertEquals(List.of(canceling.get(1)),
                paymentRepository.findStaleCancelingIds(threshold, canceling.get(0), PageRequest.of(0, 20)));
    }

    @SafeVarargs
    private List<Long> persist(java.util.function.Supplier<Payment>... factories) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            List<Payment> payments = java.util.Arrays.stream(factories).map(java.util.function.Supplier::get).toList();
            entityManager.flush();
            return payments.stream().map(Payment::getId).toList();
        });
    }

    private Payment confirming(Instant confirmingAt) {
        Payment payment = newPayment(confirmingAt);
        payment.confirming("pay-key", confirmingAt);
        entityManager.persist(payment);
        return payment;
    }

    private Payment approved(Instant at) {
        Payment payment = newPayment(at);
        payment.confirming("pay-key", at);
        payment.approve("pay-key-" + sequence.get(), "CARD", "DONE", at);
        payment.getReservationGroup().confirm();
        entityManager.persist(payment);
        return payment;
    }

    private Payment canceling(Instant cancelingAt) {
        Payment payment = newPayment(cancelingAt.minusSeconds(60));
        payment.confirming("pay-key", cancelingAt.minusSeconds(60));
        payment.approve("pay-key-" + sequence.get(), "CARD", "DONE", cancelingAt.minusSeconds(30));
        payment.getReservationGroup().confirm();
        payment.startCanceling(cancelingAt);
        entityManager.persist(payment);
        return payment;
    }

    private Payment canceled(Instant cancelingAt) {
        Payment payment = canceling(cancelingAt);
        payment.cancel(cancelingAt.plusSeconds(1));
        payment.getReservationGroup().cancel();
        return payment;
    }

    private Payment newPayment(Instant at) {
        int index = sequence.incrementAndGet();
        User user = new User("stale-query-" + index + "@test.com", "encoded-password", "stale query", at);
        ReservationGroup group = new ReservationGroup(user, at.minusSeconds(600), at.plusSeconds(600));
        entityManager.persist(user);
        entityManager.persist(group);
        return new Payment(group, 100_000, at.minusSeconds(600), "stale-order-" + index);
    }
}
