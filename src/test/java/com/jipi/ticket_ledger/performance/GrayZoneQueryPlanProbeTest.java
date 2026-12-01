package com.jipi.ticket_ledger.performance;

import com.jipi.ticket_ledger.support.PostgresTestContainerSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.StatementCallback;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 회색지대 조회의 인덱스 필요성 근거 수집용 프로브(기본 실행 제외).
 * <p>
 * 실행: {@code PROBE_GRAY_ZONE_EXPLAIN=true ./gradlew test --tests "*GrayZoneQueryPlanProbeTest"}
 * 결과: {@code build/reports/gray-zone-explain.txt}
 * <p>
 * 운영과 비슷한 분포(대부분 APPROVED, 회색지대·REVIEW 는 소수)로 결제를 대량 생성한 뒤,
 * 보정 스케줄러·게이지·관리자 목록이 쓰는 조회를 EXPLAIN (ANALYZE, BUFFERS) 로 인덱스 없음/부분 인덱스 있음 두 번 잰다.
 * SQL 은 JPQL 이 생성하는 형태를 그대로 옮겼다.
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "PROBE_GRAY_ZONE_EXPLAIN", matches = "true")
class GrayZoneQueryPlanProbeTest extends PostgresTestContainerSupport {

    private static final int PAYMENTS = 500_000;
    // 기준 스키마(V1)가 만드는 실제 인덱스. "인덱스 없음" 측정을 위해 잠시 지웠다가 같은 정의로 다시 만든다.
    private static final String GRAY_ZONE_INDEX = "idx_payments_gray_zone_status";

    private static final Map<String, String> QUERIES = new LinkedHashMap<>();

