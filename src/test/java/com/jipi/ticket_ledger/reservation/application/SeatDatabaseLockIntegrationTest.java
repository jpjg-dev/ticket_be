package com.jipi.ticket_ledger.reservation.application;

import com.jipi.ticket_ledger.event.domain.Event;
import com.jipi.ticket_ledger.event.domain.EventRepository;
import com.jipi.ticket_ledger.event.domain.Schedule;
import com.jipi.ticket_ledger.event.domain.ScheduleRepository;
import com.jipi.ticket_ledger.seat.domain.Seat;
import com.jipi.ticket_ledger.seat.domain.SeatRepository;
import com.jipi.ticket_ledger.support.PostgresTestContainerSupport;
import com.jipi.ticket_ledger.user.domain.User;
import com.jipi.ticket_ledger.user.domain.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

// 좌석 DB 락 두 겹을 실제 Postgres 로 검증한다(#92 R2·R3).
// R2: Seat @Version — 활성 좌석 유니크 인덱스(V7)를 거치지 않는 순수 좌석 갱신 경합에서 늦은 쪽을 막는다.
// R3: Redis 장애 시 비관적 락 폴백 — FOR UPDATE + SET LOCAL lock_timeout 1초 + 타임아웃을 사용자 예외로 변환.
@SpringBootTest(properties = "app.scheduling.enabled=false")
class SeatDatabaseLockIntegrationTest extends PostgresTestContainerSupport {

    private static final String LOCK_TIMEOUT_MESSAGE = "다른 사용자가 선택 중인 좌석입니다. 잠시 후 다시 시도해주세요.";

    @Autowired
    private ReservationService reservationService;

    @Autowired
    private SeatRepository seatRepository;

    @Autowired
    private EventRepository eventRepository;

    @Autowired
    private ScheduleRepository scheduleRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("R2: 같은 좌석을 두 트랜잭션이 읽고 각각 hold 하면 늦게 flush 한 쪽이 @Version 충돌로 실패한다")
    void seatVersionRejectsLostUpdate() {
        SeatFixture fixture = createSeatFixture("version");
        TransactionTemplate outer = new TransactionTemplate(transactionManager);
        TransactionTemplate inner = new TransactionTemplate(transactionManager);
        inner.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        Throwable conflict = outer.execute(status -> {
            Seat staleSeat = seatRepository.findById(fixture.seatId()).orElseThrow();
            // 다른 트랜잭션이 먼저 같은 좌석을 hold 하고 커밋한다.
            inner.executeWithoutResult(innerStatus -> seatRepository.findById(fixture.seatId()).orElseThrow().hold());

            staleSeat.hold();
            Throwable thrown = assertThrows(ObjectOptimisticLockingFailureException.class, seatRepository::flush);
            status.setRollbackOnly();
            return thrown;
        });

        assertInstanceOf(ObjectOptimisticLockingFailureException.class, conflict);
        // 먼저 커밋한 한 번의 갱신만 반영된다(version 0 → 1).
        assertEquals("HELD", jdbcTemplate.queryForObject(
                "SELECT status FROM seats WHERE id = ?", String.class, fixture.seatId()));
        assertEquals(1L, jdbcTemplate.queryForObject(
                "SELECT version FROM seats WHERE id = ?", Long.class, fixture.seatId()));
    }

