package com.jipi.ticket_ledger.payment.application;

import com.jipi.ticket_ledger.payment.application.confirm.PaymentConfirmService;
import com.jipi.ticket_ledger.event.domain.Event;
import com.jipi.ticket_ledger.global.exception.ForbiddenAccessException;
import com.jipi.ticket_ledger.event.domain.EventRepository;
import com.jipi.ticket_ledger.event.domain.Schedule;
import com.jipi.ticket_ledger.event.domain.ScheduleRepository;
import com.jipi.ticket_ledger.payment.domain.Payment;
import com.jipi.ticket_ledger.payment.domain.PaymentAmount;
import com.jipi.ticket_ledger.payment.domain.PaymentRepository;
import com.jipi.ticket_ledger.payment.domain.PaymentReviewReason;
import com.jipi.ticket_ledger.payment.domain.PaymentStatus;
import com.jipi.ticket_ledger.payment.infrastructure.TossCancelResponse;
import com.jipi.ticket_ledger.payment.infrastructure.TossConfirmResponse;
import com.jipi.ticket_ledger.payment.infrastructure.TossPaymentLookupResponse;
import com.jipi.ticket_ledger.payment.infrastructure.outbox.PaymentOutboxEvent;
import com.jipi.ticket_ledger.payment.infrastructure.outbox.PaymentOutboxEventRepository;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGateway;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import com.jipi.ticket_ledger.payment.application.recovery.PaymentRecoveryService;
import com.jipi.ticket_ledger.payment.presentation.PaymentApiController;
import com.jipi.ticket_ledger.payment.presentation.dto.ConfirmPaymentRequest;
import com.jipi.ticket_ledger.payment.presentation.dto.ConfirmPaymentResponse;
import com.jipi.ticket_ledger.reservation.application.ReservationExpirationTransactionService;
import com.jipi.ticket_ledger.reservation.domain.Reservation;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroup;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroupRepository;
import com.jipi.ticket_ledger.reservation.domain.ReservationGroupStatus;
import com.jipi.ticket_ledger.reservation.domain.ReservationRepository;
import com.jipi.ticket_ledger.reservation.domain.ReservationStatus;
import com.jipi.ticket_ledger.seat.domain.Seat;
import com.jipi.ticket_ledger.seat.domain.SeatRepository;
import com.jipi.ticket_ledger.seat.domain.SeatStatus;
import com.jipi.ticket_ledger.support.PostgresTestContainerSupport;
import com.jipi.ticket_ledger.user.domain.User;
import com.jipi.ticket_ledger.user.domain.UserRepository;
import jakarta.persistence.EntityNotFoundException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayException;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayPaymentNotFoundException;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@SpringBootTest(properties = {
        "spring.jpa.show-sql=false",
        "logging.level.org.hibernate.SQL=OFF",
        "logging.level.org.hibernate.orm.jdbc.bind=OFF",
        "logging.level.org.hibernate.type.descriptor.sql=OFF"
})
class PaymentServiceIntegrationTest extends PostgresTestContainerSupport {

    @MockitoBean
    private PaymentGateway paymentGateway;

    @Autowired
    private PaymentService paymentService;

    @Autowired
    private PaymentPreparationService paymentPreparationService;

    @Autowired
    private PaymentConfirmService paymentConfirmService;

    @Autowired
    private PaymentRecoveryService paymentRecoveryService;

    @Autowired
    private PaymentApiController payMentController;

    @Autowired
    private ReservationExpirationTransactionService expirationTransactionService;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private PaymentOutboxEventRepository paymentOutboxEventRepository;

    @Autowired
    private ReservationRepository reservationRepository;

    @Autowired
    private ReservationGroupRepository reservationGroupRepository;

    @Autowired
    private SeatRepository seatRepository;

    @Autowired
    private ScheduleRepository scheduleRepository;

    @Autowired
    private EventRepository eventRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private jakarta.persistence.EntityManagerFactory entityManagerFactory;

    @Autowired
    private CircuitBreakerRegistry circuitBreakerRegistry;

    private final Set<Long> paymentIds = new LinkedHashSet<>();
    private final Set<Long> savedReservationIds = new LinkedHashSet<>();
    private final Set<Long> reservationGroupIds = new LinkedHashSet<>();
    private final Set<Long> seatIds = new LinkedHashSet<>();
    private final Set<Long> scheduleIds = new LinkedHashSet<>();
    private final Set<Long> eventIds = new LinkedHashSet<>();
    private final Set<Long> userIds = new LinkedHashSet<>();

    @AfterEach
    void cleanup() {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status -> {
            paymentOutboxEventRepository.deleteAllInBatch();
            paymentIds.forEach(paymentRepository::deleteById);
            savedReservationIds.forEach(reservationRepository::deleteById);
            reservationGroupIds.forEach(reservationGroupRepository::deleteById);
            seatIds.forEach(seatRepository::deleteById);
            scheduleIds.forEach(scheduleRepository::deleteById);
            eventIds.forEach(eventRepository::deleteById);
            userIds.forEach(userRepository::deleteById);
        });