    static {
        QUERIES.put("stale CONFIRMING ids (batch 20)", """
                select p.id from payments p
                 where p.status = 'CONFIRMING' and p.confirming_at <= now() - interval '1 minute'
                 order by p.id asc limit 20""");
        QUERIES.put("stale CANCELING ids (batch 20)", """
                select p.id from payments p
                 where p.status = 'CANCELING' and p.canceling_at <= now() - interval '1 minute'
                 order by p.id asc limit 20""");
        QUERIES.put("count CONFIRMING", "select count(*) from payments p where p.status = 'CONFIRMING'");
        QUERIES.put("count CANCELING", "select count(*) from payments p where p.status = 'CANCELING'");
        QUERIES.put("count CONFIRM_REVIEW", "select count(*) from payments p where p.status = 'CONFIRM_REVIEW'");
        QUERIES.put("count CANCEL_REVIEW", "select count(*) from payments p where p.status = 'CANCEL_REVIEW'");
        QUERIES.put("min confirming_at", "select min(p.confirming_at) from payments p where p.status = 'CONFIRMING'");
        QUERIES.put("min canceling_at", "select min(p.canceling_at) from payments p where p.status = 'CANCELING'");
        QUERIES.put("review list (top 100)", """
                select p.* from payments p
                 where p.status in ('CONFIRM_REVIEW', 'CANCEL_REVIEW')
                 order by case when p.status = 'CONFIRM_REVIEW' then p.confirming_at else p.canceling_at end asc nulls last,
                          p.id asc
                 limit 100""");
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void explainGrayZoneQueries() throws IOException {
        seed();
        StringBuilder report = new StringBuilder();
        report.append("payments=").append(count("payments")).append('\n');
        report.append(jdbcTemplate.queryForList(
                        "select status, count(*) c from payments group by status order by status")
                .toString()).append("\n\n");

        jdbcTemplate.execute("DROP INDEX IF EXISTS " + GRAY_ZONE_INDEX);
        report.append("=== WITHOUT gray-zone index ===\n");
        Map<String, Double> before = runAll(report);

        jdbcTemplate.execute("CREATE INDEX " + GRAY_ZONE_INDEX + " ON payments (status, id) "
                + "WHERE status IN ('CONFIRMING', 'CANCELING', 'CONFIRM_REVIEW', 'CANCEL_REVIEW')");
        jdbcTemplate.execute("ANALYZE payments");
        report.append("index size=").append(jdbcTemplate.queryForObject(
                "select pg_size_pretty(pg_relation_size('" + GRAY_ZONE_INDEX + "'))", String.class)).append('\n');
        report.append("table size=").append(jdbcTemplate.queryForObject(
                "select pg_size_pretty(pg_relation_size('payments'))", String.class)).append("\n\n");

        report.append("=== WITH partial index (status, id) WHERE status IN gray/review ===\n");
        Map<String, Double> after = runAll(report);

        // countByStatus(:status) 는 바인드 파라미터다. 부분 인덱스는 generic plan 에서 쓸 수 없으므로
        // 서버측 prepared statement 가 반복 실행돼도 custom plan 으로 인덱스를 타는지, generic plan(최악)이면 어떻게 되는지 본다.
        report.append("\n=== PREPARED count(*) where status = $1 ===\n");
        jdbcTemplate.execute((StatementCallback<Void>) statement -> {
            statement.execute("PREPARE count_by_status(varchar) AS select count(*) from payments where status = $1");
            for (int i = 0; i < 8; i++) {
                statement.execute("EXECUTE count_by_status('CONFIRMING')");
            }
            appendPlan(report, statement, "auto plan_cache_mode, 9th execution",
                    "EXPLAIN (ANALYZE) EXECUTE count_by_status('CONFIRMING')");
            statement.execute("SET plan_cache_mode = force_generic_plan");
            appendPlan(report, statement, "force_generic_plan (worst case)",
                    "EXPLAIN (ANALYZE) EXECUTE count_by_status('CONFIRMING')");
            statement.execute("RESET plan_cache_mode");
            statement.execute("DEALLOCATE count_by_status");
            return null;
        });

        report.append("\n=== SUMMARY (median execution ms of 5 runs) ===\n");
        before.forEach((name, ms) -> report.append(String.format("%-34s before=%8.3f  after=%8.3f%n",
                name, ms, after.get(name))));

        Path out = Path.of("build", "reports", "gray-zone-explain.txt");
        Files.createDirectories(out.getParent());
        Files.writeString(out, report.toString());
        System.out.println(report);
    }

    private void seed() {
        jdbcTemplate.execute("""
                INSERT INTO users (created_at, name, email, password, role, status)
                SELECT now(), 'probe' || g, 'probe' || g || '@test.com', 'x', 'ROLE_USER', 'ACTIVE'
                  FROM generate_series(1, 1000) g""");
        long firstUser = jdbcTemplate.queryForObject("select min(id) from users where name like 'probe%'", Long.class);
        jdbcTemplate.update("""
                INSERT INTO reservation_groups (created_at, expires_at, user_id, status)
                SELECT now() - interval '30 days', now() - interval '29 days', ? + (g % 1000), 'CONFIRMED'
                  FROM generate_series(1, ?) g""", firstUser, PAYMENTS);
        // DataInitializer 데모 그룹과 섞이지 않게 방금 넣은 그룹 범위를 쓴다.
        long firstGroup = jdbcTemplate.queryForObject("select max(id) from reservation_groups", Long.class) - PAYMENTS + 1;
        // 분포: 회색지대·REVIEW 는 소수, 나머지는 종결/승인. 운영에서 회색지대는 보정 주기(1분) 안에 대부분 수렴한다.
        jdbcTemplate.update("""
                INSERT INTO payments (amount, vat_amount, total_amount, requested_at, confirming_at, approved_at, canceling_at, canceled_at,
                                      reservation_group_id, currency, status, order_id, payment_key, review_reason)
                SELECT 100000, 10000, 110000,
                       now() - interval '30 days',
                       now() - (g % 1440) * interval '1 minute',
                       now() - interval '29 days',
                       CASE WHEN s IN ('CANCELING', 'CANCELED', 'CANCEL_REVIEW') THEN now() - (g % 1440) * interval '1 minute' END,
                       CASE WHEN s = 'CANCELED' THEN now() - interval '1 day' END,
                       ? + g - 1, 'KRW', s, 'probe-order-' || g, 'probe-key-' || g,
                       CASE WHEN s IN ('CONFIRM_REVIEW', 'CANCEL_REVIEW') THEN 'UNKNOWN_PG_STATUS' END
                  FROM (SELECT g,
                               CASE
                                   WHEN g % 10000 = 1 THEN 'CONFIRMING'
                                   WHEN g % 10000 = 2 THEN 'CANCELING'
                                   WHEN g % 50000 = 3 THEN 'CONFIRM_REVIEW'
                                   WHEN g % 50000 = 4 THEN 'CANCEL_REVIEW'
                                   WHEN g % 50 = 0 THEN 'CANCELED'
                                   WHEN g % 100 = 1 THEN 'FAILED'
                                   ELSE 'APPROVED'
                               END AS s
                          FROM generate_series(1, ?) g) t""", firstGroup, PAYMENTS);
        jdbcTemplate.execute("VACUUM ANALYZE payments");
    }

    private Map<String, Double> runAll(StringBuilder report) {
        Map<String, Double> medians = new LinkedHashMap<>();
        QUERIES.forEach((name, sql) -> {
            // 워밍업 1회 후 5회 측정, 중앙값.
            explain(sql);
            double[] times = new double[5];
            List<String> plan = null;
            for (int i = 0; i < times.length; i++) {
                plan = explain(sql);
                times[i] = executionMs(plan);
            }
            Arrays.sort(times);
            medians.put(name, times[2]);
            report.append("--- ").append(name).append('\n');
            plan.forEach(line -> report.append(line).append('\n'));
        });
        return medians;
    }

    private static void appendPlan(StringBuilder report, Statement statement, String title, String sql)
            throws SQLException {
        report.append("--- ").append(title).append('\n');
        try (var rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                report.append(rs.getString(1)).append('\n');
            }
        }
    }

    private List<String> explain(String sql) {
        return jdbcTemplate.queryForList("EXPLAIN (ANALYZE, BUFFERS) " + sql, String.class);
    }

    private double executionMs(List<String> plan) {
        return plan.stream()
                .filter(line -> line.startsWith("Execution Time:"))
                .map(line -> line.replace("Execution Time:", "").replace("ms", "").trim())
                .mapToDouble(Double::parseDouble)
                .findFirst()
                .orElseThrow();
    }

    private long count(String table) {
        return jdbcTemplate.queryForObject("select count(*) from " + table, Long.class);
    }
}