    @Test
    @DisplayName("R3: 비관적 락 폴백으로 여러 스레드가 같은 좌석을 요청하면 한 건만 성공한다")
    void pessimisticFallbackAllowsSingleWinner() throws Exception {
        int threadCount = 8;
        SeatFixture fixture = createSeatFixture("pessimistic-race");
        List<Long> userIds = new ArrayList<>();
        for (int index = 0; index < threadCount; index++) {
            userIds.add(userRepository.save(new User(
                    "pessimistic-race-" + index + "-" + fixture.runId() + "@test.com",
                    "password", "tester" + index, LocalDateTime.now())).getId());
        }

        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Long>> futures = new ArrayList<>();
        try {
            for (Long userId : userIds) {
                futures.add(executor.submit(() -> {
                    start.await();
                    return reservationService.createReservationWithPessimisticLock(
                            userId, fixture.scheduleId(), List.of(fixture.seatId()));
                }));
            }
            start.countDown();

            int success = 0;
            List<Throwable> failures = new ArrayList<>();
            for (Future<Long> future : futures) {
                try {
                    future.get(30, TimeUnit.SECONDS);
                    success++;
                } catch (ExecutionException exception) {
                    failures.add(exception.getCause());
                }
            }

            assertEquals(1, success);
            assertEquals(threadCount - 1, failures.size());
            // 패자는 FOR UPDATE 대기 후 좌석 상태 검증(이미 HELD) 또는 락 대기 상한 초과로 거절된다. 둘 다 ISE.
            failures.forEach(failure -> assertInstanceOf(IllegalStateException.class, failure, failure.toString()));
        } finally {
            executor.shutdownNow();
        }

        assertEquals("HELD", jdbcTemplate.queryForObject(
                "SELECT status FROM seats WHERE id = ?", String.class, fixture.seatId()));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM reservations WHERE seat_id = ?", Integer.class, fixture.seatId()));
    }

    @Test
    @DisplayName("R3: 다른 트랜잭션이 좌석 행을 FOR UPDATE 로 잡고 있으면 약 1초(lock_timeout) 뒤 사용자 예외로 거절하고 아무것도 쓰지 않는다")
    void pessimisticFallbackTimesOutWhileSeatRowIsLocked() throws Exception {
        SeatFixture fixture = createSeatFixture("pessimistic-timeout");
        Long userId = userRepository.save(new User(
                "pessimistic-timeout-" + fixture.runId() + "@test.com", "password", "tester", LocalDateTime.now())).getId();

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (PreparedStatement statement = holder.prepareStatement("SELECT id FROM seats WHERE id = ? FOR UPDATE")) {
                statement.setLong(1, fixture.seatId());
                statement.executeQuery().close();
            }

            try {
                long startedAt = System.nanoTime();
                Future<Long> future = executor.submit(() -> reservationService.createReservationWithPessimisticLock(
                        userId, fixture.scheduleId(), List.of(fixture.seatId())));
                // lock_timeout 이 없으면 여기서 무한 대기 → TimeoutException 으로 실패한다.
                ExecutionException thrown = assertThrows(ExecutionException.class, () -> future.get(10, TimeUnit.SECONDS));
                long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);

                IllegalStateException cause = assertInstanceOf(IllegalStateException.class, thrown.getCause(),
                        String.valueOf(thrown.getCause()));
                assertEquals(LOCK_TIMEOUT_MESSAGE, cause.getMessage());
                // 즉시 실패(NOWAIT)도, 무한 대기도 아닌 1초 상한 대기.
                assertTrue(elapsedMillis >= 900 && elapsedMillis < 5_000, "elapsedMillis=" + elapsedMillis);
            } finally {
                holder.rollback();
            }
        } finally {
            executor.shutdownNow();
        }

        assertEquals("AVAILABLE", jdbcTemplate.queryForObject(
                "SELECT status FROM seats WHERE id = ?", String.class, fixture.seatId()));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM reservations WHERE seat_id = ?", Integer.class, fixture.seatId()));
    }

    private SeatFixture createSeatFixture(String label) {
        LocalDateTime now = LocalDateTime.now();
        String runId = label + "-" + System.nanoTime();
        Event event = eventRepository.save(new Event("db lock " + runId, "fixture", "test venue",
                now.minusDays(1), now));
        Schedule schedule = scheduleRepository.save(new Schedule(event, now.plusDays(1), now.plusDays(1).plusHours(2), now));
        Seat seat = seatRepository.save(new Seat(schedule, "L-1", "VIP", 100_000, now));
        return new SeatFixture(runId, schedule.getId(), seat.getId());
    }

    private record SeatFixture(String runId, Long scheduleId, Long seatId) {
    }
}
