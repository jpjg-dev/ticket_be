package com.jipi.ticket_ledger.performance;

import com.jipi.ticket_ledger.support.PostgresTestContainerSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Outbox 백로그 집계(JdbcPaymentOutboxRelayStore.BACKLOG_SQL)에 WHERE status IN ('PENDING','HOLD_MANUAL') 를 붙이기 전후
 * 실행 계획·결과 비교 프로브(기본 실행 제외). PUBLISHED 가 대부분인 운영 분포를 흉내 낸다.
 * <p>
 * 실행: {@code OUTBOX_BACKLOG_EXPLAIN=true ./gradlew test --tests "*OutboxBacklogQueryPlanProbeTest"}
 * 결과: {@code build/reports/outbox-backlog-explain.txt}
 * <p>
 * 단독 실행용(20만 행 시드). 집계 SQL 은 운영 BACKLOG_SQL 을 옮겨 적은 것이라(:now → now()) 운영 SQL 을 바꾸면 함께 맞춘다.
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "OUTBOX_BACKLOG_EXPLAIN", matches = "true")
class OutboxBacklogQueryPlanProbeTest extends PostgresTestContainerSupport {

    private static final int EVENTS = 200_000;

    private static final String AGGREGATES = """
            SELECT COUNT(*) FILTER (WHERE status = 'PENDING') AS pending_count,
                   COUNT(*) FILTER (WHERE status = 'HOLD_MANUAL') AS hold_manual_count,
                   COUNT(*) FILTER (WHERE status = 'PENDING' AND claim_token IS NOT NULL AND claimed_until > now())
                       AS active_lease_count,
                   COALESCE(EXTRACT(EPOCH FROM (now() - MIN(created_at) FILTER (WHERE status = 'PENDING'))), 0)
                       AS oldest_pending_age_seconds
              FROM payment_outbox_events""";
    private static final String BEFORE = AGGREGATES;
    private static final String AFTER = AGGREGATES + "\n WHERE status IN ('PENDING', 'HOLD_MANUAL')";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void explainBacklogBeforeAndAfter() throws IOException {
        seed();
        StringBuilder report = new StringBuilder();
        report.append(jdbcTemplate.queryForList(
                "SELECT status, count(*) c FROM payment_outbox_events GROUP BY status ORDER BY status")).append("\n\n");

        Map<String, Object> before = jdbcTemplate.queryForMap(BEFORE);
        Map<String, Object> after = jdbcTemplate.queryForMap(AFTER);
        assertEquals(before.get("pending_count"), after.get("pending_count"));
        assertEquals(before.get("hold_manual_count"), after.get("hold_manual_count"));
        assertEquals(before.get("active_lease_count"), after.get("active_lease_count"));
        report.append("before=").append(before).append("\nafter =").append(after).append("\n\n");

        double beforeMs = medianMs(BEFORE, report, "BEFORE (no WHERE)");
        double afterMs = medianMs(AFTER, report, "AFTER (WHERE status IN PENDING/HOLD_MANUAL)");
        report.append(String.format("%nSUMMARY median execution: before=%.3f ms after=%.3f ms%n", beforeMs, afterMs));

        Path out = Path.of("build", "reports", "outbox-backlog-explain.txt");
        Files.createDirectories(out.getParent());
        Files.writeString(out, report.toString());
        System.out.println(report);
    }

    private void seed() {
        jdbcTemplate.execute("""
                INSERT INTO users (created_at, name, email, password, role, status)
                VALUES (now(), 'outbox-probe', 'outbox-probe@test.com', 'x', 'ROLE_USER', 'ACTIVE')""");
        long userId = jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = 'outbox-probe@test.com'", Long.class);
        jdbcTemplate.update("""
                INSERT INTO reservation_groups (created_at, expires_at, user_id, status)
                SELECT now(), now() + interval '10 minutes', ?, 'CONFIRMED' FROM generate_series(1, ?)""", userId, EVENTS);
        long firstGroup = jdbcTemplate.queryForObject("SELECT max(id) FROM reservation_groups", Long.class) - EVENTS + 1;
        jdbcTemplate.update("""
                INSERT INTO payments (amount, vat_amount, total_amount, requested_at, reservation_group_id, currency, status, order_id)
                SELECT 10000, 1000, 11000, now(), ? + g - 1, 'KRW', 'APPROVED', 'outbox-probe-' || g FROM generate_series(1, ?) g""",
                firstGroup, EVENTS);
        long firstPayment = jdbcTemplate.queryForObject("SELECT max(id) FROM payments", Long.class) - EVENTS + 1;
        // 대부분 PUBLISHED, 미발행(PENDING) 100건, HOLD_MANUAL 5건.
        jdbcTemplate.update("""
                INSERT INTO payment_outbox_events (event_id, payment_id, event_type, event_version, payload, payload_hash, status,
                                                   retry_count, occurred_at, created_at, published_at)
                SELECT gen_random_uuid(), ? + g - 1, 'PaymentApproved', 1, '{}'::jsonb, encode(sha256('{}'::bytea), 'hex'),
                       CASE WHEN g % 2000 = 0 THEN 'PENDING' WHEN g % 40000 = 1 THEN 'HOLD_MANUAL' ELSE 'PUBLISHED' END,
                       0, now() - (g % 1000) * interval '1 second', now() - (g % 1000) * interval '1 second',
                       CASE WHEN g % 2000 = 0 OR g % 40000 = 1 THEN NULL ELSE now() END
                  FROM generate_series(1, ?) g""", firstPayment, EVENTS);
        jdbcTemplate.execute("VACUUM ANALYZE payment_outbox_events");
    }

    private double medianMs(String sql, StringBuilder report, String title) {
        jdbcTemplate.queryForList("EXPLAIN (ANALYZE) " + sql, String.class);
        double[] times = new double[5];
        List<String> plan = null;
        for (int i = 0; i < times.length; i++) {
            plan = jdbcTemplate.queryForList("EXPLAIN (ANALYZE, BUFFERS) " + sql, String.class);
            times[i] = plan.stream().filter(line -> line.startsWith("Execution Time:"))
                    .mapToDouble(line -> Double.parseDouble(line.replace("Execution Time:", "").replace("ms", "").trim()))
                    .findFirst().orElseThrow();
        }
        Arrays.sort(times);
        report.append("--- ").append(title).append('\n');
        plan.forEach(line -> report.append(line).append('\n'));
        return times[2];
    }
}
