package com.jipi.ticket_ledger.payment;

import com.jipi.ticket_ledger.payment.domain.PaymentAmount;
import com.jipi.ticket_ledger.support.PostgresTestContainerSupport;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * V6(결제 금액 스냅샷) 백필 검증. V5 까지 적용한 별도 DB 에 결제를 넣고 V6 까지 올린 뒤(이후 버전은 그룹 없는 결제를 허용하지 않는다),
 * 채워진 vat_amount/total_amount 가 PaymentAmount.fromSeatTotalAmount(Java 계산)와 같은지 본다.
 * Spring 컨텍스트 없이 같은 Postgres 컨테이너의 별도 DB 를 쓴다.
 */
class PaymentAmountSnapshotMigrationTest extends PostgresTestContainerSupport {

    private static final String DATABASE = "payment_amount_snapshot_migration";
    // 반올림 경계(4→0, 5→1, 14→1, 15→2), 0, 일반 금액, int 범위 상단(total 이 int 안에 드는 최대 근처).
    private static final List<Integer> AMOUNTS = List.of(0, 1, 4, 5, 14, 15, 99, 95_000, 123_456, 1_952_257_860);

    @Test
    @DisplayName("V6 백필: 기존 결제의 vat_amount/total_amount 가 Java PaymentAmount 계산과 같고, 이후 불일치 값은 CHECK 가 막는다")
    void backfillMatchesJavaCalculationAndCheckRejectsMismatch() {
        JdbcTemplate admin = jdbc("test");
        admin.execute("DROP DATABASE IF EXISTS " + DATABASE);
        admin.execute("CREATE DATABASE " + DATABASE);
        try {
            migrate("5");
            JdbcTemplate db = jdbc(DATABASE);
            for (int i = 0; i < AMOUNTS.size(); i++) {
                db.update("""
                        INSERT INTO payments (amount, currency, status, requested_at, order_id)
                        VALUES (?, 'KRW', 'READY', now(), ?)""", AMOUNTS.get(i), "snapshot-" + i);
            }

            migrate("6");

            List<Map<String, Object>> rows = db.queryForList(
                    "SELECT amount, vat_amount, total_amount FROM payments ORDER BY id");
            assertEquals(AMOUNTS.size(), rows.size());
            for (Map<String, Object> row : rows) {
                PaymentAmount expected = PaymentAmount.fromSeatTotalAmount((Integer) row.get("amount"));
                assertEquals(expected.vatAmount(), row.get("vat_amount"), row.toString());
                assertEquals(expected.totalAmount(), row.get("total_amount"), row.toString());
            }

            assertThrows(DataIntegrityViolationException.class, () -> db.update(
                    "UPDATE payments SET total_amount = total_amount + 1 WHERE order_id = 'snapshot-7'"));
            assertThrows(DataIntegrityViolationException.class, () -> db.update("""
                    INSERT INTO payments (amount, currency, status, requested_at, order_id)
                    VALUES (1000, 'KRW', 'READY', now(), 'snapshot-missing')"""));
            assertThrows(DataIntegrityViolationException.class, () -> db.update(
                    "UPDATE payments SET vat_amount = -1, total_amount = amount - 1 WHERE order_id = 'snapshot-7'"));
        } finally {
            admin.execute("DROP DATABASE IF EXISTS " + DATABASE + " WITH (FORCE)");
        }
    }

    private void migrate(String target) {
        var configuration = Flyway.configure()
                .dataSource(url(DATABASE), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration");
        if (target != null) {
            configuration.target(target);
        }
        configuration.load().migrate();
    }

    private static JdbcTemplate jdbc(String database) {
        return new JdbcTemplate(new DriverManagerDataSource(url(database), POSTGRES.getUsername(), POSTGRES.getPassword()));
    }

    private static String url(String database) {
        return POSTGRES.getJdbcUrl().replaceFirst("/[^/?]+(\\?|$)", "/" + database + "$1");
    }
}