        paymentIds.clear();
        savedReservationIds.clear();
        reservationGroupIds.clear();
        seatIds.clear();
        scheduleIds.clear();
        eventIds.clear();
        userIds.clear();
    }

    @Test
    @DisplayName("readyPayment: 실제 DB에서 READY 결제를 생성하고 중복 요청은 기존 결제를 재사용한다")
    void readyPaymentCreateAndReuse() {
        Fixture fixture = createPendingReservationFixture(false);

        Payment first = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
        Payment second = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);

        paymentIds.add(first.getId());

        assertEquals(first.getId(), second.getId());
        assertEquals(PaymentStatus.READY, first.getStatus());
        assertEquals(fixture.price, first.getAmount());
        assertNotNull(first.getOrderId());

        long paymentCount = paymentRepository.findAll().stream()
                .filter(p -> p.getReservationGroup().getId().equals(fixture.reservationGroupId))
                .count();
        assertEquals(1L, paymentCount);
    }

    @Test
    @DisplayName("readyPayment: PostgreSQL에서 동시 요청은 같은 결제 한 건으로 수렴한다")
    void readyPaymentConcurrentRequestsConvergeToSamePayment() throws Exception {
        Fixture fixture = createPendingReservationFixture(false);
        int requestCount = 8;
        CountDownLatch readyLatch = new CountDownLatch(requestCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(requestCount);
        List<Future<Long>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < requestCount; i++) {
                futures.add(executor.submit(() -> {
                    readyLatch.countDown();
                    startLatch.await();
                    return paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId).getId();
                }));
            }

            assertTrue(readyLatch.await(5, TimeUnit.SECONDS));
            startLatch.countDown();

            Set<Long> resultPaymentIds = new LinkedHashSet<>();
            for (Future<Long> future : futures) {
                resultPaymentIds.add(future.get(10, TimeUnit.SECONDS));
            }

            assertEquals(1, resultPaymentIds.size());
            paymentIds.add(resultPaymentIds.iterator().next());

            long paymentCount = paymentRepository.findAll().stream()
                    .filter(payment -> payment.getReservationGroup().getId().equals(fixture.reservationGroupId))
                    .count();
            assertEquals(1L, paymentCount);
        } finally {
            startLatch.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("readyPayment/status: 다른 사용자는 결제를 준비하거나 조회할 수 없다")
    void paymentResourceOwnerRequired() {
        Fixture fixture = createPendingReservationFixture(false);
        User otherUser = userRepository.save(new User(
                "payment-other-" + System.nanoTime() + "@test.com",
                "password",
                "다른사용자",
                LocalDateTime.now()
        ));
        userIds.add(otherUser.getId());

        assertThrows(ForbiddenAccessException.class,
                () -> paymentService.readyPaymentResult(fixture.reservationGroupId, otherUser.getId()));
        assertTrue(paymentRepository.findByReservationGroupId(fixture.reservationGroupId).isEmpty());

        var ready = paymentService.readyPaymentResult(fixture.reservationGroupId, fixture.userId);
        paymentIds.add(ready.paymentId());

        assertThrows(ForbiddenAccessException.class,
                () -> paymentService.getPaymentStatusResult(ready.paymentId(), otherUser.getId()));
        assertEquals(PaymentStatus.READY,
                paymentService.getPaymentStatusResult(ready.paymentId(), fixture.userId).paymentStatus());
    }

    @Test
    @DisplayName("readyPayment: 결제 준비와 만료가 동시에 실행돼도 만료 상태로 수렴한다")
    void readyPaymentAndExpirationConverge() throws Exception {
        Fixture fixture = createPendingReservationFixture(true);
        CountDownLatch startLatch = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);

        try {
            Future<Boolean> readyFuture = executor.submit(() -> {
                startLatch.await();
                try {
                    paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
                    return true;
                } catch (IllegalStateException expected) {
                    return false;
                }
            });
            Future<Integer> expirationFuture = executor.submit(() -> {
                startLatch.await();
                return expirationTransactionService.expireGroup(fixture.reservationGroupId, "SCHEDULER");
            });

            startLatch.countDown();

            assertFalse(readyFuture.get(5, TimeUnit.SECONDS));
            assertTrue(expirationFuture.get(5, TimeUnit.SECONDS) >= 0);
        } finally {
            executor.shutdownNow();
        }

        ReservationGroup group = reservationGroupRepository.findById(fixture.reservationGroupId).orElseThrow();
        List<Reservation> reservations = reservationRepository.findByReservationGroupIdWithSeat(fixture.reservationGroupId);
        List<Seat> seats = seatRepository.findAllById(fixture.seatIds);
        Payment payment = paymentRepository.findByReservationGroupId(fixture.reservationGroupId).orElse(null);
        if (payment != null) {
            paymentIds.add(payment.getId());
        }

        assertEquals(ReservationGroupStatus.EXPIRED, group.getStatus());
        assertTrue(reservations.stream().allMatch(reservation -> reservation.getStatus() == ReservationStatus.EXPIRED));
        assertTrue(seats.stream().allMatch(seat -> seat.getStatus() == SeatStatus.AVAILABLE));
        assertTrue(payment == null || payment.getStatus() == PaymentStatus.FAILED);
    }

    @Test
    @DisplayName("readyPayment: 만료된 예약이면 예외가 발생하고 트랜잭션 롤백으로 기존 상태가 유지된다")
    void readyPaymentExpiredReservation() {
        Fixture fixture = createPendingReservationFixture(true);

        assertThrows(IllegalStateException.class,
                () -> paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId));

        Reservation updatedReservation = reservationRepository.findById(fixture.firstReservationId).orElseThrow();
        Seat updatedSeat = seatRepository.findById(fixture.seatId).orElseThrow();

        assertEquals(ReservationStatus.PENDING, updatedReservation.getStatus());
        assertEquals(SeatStatus.HELD, updatedSeat.getStatus());
        assertTrue(paymentRepository.findByReservationGroupId(fixture.reservationGroupId).isEmpty());
    }

    @Test
    @DisplayName("confirmPaymentResult: 타인 주문 승인은 403, 결제는 READY 그대로이고 PG 를 호출하지 않는다")
    void confirmPaymentResultRejectsNonOwnerBeforeAnySideEffect() {
        Fixture fixture = createPendingReservationFixture(false);
        Payment ready = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
        paymentIds.add(ready.getId());
        int totalAmountWithVat = amountWithVat(ready.getAmount());

        assertThrows(ForbiddenAccessException.class, () -> paymentService.confirmPaymentResult(
                "pay-key-stranger", ready.getOrderId(), totalAmountWithVat, fixture.userId + 999_999L));
        assertThrows(ForbiddenAccessException.class, () -> paymentService.confirmPaymentResult(
                "pay-key-anonymous", ready.getOrderId(), totalAmountWithVat, null));

        assertEquals(PaymentStatus.READY, paymentRepository.findById(ready.getId()).orElseThrow().getStatus());
        verifyNoInteractions(paymentGateway);
    }

    @Test
    @DisplayName("readyPayment: 요청자가 없거나(null) 타인이면 403 — 소유자 검증을 건너뛰는 경로가 없다")
    void readyPaymentRejectsMissingOrForeignRequester() {
        Fixture fixture = createPendingReservationFixture(false);

        assertThrows(ForbiddenAccessException.class,
                () -> paymentPreparationService.readyPayment(fixture.reservationGroupId, null));
        assertThrows(ForbiddenAccessException.class,
                () -> paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId + 999_999L));
        assertTrue(paymentRepository.findByReservationGroupId(fixture.reservationGroupId).isEmpty());
    }

    @Test
    @DisplayName("OSIV 끔: tx1(CONFIRMING) 후 PG 호출 중 다른 트랜잭션이 CONFIRM_REVIEW 로 바꾸면 tx2 재확인이 이를 보고 승인하지 않는다")
    void confirmTx2SeesConcurrentChangeWithoutOsiv() throws Exception {
        PaymentStatus finalStatus = confirmWhileAnotherTransactionMovesToReview(false);

        assertEquals(PaymentStatus.CONFIRM_REVIEW, finalStatus);
    }

    @Test
    @DisplayName("OSIV 켬(재현 기록): 요청 동안 영속성 컨텍스트를 공유하면 tx2 의 FOR UPDATE 재조회가 tx1 시점의 낡은 엔티티를 돌려줘 CONFIRM_REVIEW 를 APPROVED 로 덮어쓴다")
    void confirmTx2ReadsStaleEntityWithOsiv() throws Exception {
        PaymentStatus finalStatus = confirmWhileAnotherTransactionMovesToReview(true);

        // 운영 설정은 OSIV 를 끈다(spring.jpa.open-in-view=false). 이 테스트는 켰을 때의 위험을 근거로 남긴다.
        assertEquals(PaymentStatus.APPROVED, finalStatus,
                "이 테스트가 실패하면 Hibernate 의 락 재조회 동작(관리 중 엔티티 상태를 다시 읽지 않음)이 바뀐 것이다. "
                        + "실제 회귀 방어는 OSIV 끔 테스트(confirmTx2SeesConcurrentChangeWithoutOsiv)다.");
    }

    /**
     * 결제 승인(tx1 → PG 호출 → tx2) 도중, PG 호출 시점에 다른 스레드·트랜잭션이 결제를 CONFIRM_REVIEW 로 바꾼다.
     * osiv=true 면 OpenEntityManagerInViewInterceptor 와 똑같이 호출 스레드에 EntityManager 를 바인딩해
     * tx1·tx2 가 한 영속성 컨텍스트를 공유하게 한다. 반환값은 DB 의 최종 결제 상태.
     */
    private PaymentStatus confirmWhileAnotherTransactionMovesToReview(boolean osiv) throws Exception {
        Fixture fixture = createPendingReservationFixture(false);
        Payment ready = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
        paymentIds.add(ready.getId());
        int totalAmountWithVat = amountWithVat(ready.getAmount());

        ExecutorService other = Executors.newSingleThreadExecutor();
        try {
            when(paymentGateway.confirm(anyString(), anyString(), anyInt(), anyString())).thenAnswer(invocation -> {
                // tx1 은 이미 CONFIRMING 을 커밋했다. 별도 스레드(별도 EntityManager)에서 보정·관리자 경로처럼 상태를 바꾼다.
                other.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                        paymentRepository.findById(ready.getId()).orElseThrow()
                                .holdForConfirmReview(PaymentReviewReason.PG_RESPONSE_MISMATCH))).get(10, TimeUnit.SECONDS);
                return new TossConfirmResponse("pay-key-osiv", ready.getOrderId(), "DONE", "CARD", totalAmountWithVat, "KRW");
            });

            jakarta.persistence.EntityManager boundEntityManager = null;
            if (osiv) {
                boundEntityManager = entityManagerFactory.createEntityManager();
                org.springframework.transaction.support.TransactionSynchronizationManager.bindResource(
                        entityManagerFactory, new org.springframework.orm.jpa.EntityManagerHolder(boundEntityManager));
            }
            try {
                paymentConfirmService.confirm("pay-key-osiv", ready.getOrderId(), totalAmountWithVat);
            } catch (IllegalStateException expectedWithoutOsiv) {
                // tx2 가 락 후 재확인에서 CONFIRMING 이 아님을 보면 "승인 진행 중인 결제만 확정할 수 있습니다." 로 거절한다.
            } finally {
                if (osiv) {
                    org.springframework.transaction.support.TransactionSynchronizationManager.unbindResource(entityManagerFactory);
                    boundEntityManager.close();
                }
            }
        } finally {
            other.shutdownNow();
        }
        return paymentRepository.findById(ready.getId()).orElseThrow().getStatus();
    }

    @Test
    @DisplayName("confirmPayment: 실제 DB에서 결제 승인 시 Payment/Reservation/Seat 상태가 함께 확정된다")
    void confirmPaymentSuccess() {
        Fixture fixture = createPendingReservationFixture(false);
        Payment ready = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
        paymentIds.add(ready.getId());
        int totalAmountWithVat = amountWithVat(ready.getAmount());

        when(paymentGateway.confirm(anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(new TossConfirmResponse(
                        "pay-key-success",
                        ready.getOrderId(),
                        "DONE",
                        "CARD",
                        totalAmountWithVat,
                        "KRW"
                ));

        Payment approved = paymentConfirmService.confirm("pay-key-success", ready.getOrderId(), totalAmountWithVat);

        Reservation reservation = reservationRepository.findById(fixture.firstReservationId).orElseThrow();
        Seat seat = seatRepository.findById(fixture.seatId).orElseThrow();

        assertEquals(PaymentStatus.APPROVED, approved.getStatus());
        assertEquals("pay-key-success", approved.getPaymentKey());
        assertEquals("DONE", approved.getPgStatus());
        assertEquals("CARD", approved.getMethod());

        assertEquals(ReservationStatus.CONFIRMED, reservation.getStatus());
        assertEquals(SeatStatus.BOOKED, seat.getStatus());
    }

    @Test
    @DisplayName("confirmPayment: confirm breaker OPEN admission은 실제 DB의 READY 상태를 보존한다")
    void confirmPaymentOpenCircuitAdmissionKeepsReadyInDatabase() {
        Fixture fixture = createPendingReservationFixture(false);
        Payment ready = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
        paymentIds.add(ready.getId());
        CircuitBreaker confirmCircuit = circuitBreakerRegistry.circuitBreaker("paymentConfirm");
        confirmCircuit.transitionToForcedOpenState();

        try {
            assertThrows(PaymentGatewayException.class,
                    () -> paymentConfirmService.confirm(
                            "pay-key-open-admission",
                            ready.getOrderId(),
                            amountWithVat(ready.getAmount())
                    ));

            Payment persisted = paymentRepository.findById(ready.getId()).orElseThrow();
            assertEquals(PaymentStatus.READY, persisted.getStatus());
            verify(paymentGateway, never()).confirm(anyString(), anyString(), anyInt(), anyString());
        } finally {
            confirmCircuit.reset();
        }
    }

    @Test
    @DisplayName("confirmPayment: 동일 orderId 승인 동시 요청은 중복 결제를 만들지 않고 확정 상태로 수렴한다")
    void confirmPaymentDuplicateRequestConvergesWithoutDuplicatePayment() throws Exception {
        Fixture fixture = createPendingReservationFixture(false, 2);
        Payment ready = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
        paymentIds.add(ready.getId());
        int totalAmountWithVat = amountWithVat(ready.getAmount());
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch confirmReachedPg = new CountDownLatch(2);
        CountDownLatch releasePg = new CountDownLatch(1);

        when(paymentGateway.confirm(anyString(), anyString(), anyInt(), anyString()))
                .thenAnswer(invocation -> {
                    confirmReachedPg.countDown();
                    if (!releasePg.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("PG 응답 대기 제어에 실패했습니다.");
                    }
                    return new TossConfirmResponse(
                            "pay-key-duplicate-confirm",
                            ready.getOrderId(),
                            "DONE",
                            "CARD",
                            totalAmountWithVat,
                            "KRW"
                    );
                });

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Payment> first = executor.submit(() -> {
                startLatch.await();
                return paymentConfirmService.confirm("pay-key-duplicate-confirm", ready.getOrderId(), totalAmountWithVat);
            });
            Future<Payment> second = executor.submit(() -> {
                startLatch.await();
                return paymentConfirmService.confirm("pay-key-duplicate-confirm", ready.getOrderId(), totalAmountWithVat);
            });

            startLatch.countDown();
            assertTrue(confirmReachedPg.await(10, TimeUnit.SECONDS), "두 승인 요청이 PG 호출 지점까지 진입해야 합니다.");
            releasePg.countDown();

            assertEquals(PaymentStatus.APPROVED, first.get(10, TimeUnit.SECONDS).getStatus());
            assertEquals(PaymentStatus.APPROVED, second.get(10, TimeUnit.SECONDS).getStatus());
        } finally {
            startLatch.countDown();
            releasePg.countDown();
            executor.shutdownNow();
        }

        Payment payment = paymentRepository.findById(ready.getId()).orElseThrow();
        ReservationGroup group = reservationGroupRepository.findById(fixture.reservationGroupId).orElseThrow();
        List<Reservation> reservations = reservationRepository.findByReservationGroupIdWithSeat(fixture.reservationGroupId);
        List<Seat> seats = seatRepository.findAllById(fixture.seatIds);
        long paymentCount = paymentRepository.findAll().stream()
                .filter(candidate -> candidate.getReservationGroup().getId().equals(fixture.reservationGroupId))
                .count();
        long approvedPaymentCount = paymentRepository.findAll().stream()
                .filter(candidate -> candidate.getReservationGroup().getId().equals(fixture.reservationGroupId))
                .filter(candidate -> candidate.getStatus() == PaymentStatus.APPROVED)
                .count();

        verify(paymentGateway, times(2))
                .confirm("pay-key-duplicate-confirm", ready.getOrderId(), totalAmountWithVat, "confirm:" + ready.getOrderId());
        assertEquals(1L, paymentCount);
        assertEquals(1L, approvedPaymentCount);
        assertEquals(PaymentStatus.APPROVED, payment.getStatus());
        assertEquals(ReservationGroupStatus.CONFIRMED, group.getStatus());
        assertTrue(reservations.stream().allMatch(reservation -> reservation.getStatus() == ReservationStatus.CONFIRMED));
        assertTrue(seats.stream().allMatch(seat -> seat.getStatus() == SeatStatus.BOOKED));
    }

    @Test
    @DisplayName("confirmPayment: 승인과 만료가 경합하면 먼저 락을 획득한 승인 상태만 남는다")
    void confirmPaymentWinsAgainstConcurrentExpiration() throws Exception {
        Fixture fixture = createPendingReservationFixture(false);
        ReservationGroup reservationGroup = reservationGroupRepository.findById(fixture.reservationGroupId).orElseThrow();
        Instant expiresAt = Instant.now().plusSeconds(2);
        ReflectionTestUtils.setField(reservationGroup, "expiresAt", expiresAt);
        reservationGroupRepository.saveAndFlush(reservationGroup);

        Payment ready = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
        paymentIds.add(ready.getId());
        int totalAmountWithVat = amountWithVat(ready.getAmount());
        CountDownLatch confirmReachedPg = new CountDownLatch(1);
        CountDownLatch releasePg = new CountDownLatch(1);

        when(paymentGateway.confirm(anyString(), anyString(), anyInt(), anyString()))
                .thenAnswer(invocation -> {
                    confirmReachedPg.countDown();
                    if (!releasePg.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("PG 응답 대기 제어에 실패했습니다.");
                    }
                    return new TossConfirmResponse(
                            "pay-key-concurrent-confirm",
                            ready.getOrderId(),
                            "DONE",
                            "CARD",
                            totalAmountWithVat,
                            "KRW"
                    );
                });

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Payment> confirmFuture = executor.submit(
                    () -> paymentConfirmService.confirm("pay-key-concurrent-confirm", ready.getOrderId(), totalAmountWithVat)
            );
            assertTrue(confirmReachedPg.await(10, TimeUnit.SECONDS), "승인 요청이 PG 호출 지점까지 진입해야 합니다.");

            long millisUntilExpired = Duration.between(Instant.now(), expiresAt).toMillis();
            if (millisUntilExpired > 0) {
                Thread.sleep(millisUntilExpired + 100);
            }

            Future<Integer> expirationFuture = executor.submit(
                    () -> expirationTransactionService.expireGroup(fixture.reservationGroupId, "SCHEDULER")
            );

            assertEquals(0, expirationFuture.get(10, TimeUnit.SECONDS));

            releasePg.countDown();

            assertEquals(PaymentStatus.APPROVED, confirmFuture.get(10, TimeUnit.SECONDS).getStatus());
        } finally {
            releasePg.countDown();
            executor.shutdownNow();
        }

        Payment payment = paymentRepository.findById(ready.getId()).orElseThrow();
        ReservationGroup group = reservationGroupRepository.findById(fixture.reservationGroupId).orElseThrow();
        List<Reservation> reservations = reservationRepository.findByReservationGroupIdWithSeat(fixture.reservationGroupId);
        List<Seat> seats = seatRepository.findAllById(fixture.seatIds);

        assertEquals(PaymentStatus.APPROVED, payment.getStatus());
        assertEquals(ReservationGroupStatus.CONFIRMED, group.getStatus());
        assertTrue(reservations.stream().allMatch(reservation -> reservation.getStatus() == ReservationStatus.CONFIRMED));
        assertTrue(seats.stream().allMatch(seat -> seat.getStatus() == SeatStatus.BOOKED));
    }

    @Test
    @DisplayName("confirmPayment: 이미 만료된 결제에 승인과 만료가 경합하면 만료 상태만 남는다")
    void expirationWinsAgainstConcurrentConfirmPayment() throws Exception {
        Fixture fixture = createPendingReservationFixture(true);
        Payment ready = paymentRepository.save(new Payment(
                reservationGroupRepository.findById(fixture.reservationGroupId).orElseThrow(),
                fixture.price,
                Instant.now(),
                "expired-concurrent-order-" + System.nanoTime()
        ));
        paymentIds.add(ready.getId());
        int totalAmountWithVat = amountWithVat(ready.getAmount());
        CountDownLatch startLatch = new CountDownLatch(1);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Payment> confirmFuture = executor.submit(() -> {
                startLatch.await();
                return paymentConfirmService.confirm("pay-key-expired-concurrent", ready.getOrderId(), totalAmountWithVat);
            });
            Future<Integer> expirationFuture = executor.submit(() -> {
                startLatch.await();
                return expirationTransactionService.expireGroup(fixture.reservationGroupId, "SCHEDULER");
            });

            startLatch.countDown();

            Exception confirmationFailure = assertThrows(
                    Exception.class,
                    () -> confirmFuture.get(10, TimeUnit.SECONDS)
            );
            assertInstanceOf(IllegalStateException.class, confirmationFailure.getCause());
            assertEquals(1, expirationFuture.get(10, TimeUnit.SECONDS));
        } finally {
            startLatch.countDown();
            executor.shutdownNow();
        }

        Payment payment = paymentRepository.findById(ready.getId()).orElseThrow();
        ReservationGroup group = reservationGroupRepository.findById(fixture.reservationGroupId).orElseThrow();
        List<Reservation> reservations = reservationRepository.findByReservationGroupIdWithSeat(fixture.reservationGroupId);
        List<Seat> seats = seatRepository.findAllById(fixture.seatIds);

        assertEquals(PaymentStatus.FAILED, payment.getStatus());
        assertEquals(ReservationGroupStatus.EXPIRED, group.getStatus());
        assertTrue(reservations.stream().allMatch(reservation -> reservation.getStatus() == ReservationStatus.EXPIRED));
        assertTrue(seats.stream().allMatch(seat -> seat.getStatus() == SeatStatus.AVAILABLE));
        verifyNoInteractions(paymentGateway);
    }

    @Test
    @DisplayName("confirmPayment: PG 응답 타임아웃이어도 조회 결과가 DONE이면 실제 DB 상태를 승인으로 확정한다")
    void confirmPaymentReconcileAfterTimeout() {
        Fixture fixture = createPendingReservationFixture(false);
        Payment ready = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
        paymentIds.add(ready.getId());
        int totalAmountWithVat = amountWithVat(ready.getAmount());

        when(paymentGateway.confirm(anyString(), anyString(), anyInt(), anyString()))
                .thenThrow(new PaymentGatewayException("timeout"));
        when(paymentGateway.getPaymentByPaymentKey("pay-key-reconcile"))
                .thenReturn(new TossPaymentLookupResponse(
                        "pay-key-reconcile",
                        ready.getOrderId(),
                        "DONE",
                        "CARD",
                        totalAmountWithVat,
                        "KRW"
                ));

        Payment approved = paymentConfirmService.confirm("pay-key-reconcile", ready.getOrderId(), totalAmountWithVat);

        Reservation reservation = reservationRepository.findById(fixture.firstReservationId).orElseThrow();
        Seat seat = seatRepository.findById(fixture.seatId).orElseThrow();

        assertEquals(PaymentStatus.APPROVED, approved.getStatus());
        assertEquals("pay-key-reconcile", approved.getPaymentKey());
        assertEquals("DONE", approved.getPgStatus());
        assertEquals("CARD", approved.getMethod());
        assertEquals(ReservationStatus.CONFIRMED, reservation.getStatus());
        assertEquals(SeatStatus.BOOKED, seat.getStatus());
    }

    @Test
    @DisplayName("recoverConfirmingPayments: 오래된 CONFIRMING 결제는 PG DONE 조회 결과로 승인 상태에 수렴한다")
    void recoverConfirmingPaymentDone() {
        Fixture fixture = createPendingReservationFixture(false);
        Payment ready = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
        paymentIds.add(ready.getId());
        int totalAmountWithVat = amountWithVat(ready.getAmount());

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status -> {
            Payment payment = paymentRepository.findById(ready.getId()).orElseThrow();
            payment.confirming("pay-key-recovered", java.time.Instant.now());
            ReflectionTestUtils.setField(payment, "confirmingAt", Instant.now().minus(Duration.ofMinutes(10)));
        });

        when(paymentGateway.getPaymentByPaymentKey("pay-key-recovered"))
                .thenReturn(new TossPaymentLookupResponse(
                        "pay-key-recovered",
                        ready.getOrderId(),
                        "DONE",
                        "CARD",
                        totalAmountWithVat,
                        "KRW"
                ));

        int recoveredCount = paymentRecoveryService.reconcileStaleConfirmingPayments(java.time.Duration.ZERO, Integer.MAX_VALUE);

        Payment payment = paymentRepository.findById(ready.getId()).orElseThrow();
        Reservation reservation = reservationRepository.findById(fixture.firstReservationId).orElseThrow();
        Seat seat = seatRepository.findById(fixture.seatId).orElseThrow();
        PaymentOutboxEvent outboxEvent = paymentOutboxEventRepository
                .findAllByPaymentIdOrderByIdAsc(ready.getId())
                .getFirst();

        assertEquals(1, recoveredCount);
        assertEquals(PaymentStatus.APPROVED, payment.getStatus());
        assertEquals("pay-key-recovered", payment.getPaymentKey());
        assertEquals(ReservationStatus.CONFIRMED, reservation.getStatus());
        assertEquals(SeatStatus.BOOKED, seat.getStatus());
        assertEquals("PaymentApproved", outboxEvent.getEventType());
        assertEquals("RECOVERY", outboxEvent.getPayload().path("source").asText());
    }

    @Test
    @DisplayName("recoverConfirmingPayments: PG 처리 중이면 유지하고 다음 조회가 DONE일 때 승인 상태로 수렴한다")
    void recoverConfirmingPaymentProcessingThenDone() {
        Fixture fixture = createPendingReservationFixture(false);
        Payment ready = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
        paymentIds.add(ready.getId());
        int totalAmountWithVat = amountWithVat(ready.getAmount());

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status -> {
            Payment payment = paymentRepository.findById(ready.getId()).orElseThrow();
            payment.confirming("pay-key-processing", java.time.Instant.now());
            ReflectionTestUtils.setField(payment, "confirmingAt", Instant.now().minus(Duration.ofMinutes(10)));
        });

        when(paymentGateway.getPaymentByPaymentKey("pay-key-processing"))
                .thenReturn(
                        new TossPaymentLookupResponse(
                                "pay-key-processing",
                                ready.getOrderId(),
                                "IN_PROGRESS",
                                "CARD",
                                totalAmountWithVat,
                                "KRW"
                        ),
                        new TossPaymentLookupResponse(
                                "pay-key-processing",
                                ready.getOrderId(),
                                "DONE",
                                "CARD",
                                totalAmountWithVat,
                                "KRW"
                        )
                );

        int firstRecoveredCount = paymentRecoveryService.reconcileStaleConfirmingPayments(Duration.ZERO, Integer.MAX_VALUE);

        Payment processing = paymentRepository.findById(ready.getId()).orElseThrow();
        Reservation pendingReservation = reservationRepository.findById(fixture.firstReservationId).orElseThrow();
        Seat heldSeat = seatRepository.findById(fixture.seatId).orElseThrow();
        assertEquals(0, firstRecoveredCount);
        assertEquals(PaymentStatus.CONFIRMING, processing.getStatus());
        assertEquals(ReservationStatus.PENDING, pendingReservation.getStatus());
        assertEquals(SeatStatus.HELD, heldSeat.getStatus());

        int secondRecoveredCount = paymentRecoveryService.reconcileStaleConfirmingPayments(Duration.ZERO, Integer.MAX_VALUE);

        Payment approved = paymentRepository.findById(ready.getId()).orElseThrow();
        Reservation confirmedReservation = reservationRepository.findById(fixture.firstReservationId).orElseThrow();
        Seat bookedSeat = seatRepository.findById(fixture.seatId).orElseThrow();
        assertEquals(1, secondRecoveredCount);
        assertEquals(PaymentStatus.APPROVED, approved.getStatus());
        assertEquals(ReservationStatus.CONFIRMED, confirmedReservation.getStatus());
        assertEquals(SeatStatus.BOOKED, bookedSeat.getStatus());
        verify(paymentGateway, times(2)).getPaymentByPaymentKey("pay-key-processing");
    }

    @Test
    @DisplayName("recoverConfirmingPayments: 설정된 batch-size 만큼만 오래된 CONFIRMING 결제를 보정한다")
    void recoverConfirmingPaymentsUsesConfiguredBatchSize() {
        Fixture firstFixture = createPendingReservationFixture(false);
        Payment firstReady = paymentPreparationService.readyPayment(firstFixture.reservationGroupId, firstFixture.userId);
        paymentIds.add(firstReady.getId());
        int firstTotalAmountWithVat = amountWithVat(firstReady.getAmount());

        Fixture secondFixture = createPendingReservationFixture(false);
        Payment secondReady = paymentPreparationService.readyPayment(secondFixture.reservationGroupId, secondFixture.userId);
        paymentIds.add(secondReady.getId());

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status -> {
            Payment firstPayment = paymentRepository.findById(firstReady.getId()).orElseThrow();
            firstPayment.confirming("pay-key-batch-first", java.time.Instant.now());
            ReflectionTestUtils.setField(firstPayment, "confirmingAt", Instant.now().minus(Duration.ofMinutes(10)));

            Payment secondPayment = paymentRepository.findById(secondReady.getId()).orElseThrow();
            secondPayment.confirming("pay-key-batch-second", java.time.Instant.now());
            ReflectionTestUtils.setField(secondPayment, "confirmingAt", Instant.now().minus(Duration.ofMinutes(10)));
        });

        when(paymentGateway.getPaymentByPaymentKey("pay-key-batch-first"))
                .thenReturn(new TossPaymentLookupResponse(
                        "pay-key-batch-first",
                        firstReady.getOrderId(),
                        "DONE",
                        "CARD",
                        firstTotalAmountWithVat,
                        "KRW"
                ));

        int recoveredCount = paymentRecoveryService.reconcileStaleConfirmingPayments(Duration.ZERO, 1);

        Payment firstPayment = paymentRepository.findById(firstReady.getId()).orElseThrow();
        Payment secondPayment = paymentRepository.findById(secondReady.getId()).orElseThrow();

        assertEquals(1, recoveredCount);
        assertEquals(PaymentStatus.APPROVED, firstPayment.getStatus());
        assertEquals(PaymentStatus.CONFIRMING, secondPayment.getStatus());
        verify(paymentGateway, times(1)).getPaymentByPaymentKey("pay-key-batch-first");
        verify(paymentGateway, never()).getPaymentByPaymentKey("pay-key-batch-second");
    }

    @Test
    @DisplayName("#88 recoverConfirmingPayments: 보류 시간이 지났어도 CONFIRMING 진입 뒤 좌석이 HELD 면 PG DONE + 일치 → 환불 없이 승인한다")
    void recoverConfirmingPaymentDoneAfterHoldExpiryApproves() {
        Fixture fixture = createPendingReservationFixture(true); // 만료된 예약: group expiresAt 과거, 좌석은 아직 HELD
        Payment ready = paymentRepository.save(new Payment(
                reservationGroupRepository.findById(fixture.reservationGroupId).orElseThrow(),
                fixture.price,
                Instant.now(),
                "expired-confirming-order-" + System.nanoTime()
        ));
        paymentIds.add(ready.getId());
        int totalAmountWithVat = amountWithVat(ready.getAmount());

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status -> {
            Payment payment = paymentRepository.findById(ready.getId()).orElseThrow();
            payment.confirming("pay-key-refunded", java.time.Instant.now());
            ReflectionTestUtils.setField(payment, "confirmingAt", Instant.now().minus(Duration.ofMinutes(10)));
        });

        when(paymentGateway.getPaymentByPaymentKey("pay-key-refunded"))
                .thenReturn(new TossPaymentLookupResponse(
                        "pay-key-refunded",
                        ready.getOrderId(),
                        "DONE",
                        "CARD",
                        totalAmountWithVat,
                        "KRW"
                ));
        int recoveredCount = paymentRecoveryService.reconcileStaleConfirmingPayments(java.time.Duration.ZERO, Integer.MAX_VALUE);

        Payment payment = paymentRepository.findById(ready.getId()).orElseThrow();
        ReservationGroup group = reservationGroupRepository.findById(fixture.reservationGroupId).orElseThrow();
        Reservation reservation = reservationRepository.findById(fixture.firstReservationId).orElseThrow();
        Seat seat = seatRepository.findById(fixture.seatId).orElseThrow();

        assertEquals(1, recoveredCount);
        assertEquals(PaymentStatus.APPROVED, payment.getStatus());
        assertEquals(ReservationGroupStatus.CONFIRMED, group.getStatus());
        assertEquals(ReservationStatus.CONFIRMED, reservation.getStatus());
        assertEquals(SeatStatus.BOOKED, seat.getStatus());
        verify(paymentGateway, never()).cancel(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("recoverConfirmingPayments: 좌석이 실제로 HELD 가 아니면(방어 분기) 환불하고, 환불이 타임아웃되면 CONFIRMING 을 유지해 다음 주기에 재시도한다")
    void recoverConfirmingPaymentDoneButRefundTimeoutKeepsConfirmingForRetry() {
        Fixture fixture = createPendingReservationFixture(false);
        Payment ready = paymentRepository.save(new Payment(
                reservationGroupRepository.findById(fixture.reservationGroupId).orElseThrow(),
                fixture.price,
                Instant.now(),
                "expired-confirming-refund-timeout-order-" + System.nanoTime()
        ));
        paymentIds.add(ready.getId());
        int totalAmountWithVat = amountWithVat(ready.getAmount());

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status -> {
            Payment payment = paymentRepository.findById(ready.getId()).orElseThrow();
            payment.confirming("pay-key-refund-timeout", java.time.Instant.now());
            ReflectionTestUtils.setField(payment, "confirmingAt", Instant.now().minus(Duration.ofMinutes(10)));
            // 정상 흐름에선 생기지 않는 드리프트: CONFIRMING 인데 좌석이 HELD 가 아니다.
            seatRepository.findById(fixture.seatId).orElseThrow().release();
        });

        TossPaymentLookupResponse lookupResponse = new TossPaymentLookupResponse(
                "pay-key-refund-timeout",
                ready.getOrderId(),
                "DONE",
                "CARD",
                totalAmountWithVat,
                "KRW"
        );
        when(paymentGateway.getPaymentByPaymentKey("pay-key-refund-timeout"))
                .thenReturn(lookupResponse, lookupResponse);
        when(paymentGateway.cancel("pay-key-refund-timeout", "SEAT_UNAVAILABLE", "KRW", "cancel:" + ready.getId()))
                .thenThrow(new PaymentGatewayException("timeout"))
                .thenReturn(new TossCancelResponse("pay-key-refund-timeout", "CANCELED", totalAmountWithVat, "KRW"));

        int firstRecoveredCount = paymentRecoveryService.reconcileStaleConfirmingPayments(java.time.Duration.ZERO, Integer.MAX_VALUE);

        Payment stillConfirming = paymentRepository.findById(ready.getId()).orElseThrow();
        ReservationGroup stillPendingGroup = reservationGroupRepository.findById(fixture.reservationGroupId).orElseThrow();
        Reservation stillPendingReservation = reservationRepository.findById(fixture.firstReservationId).orElseThrow();
        Seat stillHeldSeat = seatRepository.findById(fixture.seatId).orElseThrow();

        assertEquals(0, firstRecoveredCount);
        assertEquals(PaymentStatus.CONFIRMING, stillConfirming.getStatus());
        assertEquals(ReservationGroupStatus.PENDING, stillPendingGroup.getStatus());
        assertEquals(ReservationStatus.PENDING, stillPendingReservation.getStatus());
        assertEquals(SeatStatus.AVAILABLE, stillHeldSeat.getStatus());

        int secondRecoveredCount = paymentRecoveryService.reconcileStaleConfirmingPayments(java.time.Duration.ZERO, Integer.MAX_VALUE);

        Payment failed = paymentRepository.findById(ready.getId()).orElseThrow();
        ReservationGroup expiredGroup = reservationGroupRepository.findById(fixture.reservationGroupId).orElseThrow();
        Reservation expiredReservation = reservationRepository.findById(fixture.firstReservationId).orElseThrow();
        Seat releasedSeat = seatRepository.findById(fixture.seatId).orElseThrow();

        assertEquals(1, secondRecoveredCount);
        assertEquals(PaymentStatus.FAILED, failed.getStatus());
        assertEquals(ReservationGroupStatus.EXPIRED, expiredGroup.getStatus());
        assertEquals(ReservationStatus.EXPIRED, expiredReservation.getStatus());
        assertEquals(SeatStatus.AVAILABLE, releasedSeat.getStatus());
        verify(paymentGateway, times(2))
                .cancel("pay-key-refund-timeout", "SEAT_UNAVAILABLE", "KRW", "cancel:" + ready.getId());
    }

    @Test
    @DisplayName("recoverConfirmingPayments: 한 건이 예외로 실패해도 배치가 멈추지 않고 나머지를 계속 보정한다")
    void recoverConfirmingPaymentsIsolatesFailingItem() {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        // 독성 결제(A): 재조회가 항상 예외를 던져 보정에 실패한다 (예: 예상 못 한 NPE)
        Fixture fixtureA = createPendingReservationFixture(false);
        Payment poison = paymentRepository.save(new Payment(
                reservationGroupRepository.findById(fixtureA.reservationGroupId).orElseThrow(),
                fixtureA.price,
                Instant.now(),
                "poison-order-" + System.nanoTime()
        ));
        paymentIds.add(poison.getId());
        tx.executeWithoutResult(status -> {
            Payment payment = paymentRepository.findById(poison.getId()).orElseThrow();
            payment.confirming("pay-key-poison", java.time.Instant.now());
            ReflectionTestUtils.setField(payment, "confirmingAt", Instant.now().minus(Duration.ofMinutes(10)));
        });
        when(paymentGateway.getPaymentByPaymentKey("pay-key-poison"))
                .thenThrow(new RuntimeException("simulated NPE during reconcile"));

        // 정상 결제(B): DONE + 좌석 유효 → 정상적으로 보정되어야 한다
        Fixture fixtureB = createPendingReservationFixture(false);
        Payment healthy = paymentPreparationService.readyPayment(fixtureB.reservationGroupId, fixtureB.userId);
        paymentIds.add(healthy.getId());
        int totalAmountWithVat = amountWithVat(healthy.getAmount());
        tx.executeWithoutResult(status -> {
            Payment payment = paymentRepository.findById(healthy.getId()).orElseThrow();
            payment.confirming("pay-key-healthy", java.time.Instant.now());
            ReflectionTestUtils.setField(payment, "confirmingAt", Instant.now().minus(Duration.ofMinutes(10)));
        });
        when(paymentGateway.getPaymentByPaymentKey("pay-key-healthy"))
                .thenReturn(new TossPaymentLookupResponse(
                        "pay-key-healthy",
                        healthy.getOrderId(),
                        "DONE",
                        "CARD",
                        totalAmountWithVat,
                        "KRW"
                ));

        int recoveredCount = assertDoesNotThrow(() ->
                paymentRecoveryService.reconcileStaleConfirmingPayments(java.time.Duration.ZERO, Integer.MAX_VALUE));

        Payment poisonAfter = paymentRepository.findById(poison.getId()).orElseThrow();
        Payment healthyAfter = paymentRepository.findById(healthy.getId()).orElseThrow();

        assertEquals(1, recoveredCount);                                  // 정상 건만 복구
        assertEquals(PaymentStatus.CONFIRMING, poisonAfter.getStatus());  // 독성 건은 격리되어 그대로 남음
        assertEquals(PaymentStatus.APPROVED, healthyAfter.getStatus());   // 뒤 건이 막히지 않고 보정됨
    }

    @Test
    @DisplayName("#88 recoverConfirmingPayments: PG DONE이지만 금액이 불일치하면 자동 환불하지 않고 CONFIRM_REVIEW(PG_AMOUNT_MISMATCH)로 격리하고 좌석을 잡아 둔다")
    void recoverConfirmingPaymentDoneButAmountMismatchMovesToConfirmReview() {
        Fixture fixture = createPendingReservationFixture(false); // 유효한 예약, 좌석은 HELD
        Payment ready = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
        paymentIds.add(ready.getId());
        int totalAmountWithVat = amountWithVat(ready.getAmount());

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status -> {
            Payment payment = paymentRepository.findById(ready.getId()).orElseThrow();
            payment.confirming("pay-key-amount-mismatch", java.time.Instant.now());
            ReflectionTestUtils.setField(payment, "confirmingAt", Instant.now().minus(Duration.ofMinutes(10)));
        });

        when(paymentGateway.getPaymentByPaymentKey("pay-key-amount-mismatch"))
                .thenReturn(new TossPaymentLookupResponse(
                        "pay-key-amount-mismatch",
                        ready.getOrderId(),
                        "DONE",
                        "CARD",
                        totalAmountWithVat + 1, // 우리 기대 금액과 불일치
                        "KRW"
                ));
        int recoveredCount = paymentRecoveryService.reconcileStaleConfirmingPayments(java.time.Duration.ZERO, Integer.MAX_VALUE);

        Payment payment = paymentRepository.findById(ready.getId()).orElseThrow();
        ReservationGroup group = reservationGroupRepository.findById(fixture.reservationGroupId).orElseThrow();
        Reservation reservation = reservationRepository.findById(fixture.firstReservationId).orElseThrow();
        Seat seat = seatRepository.findById(fixture.seatId).orElseThrow();

        assertEquals(0, recoveredCount);
        assertEquals(PaymentStatus.CONFIRM_REVIEW, payment.getStatus());
        assertEquals(PaymentReviewReason.PG_AMOUNT_MISMATCH, payment.getReviewReason());
        assertEquals(ReservationGroupStatus.PENDING, group.getStatus());
        assertEquals(ReservationStatus.PENDING, reservation.getStatus());
        assertEquals(SeatStatus.HELD, seat.getStatus());
        verify(paymentGateway, never()).cancel(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("recoverConfirmingPayments: 저장된 결제키가 없는 기존 행의 PG 조회 orderId 불일치면 CONFIRM_REVIEW 로 격리하고 다음 주기에는 PG 를 다시 조회하지 않는다")
    void recoverConfirmingPaymentOrderIdMismatchMovesToConfirmReview() {
        Fixture fixture = createPendingReservationFixture(false);
        Payment ready = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
        paymentIds.add(ready.getId());
        int totalAmountWithVat = amountWithVat(ready.getAmount());

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status -> {
            Payment payment = paymentRepository.findById(ready.getId()).orElseThrow();
            payment.confirming("pay-key", java.time.Instant.now());
            // 저장된 결제키가 없는 기존 행(V14 전)만 orderId 로 조회하고 주문 불일치를 격리한다(#105).
            ReflectionTestUtils.setField(payment, "requestedPaymentKey", null);
            ReflectionTestUtils.setField(payment, "confirmingAt", Instant.now().minus(Duration.ofMinutes(10)));
        });

        when(paymentGateway.getPaymentByOrderId(ready.getOrderId()))
                .thenReturn(new TossPaymentLookupResponse(
                        "pay-key-order-mismatch",
                        "different-order-id", // 우리 orderId와 불일치 → 우리 결제건 여부 의심
                        "DONE",
                        "CARD",
                        totalAmountWithVat,
                        "KRW"
                ));

        int recoveredCount = paymentRecoveryService.reconcileStaleConfirmingPayments(java.time.Duration.ZERO, Integer.MAX_VALUE);

        Payment payment = paymentRepository.findById(ready.getId()).orElseThrow();
        Reservation reservation = reservationRepository.findById(fixture.firstReservationId).orElseThrow();
        Seat seat = seatRepository.findById(fixture.seatId).orElseThrow();

        assertEquals(0, recoveredCount);
        assertEquals(PaymentStatus.CONFIRM_REVIEW, payment.getStatus());
        assertEquals(PaymentReviewReason.ORDER_ID_MISMATCH, payment.getReviewReason());
        assertEquals(ReservationGroupStatus.PENDING,
                reservationGroupRepository.findById(fixture.reservationGroupId).orElseThrow().getStatus());
        assertEquals(ReservationStatus.PENDING, reservation.getStatus());
        assertEquals(SeatStatus.HELD, seat.getStatus());
        verify(paymentGateway, never()).cancel(anyString(), anyString(), anyString(), anyString());

        // 다음 주기: REVIEW 는 stale 후보가 아니므로 PG 를 다시 조회하지 않는다(무한 재조회 차단).
        assertFalse(paymentRecoveryService.findStaleConfirmingPaymentIds(Duration.ZERO, Integer.MAX_VALUE)
                .contains(ready.getId()));
        paymentRecoveryService.reconcileStaleConfirmingPayments(Duration.ZERO, Integer.MAX_VALUE);
        verify(paymentGateway, times(1)).getPaymentByOrderId(ready.getOrderId());
    }

    @Test
    @DisplayName("컨트롤러 confirm: 서비스 재조회까지 실패해 CONFIRMING으로 남아도 동기 재조회가 DONE이면 APPROVED를 반환한다")
    void confirmControllerReconcilesConfirmingToApproved() {
        Fixture fixture = createPendingReservationFixture(false);
        Payment ready = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
        paymentIds.add(ready.getId());
        int totalAmountWithVat = amountWithVat(ready.getAmount());

        when(paymentGateway.confirm(anyString(), anyString(), anyInt(), anyString()))
                .thenThrow(new PaymentGatewayException("timeout"));
        when(paymentGateway.getPaymentByPaymentKey("pay-key-ctrl-reconcile"))
                .thenThrow(new PaymentGatewayException("timeout")) // 서비스 1차 재조회도 실패 → CONFIRMING 잔존
                .thenReturn(new TossPaymentLookupResponse(
                        "pay-key-ctrl-reconcile",
                        ready.getOrderId(),
                        "DONE",
                        "CARD",
                        totalAmountWithVat,
                        "KRW"
                ));

        // 실제 HTTP 요청의 OSIV 세션을 흉내내기 위해 트랜잭션 경계 안에서 컨트롤러를 호출한다(응답의 lazy 연관 로딩).
        ConfirmPaymentResponse response = new TransactionTemplate(transactionManager).execute(status ->
                payMentController.confirmPayment(
                        new ConfirmPaymentRequest("pay-key-ctrl-reconcile", ready.getOrderId(), totalAmountWithVat), fixture.userId));

        Payment payment = paymentRepository.findById(ready.getId()).orElseThrow();
        Seat seat = seatRepository.findById(fixture.seatId).orElseThrow();

        assertEquals(PaymentStatus.APPROVED, response.paymentStatus());
        assertEquals(PaymentStatus.APPROVED, payment.getStatus());
        assertEquals(SeatStatus.BOOKED, seat.getStatus());
    }

    @Test
    @DisplayName("컨트롤러 confirm: PG가 끝까지 응답하지 않으면 500 대신 CONFIRMING 상태를 반환하고 스케줄러에 위임한다")
    void confirmControllerReturnsConfirmingWhenPgStillDown() {
        Fixture fixture = createPendingReservationFixture(false);
        Payment ready = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
        paymentIds.add(ready.getId());
        int totalAmountWithVat = amountWithVat(ready.getAmount());

        when(paymentGateway.confirm(anyString(), anyString(), anyInt(), anyString()))
                .thenThrow(new PaymentGatewayException("timeout"));
        when(paymentGateway.getPaymentByPaymentKey("pay-key-ctrl-down"))
                .thenThrow(new PaymentGatewayException("timeout")); // 서비스 1차 재조회와 컨트롤러 동기 재조회 모두 실패

        ConfirmPaymentResponse response = new TransactionTemplate(transactionManager).execute(status ->
                payMentController.confirmPayment(
                        new ConfirmPaymentRequest("pay-key-ctrl-down", ready.getOrderId(), totalAmountWithVat), fixture.userId));

        Payment payment = paymentRepository.findById(ready.getId()).orElseThrow();
        Seat seat = seatRepository.findById(fixture.seatId).orElseThrow();

        assertEquals(PaymentStatus.CONFIRMING, response.paymentStatus());
        assertEquals(PaymentStatus.CONFIRMING, payment.getStatus());
        assertEquals(SeatStatus.HELD, seat.getStatus());
    }

    @Test
    @DisplayName("컨트롤러 confirm: 만료 등 정상 비즈니스 거절(결제가 CONFIRMING이 아님)은 동기 재조회로 삼키지 않고 예외를 그대로 전파한다")
    void confirmControllerPropagatesBusinessRejection() {
        Fixture fixture = createPendingReservationFixture(true);
        Payment ready = paymentRepository.save(new Payment(
                reservationGroupRepository.findById(fixture.reservationGroupId).orElseThrow(),
                fixture.price,
                Instant.now(),
                "ctrl-expired-order-" + System.nanoTime()
        ));
        paymentIds.add(ready.getId());

        assertThrows(IllegalStateException.class, () -> payMentController.confirmPayment(
                new ConfirmPaymentRequest("pay-key-ctrl-expired", ready.getOrderId(), amountWithVat(fixture.price)), fixture.userId));

        Payment payment = paymentRepository.findById(ready.getId()).orElseThrow();
        assertEquals(PaymentStatus.READY, payment.getStatus());
        verifyNoInteractions(paymentGateway);
    }

    @Test
    @DisplayName("confirmPayment: 만료된 예약이면 예외가 발생하고 트랜잭션 롤백으로 READY/PENDING/HELD가 유지된다")
    void confirmPaymentExpiredReservation() {
        Fixture fixture = createPendingReservationFixture(true);

        Payment payment = paymentRepository.save(new Payment(
                reservationGroupRepository.findById(fixture.reservationGroupId).orElseThrow(),
                fixture.price,
                Instant.now(),
                "expired-order-" + System.nanoTime()
        ));
        paymentIds.add(payment.getId());

        assertThrows(IllegalStateException.class,
                () -> paymentConfirmService.confirm("pay-key-expired", payment.getOrderId(), amountWithVat(fixture.price)));

        Payment failed = paymentRepository.findById(payment.getId()).orElseThrow();
        Reservation expiredReservation = reservationRepository.findById(fixture.firstReservationId).orElseThrow();
        Seat releasedSeat = seatRepository.findById(fixture.seatId).orElseThrow();

        assertEquals(PaymentStatus.READY, failed.getStatus());
        assertEquals(ReservationStatus.PENDING, expiredReservation.getStatus());
        assertEquals(SeatStatus.HELD, releasedSeat.getStatus());
    }

    @Test
    @DisplayName("confirmPayment: 결제 금액이 다르면 예외가 발생하고 트랜잭션 롤백으로 READY 상태가 유지된다")
    void confirmPaymentAmountMismatch() {
        Fixture fixture = createPendingReservationFixture(false);
        Payment ready = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
        paymentIds.add(ready.getId());

        assertThrows(IllegalStateException.class,
                () -> paymentConfirmService.confirm("pay-key-mismatch", ready.getOrderId(), amountWithVat(ready.getAmount()) + 1));

        Payment failed = paymentRepository.findById(ready.getId()).orElseThrow();
        Reservation reservation = reservationRepository.findById(fixture.firstReservationId).orElseThrow();
        Seat seat = seatRepository.findById(fixture.seatId).orElseThrow();

        assertEquals(PaymentStatus.READY, failed.getStatus());
        assertEquals(ReservationStatus.PENDING, reservation.getStatus());
        assertEquals(SeatStatus.HELD, seat.getStatus());
    }

    @Test
    @DisplayName("confirmPayment: PG 승인 응답 금액이 다르면 예외가 발생하고 CONFIRMING/PENDING/HELD가 유지된다")
    void confirmPaymentRejectsPgAmountMismatch() {
        Fixture fixture = createPendingReservationFixture(false);
        Payment ready = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
        paymentIds.add(ready.getId());
        int totalAmountWithVat = amountWithVat(ready.getAmount());

        when(paymentGateway.confirm(anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(new TossConfirmResponse(
                        "pay-key-pg-amount-mismatch",
                        ready.getOrderId(),
                        "DONE",
                        "CARD",
                        totalAmountWithVat + 1,
                        "KRW"
                ));

        assertThrows(IllegalStateException.class,
                () -> paymentConfirmService.confirm("pay-key-pg-amount-mismatch", ready.getOrderId(), totalAmountWithVat));

        assertPaymentApprovalRejected(ready, fixture);
    }

    @Test
    @DisplayName("confirmPayment: PG 승인 응답 통화가 다르면 예외가 발생하고 CONFIRMING/PENDING/HELD가 유지된다")
    void confirmPaymentRejectsPgCurrencyMismatch() {
        Fixture fixture = createPendingReservationFixture(false);
        Payment ready = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
        paymentIds.add(ready.getId());
        int totalAmountWithVat = amountWithVat(ready.getAmount());

        when(paymentGateway.confirm(anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(new TossConfirmResponse(
                        "pay-key-pg-currency-mismatch",
                        ready.getOrderId(),
                        "DONE",
                        "CARD",
                        totalAmountWithVat,
                        "USD"
                ));

        assertThrows(IllegalStateException.class,
                () -> paymentConfirmService.confirm("pay-key-pg-currency-mismatch", ready.getOrderId(), totalAmountWithVat));

        assertPaymentApprovalRejected(ready, fixture);
    }

    @Test
    @DisplayName("confirmPayment: PG 승인 응답 결제키가 다르면 예외가 발생하고 CONFIRMING/PENDING/HELD가 유지된다")
    void confirmPaymentRejectsPgPaymentKeyMismatch() {
        Fixture fixture = createPendingReservationFixture(false);
        Payment ready = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
        paymentIds.add(ready.getId());
        int totalAmountWithVat = amountWithVat(ready.getAmount());

        when(paymentGateway.confirm(anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(new TossConfirmResponse(
                        "different-pay-key",
                        ready.getOrderId(),
                        "DONE",
                        "CARD",
                        totalAmountWithVat,
                        "KRW"
                ));

        assertThrows(IllegalStateException.class,
                () -> paymentConfirmService.confirm("pay-key-pg-key-mismatch", ready.getOrderId(), totalAmountWithVat));

        assertPaymentApprovalRejected(ready, fixture);
    }

    @Test
    @DisplayName("confirmPayment: PG 승인 응답 주문번호가 다르면 예외가 발생하고 CONFIRMING/PENDING/HELD가 유지된다")
    void confirmPaymentRejectsPgOrderIdMismatch() {
        Fixture fixture = createPendingReservationFixture(false);
        Payment ready = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
        paymentIds.add(ready.getId());
        int totalAmountWithVat = amountWithVat(ready.getAmount());

        when(paymentGateway.confirm(anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(new TossConfirmResponse(
                        "pay-key-pg-order-mismatch",
                        "different-order-id",
                        "DONE",
                        "CARD",
                        totalAmountWithVat,
                        "KRW"
                ));

        assertThrows(IllegalStateException.class,
                () -> paymentConfirmService.confirm("pay-key-pg-order-mismatch", ready.getOrderId(), totalAmountWithVat));

        assertPaymentApprovalRejected(ready, fixture);
    }

    @Test
    @DisplayName("confirmPayment: PG 승인 응답 상태가 DONE이 아니면 예외가 발생하고 CONFIRMING/PENDING/HELD가 유지된다")
    void confirmPaymentRejectsPgStatusMismatch() {
        Fixture fixture = createPendingReservationFixture(false);
        Payment ready = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
        paymentIds.add(ready.getId());
        int totalAmountWithVat = amountWithVat(ready.getAmount());

        when(paymentGateway.confirm(anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(new TossConfirmResponse(
                        "pay-key-pg-status-mismatch",
                        ready.getOrderId(),
                        "WAITING_FOR_DEPOSIT",
                        "CARD",
                        totalAmountWithVat,
                        "KRW"
                ));

        assertThrows(IllegalStateException.class,
                () -> paymentConfirmService.confirm("pay-key-pg-status-mismatch", ready.getOrderId(), totalAmountWithVat));

        assertPaymentApprovalRejected(ready, fixture);
    }

    @Test
    @DisplayName("confirmPayment: 존재하지 않는 orderId로 승인 요청하면 EntityNotFoundException이 발생한다")
    void confirmPaymentOrderIdNotFound() {
        assertThrows(EntityNotFoundException.class,
                () -> paymentConfirmService.confirm("pay-key", "not-exists-order", 1000));
    }

    @Test
    @DisplayName("cancelPayment: PG 응답 타임아웃이어도 조회 결과가 CANCELED면 실제 DB 상태를 취소로 확정한다")
    void cancelPaymentReconcileAfterTimeout() {
        Fixture fixture = createPendingReservationFixture(false);
        Payment ready = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
        paymentIds.add(ready.getId());
        int totalAmountWithVat = amountWithVat(ready.getAmount());

        when(paymentGateway.confirm(anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(new TossConfirmResponse(
                        "pay-key-cancel-ready",
                        ready.getOrderId(),
                        "DONE",
                        "CARD",
                        totalAmountWithVat,
                        "KRW"
                ));

        Payment approved = paymentConfirmService.confirm("pay-key-cancel-ready", ready.getOrderId(), totalAmountWithVat);

        when(paymentGateway.cancel("pay-key-cancel-ready", "사용자 요청", "KRW", "cancel:" + approved.getId()))
                .thenThrow(new PaymentGatewayException("timeout"));
        when(paymentGateway.getPaymentByPaymentKey("pay-key-cancel-ready"))
                .thenReturn(new TossPaymentLookupResponse(
                        "pay-key-cancel-ready",
                        approved.getOrderId(),
                        "CANCELED",
                        "CARD",
                        totalAmountWithVat,
                        "KRW"
                ));

        paymentService.cancelPayment(approved.getId(), "사용자 요청", fixture.userId);

        Payment canceled = paymentRepository.findById(approved.getId()).orElseThrow();
        Reservation reservation = reservationRepository.findById(fixture.firstReservationId).orElseThrow();
        Seat seat = seatRepository.findById(fixture.seatId).orElseThrow();

        assertEquals(PaymentStatus.CANCELED, canceled.getStatus());
        assertEquals(ReservationStatus.CANCELED, reservation.getStatus());
        assertEquals(SeatStatus.AVAILABLE, seat.getStatus());
    }

    @Test
    @DisplayName("cancelPayment: 동일 paymentId 취소 동시 요청은 같은 멱등키로 PG를 재호출해도 취소 상태로 수렴한다")
    void cancelPaymentDuplicateRequestConvergesWithSameIdempotencyKey() throws Exception {
        Fixture fixture = createPendingReservationFixture(false, 2);
        Payment ready = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
        paymentIds.add(ready.getId());
        int totalAmountWithVat = amountWithVat(ready.getAmount());

        when(paymentGateway.confirm(anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(new TossConfirmResponse(
                        "pay-key-duplicate-cancel",
                        ready.getOrderId(),
                        "DONE",
                        "CARD",
                        totalAmountWithVat,
                        "KRW"
                ));
        Payment approved = paymentConfirmService.confirm("pay-key-duplicate-cancel", ready.getOrderId(), totalAmountWithVat);

        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch cancelReachedPg = new CountDownLatch(2);
        CountDownLatch releasePg = new CountDownLatch(1);
        when(paymentGateway.cancel("pay-key-duplicate-cancel", "사용자 요청", "KRW", "cancel:" + approved.getId()))
                .thenAnswer(invocation -> {
                    cancelReachedPg.countDown();
                    if (!releasePg.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("PG 응답 대기 제어에 실패했습니다.");
                    }
                    return new TossCancelResponse(
                            "pay-key-duplicate-cancel",
                            "CANCELED",
                            totalAmountWithVat,
                            "KRW"
                    );
                });

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> first = executor.submit(() -> {
                startLatch.await();
                paymentService.cancelPayment(approved.getId(), "사용자 요청", fixture.userId);
                return null;
            });
            Future<?> second = executor.submit(() -> {
                startLatch.await();
                paymentService.cancelPayment(approved.getId(), "사용자 요청", fixture.userId);
                return null;
            });

            startLatch.countDown();
            assertTrue(cancelReachedPg.await(10, TimeUnit.SECONDS), "두 취소 요청이 PG 호출 지점까지 진입해야 합니다.");
            releasePg.countDown();

            assertNull(first.get(10, TimeUnit.SECONDS));
            assertNull(second.get(10, TimeUnit.SECONDS));
        } finally {
            startLatch.countDown();
            releasePg.countDown();
            executor.shutdownNow();
        }

        Payment payment = paymentRepository.findById(approved.getId()).orElseThrow();
        ReservationGroup group = reservationGroupRepository.findById(fixture.reservationGroupId).orElseThrow();
        List<Reservation> reservations = reservationRepository.findByReservationGroupIdWithSeat(fixture.reservationGroupId);
        List<Seat> seats = seatRepository.findAllById(fixture.seatIds);

        // 락을 PG 호출 밖으로 뺀 중간 상태 설계에서는 두 요청이 같은 멱등키로 PG 취소를 재호출할 수 있고
        // (Toss 가 멱등키로 dedupe), 두 번째 applyDecision 은 CANCELING 이 아니므로 멱등 no-op 으로 수렴한다.
        verify(paymentGateway, times(2))
                .cancel("pay-key-duplicate-cancel", "사용자 요청", "KRW", "cancel:" + approved.getId());
        assertEquals(PaymentStatus.CANCELED, payment.getStatus());
        assertEquals(ReservationGroupStatus.CANCELED, group.getStatus());
        assertTrue(reservations.stream().allMatch(reservation -> reservation.getStatus() == ReservationStatus.CANCELED));
        assertTrue(seats.stream().allMatch(seat -> seat.getStatus() == SeatStatus.AVAILABLE));
    }

    @Test
    @DisplayName("cancelPayment: 취소 중 같은 그룹 만료가 실행되어도 락 후 재확인으로 확정된 group을 건너뛰어 데드락 없이 빠진다")
    void cancelPaymentDoesNotDeadlockWithConcurrentExpiration() throws Exception {
        ApprovedPaymentFixture fixture = createApprovedPaymentFixture("pay-key-cancel-expire");
        int totalAmountWithVat = amountWithVat(fixture.fixture.price);
        CountDownLatch cancelReachedPg = new CountDownLatch(1);
        CountDownLatch releasePg = new CountDownLatch(1);

        when(paymentGateway.cancel("pay-key-cancel-expire", "사용자 요청", "KRW", "cancel:" + fixture.paymentId))
                .thenAnswer(invocation -> {
                    cancelReachedPg.countDown();
                    if (!releasePg.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("PG 응답 대기 제어에 실패했습니다.");
                    }
                    return new TossCancelResponse(
                            "pay-key-cancel-expire",
                            "CANCELED",
                            totalAmountWithVat,
                            "KRW"
                    );
                });

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> cancelFuture = executor.submit(() -> {
                paymentService.cancelPayment(fixture.paymentId, "사용자 요청", fixture.fixture.userId);
                return null;
            });
            assertTrue(cancelReachedPg.await(10, TimeUnit.SECONDS), "취소 요청이 PG 호출 지점까지 진입해야 합니다.");

            Future<Integer> expirationFuture = executor.submit(
                    () -> expirationTransactionService.expireGroup(fixture.fixture.reservationGroupId, "SCHEDULER")
            );

            assertEquals(0, expirationFuture.get(10, TimeUnit.SECONDS));
            releasePg.countDown();
            assertNull(cancelFuture.get(10, TimeUnit.SECONDS));
        } finally {
            releasePg.countDown();
            executor.shutdownNow();
        }

        Payment payment = paymentRepository.findById(fixture.paymentId).orElseThrow();
        ReservationGroup group = reservationGroupRepository.findById(fixture.fixture.reservationGroupId).orElseThrow();
        List<Reservation> reservations = reservationRepository.findByReservationGroupIdWithSeat(fixture.fixture.reservationGroupId);
        List<Seat> seats = seatRepository.findAllById(fixture.fixture.seatIds);

        assertEquals(PaymentStatus.CANCELED, payment.getStatus());
        assertEquals(ReservationGroupStatus.CANCELED, group.getStatus());
        assertTrue(reservations.stream().allMatch(reservation -> reservation.getStatus() == ReservationStatus.CANCELED));
        assertTrue(seats.stream().allMatch(seat -> seat.getStatus() == SeatStatus.AVAILABLE));
    }

    @Test
    @DisplayName("cancelPayment: READY 결제는 취소할 수 없고 PG를 호출하지 않는다")
    void cancelPaymentRejectsReadyPayment() {
        Fixture fixture = createPendingReservationFixture(false);
        Payment ready = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
        paymentIds.add(ready.getId());

        assertThrows(IllegalStateException.class,
                () -> paymentService.cancelPayment(ready.getId(), "사용자 요청", fixture.userId));

        assertEquals(PaymentStatus.READY, paymentRepository.findById(ready.getId()).orElseThrow().getStatus());
        verifyNoInteractions(paymentGateway);
    }

    @Test
    @DisplayName("cancelPayment: paymentKey가 없는 APPROVED 결제는 취소할 수 없고 PG를 호출하지 않는다")
    void cancelPaymentRejectsApprovedPaymentWithoutPaymentKey() {
        Fixture fixture = createPendingReservationFixture(false);
        Payment approvedWithoutPaymentKey = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
        paymentIds.add(approvedWithoutPaymentKey.getId());
        ReflectionTestUtils.setField(approvedWithoutPaymentKey, "status", PaymentStatus.APPROVED);
        paymentRepository.save(approvedWithoutPaymentKey);

        assertThrows(IllegalStateException.class,
                () -> paymentService.cancelPayment(approvedWithoutPaymentKey.getId(), "사용자 요청", fixture.userId));

        assertEquals(PaymentStatus.APPROVED,
                paymentRepository.findById(approvedWithoutPaymentKey.getId()).orElseThrow().getStatus());
        verifyNoInteractions(paymentGateway);
    }

    @Test
    @DisplayName("cancelPayment: PG 취소 응답 결제키가 다르면 CANCEL_REVIEW(PG_RESPONSE_MISMATCH)로 격리하고 BOOKED 를 유지한다")
    void cancelPaymentPgPaymentKeyMismatchMovesToCancelReview() {
        ApprovedPaymentFixture fixture = createApprovedPaymentFixture("pay-key-cancel-key-mismatch");

        when(paymentGateway.cancel("pay-key-cancel-key-mismatch", "사용자 요청", "KRW", "cancel:" + fixture.paymentId))
                .thenReturn(new TossCancelResponse("different-pay-key", "CANCELED", 110000, "KRW"));

        PaymentStatus result = paymentService.cancelPayment(fixture.paymentId, "사용자 요청", fixture.fixture.userId);

        assertEquals(PaymentStatus.CANCEL_REVIEW, result);
        assertPaymentHeldCancelReview(fixture, PaymentReviewReason.PG_RESPONSE_MISMATCH);
    }

    @Test
    @DisplayName("cancelPayment: PG 취소 응답 통화가 다르면 CANCEL_REVIEW(PG_RESPONSE_MISMATCH)로 격리한다")
    void cancelPaymentPgCurrencyMismatchMovesToCancelReview() {
        ApprovedPaymentFixture fixture = createApprovedPaymentFixture("pay-key-cancel-currency-mismatch");

        when(paymentGateway.cancel("pay-key-cancel-currency-mismatch", "사용자 요청", "KRW", "cancel:" + fixture.paymentId))
                .thenReturn(new TossCancelResponse("pay-key-cancel-currency-mismatch", "CANCELED", 110000, "USD"));

        PaymentStatus result = paymentService.cancelPayment(fixture.paymentId, "사용자 요청", fixture.fixture.userId);

        assertEquals(PaymentStatus.CANCEL_REVIEW, result);
        assertPaymentHeldCancelReview(fixture, PaymentReviewReason.PG_RESPONSE_MISMATCH);
    }

    @Test
    @DisplayName("cancelPayment: PG 부분 취소 잔액이 남으면 CANCEL_REVIEW(REFUND_NOT_CONFIRMED) / CONFIRMED / BOOKED")
    void cancelPaymentPartialCanceledMovesToCancelReview() {
        ApprovedPaymentFixture fixture = createApprovedPaymentFixture("pay-key-partial-cancel");

        when(paymentGateway.cancel("pay-key-partial-cancel", "사용자 요청", "KRW", "cancel:" + fixture.paymentId))
                .thenReturn(new TossCancelResponse(
                        "pay-key-partial-cancel",
                        "PARTIAL_CANCELED",
                        110000,
                        55000,
                        "KRW"
                ));

        PaymentStatus result = paymentService.cancelPayment(fixture.paymentId, "사용자 요청", fixture.fixture.userId);

        assertEquals(PaymentStatus.CANCEL_REVIEW, result);
        assertPaymentHeldCancelReview(fixture, PaymentReviewReason.REFUND_NOT_CONFIRMED);
    }

    @Test
    @DisplayName("cancelPayment: PG 가 아직 승인(DONE) 상태면(CANCEL_AGAIN) 예외 없이 CANCELING durable 로 남는다")
    void cancelPaymentPgStillDoneHoldsCanceling() {
        ApprovedPaymentFixture fixture = createApprovedPaymentFixture("pay-key-cancel-status-mismatch");

        when(paymentGateway.cancel("pay-key-cancel-status-mismatch", "사용자 요청", "KRW", "cancel:" + fixture.paymentId))
                .thenReturn(new TossCancelResponse("pay-key-cancel-status-mismatch", "DONE", 110000, "KRW"));

        PaymentStatus result = paymentService.cancelPayment(fixture.paymentId, "사용자 요청", fixture.fixture.userId);

        // 미확정(KEEP_CANCELING)을 "취소 완료"로 응답하지 않는다.
        assertEquals(PaymentStatus.CANCELING, result);
        assertPaymentHeldCanceling(fixture);
    }

    // HOLD_MANUAL 로 CANCEL_REVIEW 에 격리된 경우: 결제만 REVIEW 로 바뀌고 예매/좌석은 확정 상태를 유지한다.
    private void assertPaymentHeldCancelReview(ApprovedPaymentFixture fixture, PaymentReviewReason reason) {
        Payment payment = paymentRepository.findById(fixture.paymentId).orElseThrow();
        Reservation reservation = reservationRepository.findById(fixture.fixture.firstReservationId).orElseThrow();
        Seat seat = seatRepository.findById(fixture.fixture.seatId).orElseThrow();

        assertEquals(PaymentStatus.CANCEL_REVIEW, payment.getStatus());
        assertEquals(reason, payment.getReviewReason());
        assertEquals(ReservationGroupStatus.CONFIRMED,
                reservationGroupRepository.findById(fixture.fixture.reservationGroupId).orElseThrow().getStatus());
        assertEquals(ReservationStatus.CONFIRMED, reservation.getStatus());
        assertEquals(SeatStatus.BOOKED, seat.getStatus());
    }

    @Test
    @DisplayName("cancelPayment: 소유자가 아니면 예외가 발생하고 PG를 호출하지 않으며 APPROVED가 유지된다")
    void cancelPaymentRejectsNonOwner() {
        ApprovedPaymentFixture fixture = createApprovedPaymentFixture("pay-key-cancel-non-owner");

        assertThrows(ForbiddenAccessException.class,
                () -> paymentService.cancelPayment(fixture.paymentId, "사용자 요청", fixture.fixture.userId + 999));

        assertPaymentCancellationRejected(fixture);
        verify(paymentGateway, never()).cancel(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("cancelPayment: PG 취소·조회가 모두 timeout 이면 예외 없이 CANCELING durable 로 남는다(Phase 3 스케줄러가 수렴)")
    void cancelPaymentTimeoutLeavesCancelingDurable() {
        ApprovedPaymentFixture fixture = createApprovedPaymentFixture("pay-key-cancel-timeout");

        when(paymentGateway.cancel("pay-key-cancel-timeout", "사용자 요청", "KRW", "cancel:" + fixture.paymentId))
                .thenThrow(new PaymentGatewayException("timeout"));
        when(paymentGateway.getPaymentByPaymentKey("pay-key-cancel-timeout"))
                .thenThrow(new PaymentGatewayException("timeout"));

        PaymentStatus result = paymentService.cancelPayment(fixture.paymentId, "사용자 요청", fixture.fixture.userId);

        // 결과를 모르는 CANCEL_UNRESOLVED 도 CANCELING 으로 응답한다.
        assertEquals(PaymentStatus.CANCELING, result);
        assertPaymentHeldCanceling(fixture);
    }

    @Test
    @DisplayName("만료: CANCELING(group CONFIRMED) 결제는 락 후 재확인으로 건너뛰어 건드리지 않는다")
    void expirationDoesNotTouchCancelingPayment() {
        ApprovedPaymentFixture fixture = createApprovedPaymentFixture("pay-key-cancel-expire-skip");

        when(paymentGateway.cancel("pay-key-cancel-expire-skip", "사용자 요청", "KRW", "cancel:" + fixture.paymentId))
                .thenThrow(new PaymentGatewayException("timeout"));
        when(paymentGateway.getPaymentByPaymentKey("pay-key-cancel-expire-skip"))
                .thenThrow(new PaymentGatewayException("timeout"));

        // CANCELING durable 로 만든다(group 은 CONFIRMED 유지).
        paymentService.cancelPayment(fixture.paymentId, "사용자 요청", fixture.fixture.userId);
        assertEquals(PaymentStatus.CANCELING, paymentRepository.findById(fixture.paymentId).orElseThrow().getStatus());

        int expiredCount = expirationTransactionService.expireGroup(fixture.fixture.reservationGroupId, "SCHEDULER");

        assertEquals(0, expiredCount);
        assertPaymentHeldCanceling(fixture);
    }

    @Test
    @DisplayName("recoverCanceling 자가치유: cancel timeout 으로 CANCELING durable 잔존 → 보정 조회 CANCELED 면 CANCELED 로 수렴한다")
    void recoverCancelingSelfHealsToCanceled() {
        ApprovedPaymentFixture fixture = createApprovedPaymentFixture("pay-key-recover-canceled");

        // 동기 취소: PG 취소 timeout + 1차 조회도 timeout → CANCELING durable 로 남긴다.
        when(paymentGateway.cancel("pay-key-recover-canceled", "사용자 요청", "KRW", "cancel:" + fixture.paymentId))
                .thenThrow(new PaymentGatewayException("timeout"));
        when(paymentGateway.getPaymentByPaymentKey("pay-key-recover-canceled"))
                .thenThrow(new PaymentGatewayException("timeout"))
                .thenReturn(new TossPaymentLookupResponse(
                        "pay-key-recover-canceled", "order-recover", "CANCELED", "CARD", 110000, "KRW"));

        paymentService.cancelPayment(fixture.paymentId, "사용자 요청", fixture.fixture.userId);
        assertEquals(PaymentStatus.CANCELING, paymentRepository.findById(fixture.paymentId).orElseThrow().getStatus());

        backdateCancelingAt(fixture.paymentId);

        int recovered = paymentRecoveryService.reconcileStaleCancelingPayments(Duration.ZERO, Integer.MAX_VALUE);

        Payment payment = paymentRepository.findById(fixture.paymentId).orElseThrow();
        ReservationGroup group = reservationGroupRepository.findById(fixture.fixture.reservationGroupId).orElseThrow();
        Reservation reservation = reservationRepository.findById(fixture.fixture.firstReservationId).orElseThrow();
        Seat seat = seatRepository.findById(fixture.fixture.seatId).orElseThrow();
        List<PaymentOutboxEvent> outboxEvents =
                paymentOutboxEventRepository.findAllByPaymentIdOrderByIdAsc(fixture.paymentId);

        assertEquals(1, recovered);
        assertEquals(PaymentStatus.CANCELED, payment.getStatus());
        assertEquals(ReservationGroupStatus.CANCELED, group.getStatus());
        assertEquals(ReservationStatus.CANCELED, reservation.getStatus());
        assertEquals(SeatStatus.AVAILABLE, seat.getStatus());
        assertEquals("PaymentCanceled", outboxEvents.get(1).getEventType());
        assertEquals("RECOVERY", outboxEvents.get(1).getPayload().path("source").asText());
        // 보정은 재취소 없이 조회만으로 확정한다(이미 CANCELED).
        verify(paymentGateway, never())
                .cancel("pay-key-recover-canceled", "CANCEL_RECOVERY", "KRW", "cancel:" + fixture.paymentId);
    }

    @Test
    @DisplayName("recoverCanceling 자가치유: stuck CANCELING + PG 가 아직 DONE → 같은 멱등키로 재취소해 CANCELED 로 수렴한다")
    void recoverCancelingReCancelsWhenPgStillDone() {
        ApprovedPaymentFixture fixture = createApprovedPaymentFixture("pay-key-recover-recancel");

        // 동기 취소: PG 취소 timeout + 1차 조회도 timeout → CANCELING durable. 이후 조회는 아직 DONE(취소가 안 먹은 상태).
        when(paymentGateway.cancel("pay-key-recover-recancel", "사용자 요청", "KRW", "cancel:" + fixture.paymentId))
                .thenThrow(new PaymentGatewayException("timeout"));
        when(paymentGateway.getPaymentByPaymentKey("pay-key-recover-recancel"))
                .thenThrow(new PaymentGatewayException("timeout"))
                .thenReturn(new TossPaymentLookupResponse(
                        "pay-key-recover-recancel", "order-recover", "DONE", "CARD", 110000, "KRW"));

        paymentService.cancelPayment(fixture.paymentId, "사용자 요청", fixture.fixture.userId);
        assertEquals(PaymentStatus.CANCELING, paymentRepository.findById(fixture.paymentId).orElseThrow().getStatus());

        backdateCancelingAt(fixture.paymentId);

        // 보정 재취소: 같은 멱등키(cancel:{id}) + 보정 사유(CANCEL_RECOVERY) → CANCELED 응답 → FINALIZE.
        when(paymentGateway.cancel("pay-key-recover-recancel", "CANCEL_RECOVERY", "KRW", "cancel:" + fixture.paymentId))
                .thenReturn(new TossCancelResponse("pay-key-recover-recancel", "CANCELED", 110000, "KRW"));

        int recovered = paymentRecoveryService.reconcileStaleCancelingPayments(Duration.ZERO, Integer.MAX_VALUE);

        Payment payment = paymentRepository.findById(fixture.paymentId).orElseThrow();
        ReservationGroup group = reservationGroupRepository.findById(fixture.fixture.reservationGroupId).orElseThrow();
        Reservation reservation = reservationRepository.findById(fixture.fixture.firstReservationId).orElseThrow();
        Seat seat = seatRepository.findById(fixture.fixture.seatId).orElseThrow();

        assertEquals(1, recovered);
        assertEquals(PaymentStatus.CANCELED, payment.getStatus());
        assertEquals(ReservationGroupStatus.CANCELED, group.getStatus());
        assertEquals(ReservationStatus.CANCELED, reservation.getStatus());
        assertEquals(SeatStatus.AVAILABLE, seat.getStatus());
        verify(paymentGateway)
                .cancel("pay-key-recover-recancel", "CANCEL_RECOVERY", "KRW", "cancel:" + fixture.paymentId);
    }

    @Test
    @DisplayName("recoverCanceling: 보정 조회가 판단 불가(결제키 불일치)면 CANCEL_REVIEW 로 격리하고 다음 주기에 PG 를 다시 조회하지 않는다")
    void recoverCancelingHoldManualMovesToCancelReview() {
        ApprovedPaymentFixture fixture = createApprovedPaymentFixture("pay-key-recover-review");

        when(paymentGateway.cancel("pay-key-recover-review", "사용자 요청", "KRW", "cancel:" + fixture.paymentId))
                .thenThrow(new PaymentGatewayException("timeout"));
        when(paymentGateway.getPaymentByPaymentKey("pay-key-recover-review"))
                .thenThrow(new PaymentGatewayException("timeout"))
                .thenReturn(new TossPaymentLookupResponse(
                        "other-pay-key", "order-recover-review", "DONE", "CARD", 110000, "KRW"));

        paymentService.cancelPayment(fixture.paymentId, "사용자 요청", fixture.fixture.userId);
        assertEquals(PaymentStatus.CANCELING, paymentRepository.findById(fixture.paymentId).orElseThrow().getStatus());
        backdateCancelingAt(fixture.paymentId);

        int recovered = paymentRecoveryService.reconcileStaleCancelingPayments(Duration.ZERO, Integer.MAX_VALUE);

        assertEquals(0, recovered);
        assertPaymentHeldCancelReview(fixture, PaymentReviewReason.PG_RESPONSE_MISMATCH);
        assertFalse(paymentRecoveryService.findStaleCancelingPaymentIds(Duration.ZERO, Integer.MAX_VALUE)
                .contains(fixture.paymentId));
        paymentRecoveryService.reconcileStaleCancelingPayments(Duration.ZERO, Integer.MAX_VALUE);
        // 동기 폴백 1회 + 보정 1회. 격리 후에는 재조회가 없다.
        verify(paymentGateway, times(2)).getPaymentByPaymentKey("pay-key-recover-review");
        verify(paymentGateway, never())
                .cancel("pay-key-recover-review", "CANCEL_RECOVERY", "KRW", "cancel:" + fixture.paymentId);
        assertEquals(0, expirationTransactionService.expireGroup(fixture.fixture.reservationGroupId, "SCHEDULER"));
    }

    private void backdateCancelingAt(Long paymentId) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status -> {
            Payment payment = paymentRepository.findById(paymentId).orElseThrow();
            ReflectionTestUtils.setField(payment, "cancelingAt", Instant.now().minus(Duration.ofMinutes(10)));
        });
    }

    private Fixture createPendingReservationFixture(boolean expiredReservation) {
        return createPendingReservationFixture(expiredReservation, 1);
    }

    @Test
    @DisplayName("group 결제 승인/취소 시 묶음 안의 모든 예약과 좌석 상태가 함께 전이된다")
    void confirmAndCancelPaymentForReservationGroup() {
        Fixture fixture = createPendingReservationFixture(false, 2);
        Payment ready = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
        paymentIds.add(ready.getId());
        int totalAmountWithVat = amountWithVat(ready.getAmount());

        when(paymentGateway.confirm(anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(new TossConfirmResponse(
                        "pay-key-group",
                        ready.getOrderId(),
                        "DONE",
                        "CARD",
                        totalAmountWithVat,
                        "KRW"
                ));

        Payment approved = paymentConfirmService.confirm("pay-key-group", ready.getOrderId(), totalAmountWithVat);

        List<PaymentOutboxEvent> approvedEvents =
                paymentOutboxEventRepository.findAllByPaymentIdOrderByIdAsc(approved.getId());

        List<Reservation> confirmedReservations = reservationRepository.findByReservationGroupIdWithSeat(fixture.reservationGroupId);
        List<Seat> bookedSeats = seatRepository.findAllById(fixture.seatIds);

        assertEquals(PaymentStatus.APPROVED, approved.getStatus());
        assertEquals(1, approvedEvents.size());
        assertEquals("PaymentApproved", approvedEvents.getFirst().getEventType());
        assertFalse(approvedEvents.getFirst().getPayload().has("paymentKey"));
        assertEquals(fixture.price, approved.getAmount());
        assertEquals(2, confirmedReservations.size());
        assertTrue(confirmedReservations.stream().allMatch(reservation -> reservation.getStatus() == ReservationStatus.CONFIRMED));
        assertTrue(bookedSeats.stream().allMatch(seat -> seat.getStatus() == SeatStatus.BOOKED));

        when(paymentGateway.cancel("pay-key-group", "사용자 요청", "KRW", "cancel:" + approved.getId()))
                .thenReturn(new com.jipi.ticket_ledger.payment.infrastructure.TossCancelResponse(
                        "pay-key-group",
                        "CANCELED",
                        totalAmountWithVat,
                        "KRW"
                ));

        paymentService.cancelPayment(approved.getId(), "사용자 요청", fixture.userId);

        List<PaymentOutboxEvent> paymentEvents =
                paymentOutboxEventRepository.findAllByPaymentIdOrderByIdAsc(approved.getId());

        Payment canceled = paymentRepository.findById(approved.getId()).orElseThrow();
        List<Reservation> canceledReservations = reservationRepository.findByReservationGroupIdWithSeat(fixture.reservationGroupId);
        List<Seat> releasedSeats = seatRepository.findAllById(fixture.seatIds);

        assertEquals(PaymentStatus.CANCELED, canceled.getStatus());
        assertEquals(2, paymentEvents.size());
        assertEquals("PaymentCanceled", paymentEvents.get(1).getEventType());
        assertTrue(canceledReservations.stream().allMatch(reservation -> reservation.getStatus() == ReservationStatus.CANCELED));
        assertTrue(releasedSeats.stream().allMatch(seat -> seat.getStatus() == SeatStatus.AVAILABLE));
    }

    private Fixture createPendingReservationFixture(boolean expiredReservation, int seatCount) {
        LocalDateTime now = LocalDateTime.now();
        Instant occurredAt = Instant.now();
        String runId = String.valueOf(System.nanoTime());

        User user = userRepository.save(new User(
                "payment-test-" + runId + "@test.com",
                "password",
                "결제테스터",
                now
        ));
        userIds.add(user.getId());

        Event event = eventRepository.save(new Event(
                "결제 테스트 공연-" + runId,
                "PaymentService 통합 테스트",
                "테스트홀",
                now,
                now
        ));
        eventIds.add(event.getId());

        Schedule schedule = scheduleRepository.save(new Schedule(
                event,
                now.plusDays(1),
                now.plusDays(1).plusHours(2),
                now
        ));
        scheduleIds.add(schedule.getId());

        Instant expiresAt = expiredReservation ? occurredAt.minusSeconds(60) : occurredAt.plusSeconds(300);
        // 만료 그룹은 보류 시간(300초)이 지난 그룹으로 만든다(V9 expires_at > created_at).
        Instant createdAt = expiredReservation ? expiresAt.minusSeconds(300) : occurredAt;
        ReservationGroup reservationGroup = reservationGroupRepository.save(new ReservationGroup(user, createdAt, expiresAt));
        reservationGroupIds.add(reservationGroup.getId());

        java.util.List<Long> fixturesavedReservationIds = new java.util.ArrayList<>();
        java.util.List<Long> fixtureSeatIds = new java.util.ArrayList<>();
        int totalPrice = 0;
        Long firstReservationId = null;
        Long firstSeatId = null;

        for (int i = 1; i <= seatCount; i++) {
            Seat seat = seatRepository.save(new Seat(
                    schedule,
                    "A-" + i + "-" + runId,
                    "VIP",
                    100000,
                    now
            ));
            seat.hold();
            seat = seatRepository.save(seat);
            seatIds.add(seat.getId());
            fixtureSeatIds.add(seat.getId());

            Reservation reservation = reservationRepository.save(new Reservation(seat, reservationGroup, occurredAt));
            savedReservationIds.add(reservation.getId());
            fixturesavedReservationIds.add(reservation.getId());
            totalPrice += seat.getPrice();
            if (firstReservationId == null) {
                firstReservationId = reservation.getId();
                firstSeatId = seat.getId();
            }
        }

        return new Fixture(reservationGroup.getId(), schedule.getId(), firstReservationId, firstSeatId, totalPrice, fixturesavedReservationIds, fixtureSeatIds, user.getId());
    }

    private int amountWithVat(int amount) {
        return PaymentAmount.fromSeatTotalAmount(amount).totalAmount();
    }

    private ApprovedPaymentFixture createApprovedPaymentFixture(String paymentKey) {
        Fixture fixture = createPendingReservationFixture(false);
        Payment ready = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
        paymentIds.add(ready.getId());
        int totalAmountWithVat = amountWithVat(ready.getAmount());

        when(paymentGateway.confirm(anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(new TossConfirmResponse(
                        paymentKey,
                        ready.getOrderId(),
                        "DONE",
                        "CARD",
                        totalAmountWithVat,
                        "KRW"
                ));
        paymentConfirmService.confirm(paymentKey, ready.getOrderId(), totalAmountWithVat);
        return new ApprovedPaymentFixture(ready.getId(), fixture);
    }

    private void assertPaymentApprovalRejected(Payment ready, Fixture fixture) {
        Payment payment = paymentRepository.findById(ready.getId()).orElseThrow();
        Reservation reservation = reservationRepository.findById(fixture.firstReservationId).orElseThrow();
        Seat seat = seatRepository.findById(fixture.seatId).orElseThrow();

        assertEquals(PaymentStatus.CONFIRMING, payment.getStatus());
        assertEquals(ReservationStatus.PENDING, reservation.getStatus());
        assertEquals(SeatStatus.HELD, seat.getStatus());
    }

    private void assertPaymentCancellationRejected(ApprovedPaymentFixture fixture) {
        Payment payment = paymentRepository.findById(fixture.paymentId).orElseThrow();
        Reservation reservation = reservationRepository.findById(fixture.fixture.firstReservationId).orElseThrow();
        Seat seat = seatRepository.findById(fixture.fixture.seatId).orElseThrow();

        assertEquals(PaymentStatus.APPROVED, payment.getStatus());
        assertEquals(ReservationStatus.CONFIRMED, reservation.getStatus());
        assertEquals(SeatStatus.BOOKED, seat.getStatus());
    }

    // 마킹(APPROVED->CANCELING) 이후 PG 취소가 확정되지 않은 경우: CANCELING durable 로 남고
    // 예매/좌석은 아직 확정 상태를 유지한다(APPROVED 복귀 없음, Phase 3 스케줄러가 이후 수렴).
    private void assertPaymentHeldCanceling(ApprovedPaymentFixture fixture) {
        Payment payment = paymentRepository.findById(fixture.paymentId).orElseThrow();
        Reservation reservation = reservationRepository.findById(fixture.fixture.firstReservationId).orElseThrow();
        Seat seat = seatRepository.findById(fixture.fixture.seatId).orElseThrow();

        assertEquals(PaymentStatus.CANCELING, payment.getStatus());
        assertEquals(ReservationGroupStatus.CONFIRMED,
                reservationGroupRepository.findById(fixture.fixture.reservationGroupId).orElseThrow().getStatus());
        assertEquals(ReservationStatus.CONFIRMED, reservation.getStatus());
        assertEquals(SeatStatus.BOOKED, seat.getStatus());
    }

    private record ApprovedPaymentFixture(Long paymentId, Fixture fixture) {
    }

    private record Fixture(
            Long reservationGroupId,
            Long scheduleId,
            Long firstReservationId,
            Long seatId,
            Integer price,
            List<Long> savedReservationIds,
            List<Long> seatIds,
            Long userId
    ) {
    }

    @Test
    @DisplayName("#105 confirm: 존재하지 않는 paymentKey 면 DB 에서 FAILED·EXPIRED·AVAILABLE 로 끝나고 payment_key 는 비어 있다")
    void confirmWithUnknownPaymentKeyReleasesSeat() {
        Fixture fixture = createPendingReservationFixture(false);
        Payment ready = paymentPreparationService.readyPayment(fixture.reservationGroupId, fixture.userId);
        paymentIds.add(ready.getId());
        when(paymentGateway.confirm(anyString(), anyString(), anyInt(), anyString()))
                .thenThrow(new PaymentGatewayPaymentNotFoundException("confirm not found", null));
        when(paymentGateway.getPaymentByPaymentKey("pay-key-fake"))
                .thenThrow(new PaymentGatewayPaymentNotFoundException("lookup not found", null));

        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                payMentController.confirmPayment(new ConfirmPaymentRequest(
                        "pay-key-fake", ready.getOrderId(), amountWithVat(fixture.price)), fixture.userId));

        Payment payment = paymentRepository.findById(ready.getId()).orElseThrow();
        assertEquals(PaymentStatus.FAILED, payment.getStatus());
        assertEquals("pay-key-fake", payment.getRequestedPaymentKey());
        assertNull(payment.getPaymentKey());
        assertEquals(ReservationGroupStatus.EXPIRED,
                reservationGroupRepository.findById(fixture.reservationGroupId).orElseThrow().getStatus());
        assertEquals(SeatStatus.AVAILABLE, seatRepository.findById(fixture.seatId).orElseThrow().getStatus());
    }

    @Test
    @DisplayName("#105 다른 사람이 내 paymentKey 를 먼저 적어 두어도(CONFIRMING) 내 정상 승인은 유니크 위반 없이 확정된다")
    void unverifiedKeyDoesNotBlockRealOwnersApproval() {
        Fixture attacker = createPendingReservationFixture(false);
        Payment attackerPayment = paymentPreparationService.readyPayment(attacker.reservationGroupId, attacker.userId);
        paymentIds.add(attackerPayment.getId());
        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                paymentRepository.findById(attackerPayment.getId()).orElseThrow()
                        .confirming("pay-key-owner", Instant.now()));

        ApprovedPaymentFixture owner = createApprovedPaymentFixture("pay-key-owner");

        Payment approved = paymentRepository.findById(owner.paymentId).orElseThrow();
        assertEquals(PaymentStatus.APPROVED, approved.getStatus());
        assertEquals("pay-key-owner", approved.getPaymentKey());
    }

    @Test
    @DisplayName("#107 cancelPayment: 공연 시작 5분 안쪽이면 409 로 거절하고 PG 호출 없이 APPROVED/CONFIRMED/BOOKED 를 유지한다")
    void cancelPaymentRejectedAfterRefundDeadline() {
        ApprovedPaymentFixture fixture = createApprovedPaymentFixture("pay-key-refund-deadline");
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> ReflectionTestUtils.setField(
                scheduleRepository.findById(fixture.fixture.scheduleId).orElseThrow(), "startAt",
                LocalDateTime.now(java.time.ZoneId.of("Asia/Seoul")).plusMinutes(4)));

        IllegalStateException rejected = assertThrows(IllegalStateException.class,
                () -> paymentService.cancelPayment(fixture.paymentId, "사용자 요청", fixture.fixture.userId));

        assertEquals("공연 시작 5분 전부터는 환불할 수 없습니다.", rejected.getMessage());
        assertPaymentCancellationRejected(fixture);
        verify(paymentGateway, never()).cancel(anyString(), anyString(), anyString(), anyString());
    }
}
