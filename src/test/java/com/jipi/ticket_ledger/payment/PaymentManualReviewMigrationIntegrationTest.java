package com.jipi.ticket_ledger.payment;

import com.jipi.ticket_ledger.support.PostgresTestContainerSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
class PaymentManualReviewMigrationIntegrationTest extends PostgresTestContainerSupport {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("V19: payments 상태 CHECK 에 CONFIRM_REVIEW/CANCEL_REVIEW 가 포함된다")
    void paymentStatusCheckIncludesReviewStatuses() {
        String definition = constraintDefinition("payments_status_check");

        assertTrue(definition.contains("CONFIRM_REVIEW"), definition);
        assertTrue(definition.contains("CANCEL_REVIEW"), definition);
        assertTrue(definition.contains("CANCELING"), definition);
    }

    @Test
    @DisplayName("V19: payments.review_reason VARCHAR(30) 와 사유 CHECK 가 추가된다")
    void reviewReasonColumnAndCheck() {
        Integer length = jdbcTemplate.queryForObject("""
                SELECT character_maximum_length
                  FROM information_schema.columns
                 WHERE table_name = 'payments' AND column_name = 'review_reason'
                """, Integer.class);
        String definition = constraintDefinition("payments_review_reason_check");

        assertEquals(30, length);
        for (String reason : List.of("ORDER_ID_MISMATCH", "UNKNOWN_PG_STATUS",
                "PG_RESPONSE_MISMATCH", "REFUND_NOT_CONFIRMED")) {
            assertTrue(definition.contains(reason), definition);
        }
    }

    @Test
    @DisplayName("V19: payment_manual_resolution_audit 테이블과 (payment_id, resolved_at) 인덱스가 생성된다")
    void manualResolutionAuditTable() {
        List<String> columns = jdbcTemplate.queryForList("""
                SELECT column_name
                  FROM information_schema.columns
                 WHERE table_name = 'payment_manual_resolution_audit'
                """, String.class);
        String indexDefinition = jdbcTemplate.queryForObject("""
                SELECT indexdef FROM pg_indexes
                 WHERE indexname = 'idx_payment_manual_resolution_audit_payment'
                """, String.class);

        assertEquals(Set.of("id", "payment_id", "from_status", "to_status", "review_reason",
                "admin_user_id", "reason", "resolved_at"), Set.copyOf(columns));
        assertTrue(indexDefinition.contains("(payment_id, resolved_at)"), indexDefinition);
    }

    @Test
    @DisplayName("V19: payment_event_audit.source CHECK 에 MANUAL 이 추가된다")
    void eventAuditSourceCheckIncludesManual() {
        String definition = constraintDefinition("payment_event_audit_source_check");

        assertTrue(definition.contains("MANUAL"), definition);
        assertTrue(definition.contains("RECOVERY"), definition);
    }

    @Test
    @DisplayName("V20: payments 의 Instant 컬럼(진입·확정 시각)은 모두 timestamptz 다")
    void paymentInstantColumnsAreTimestamptz() {
        List<String> withoutZone = jdbcTemplate.queryForList("""
                SELECT column_name
                  FROM information_schema.columns
                 WHERE table_name = 'payments'
                   AND data_type = 'timestamp without time zone'
                """, String.class);

        assertEquals(List.of(), withoutZone);
    }

    @Test
    @DisplayName("V21: 회색지대·수동 확인 상태만 담는 (status, id) 부분 인덱스가 생성된다")
    void grayZonePartialIndex() {
        String indexDefinition = jdbcTemplate.queryForObject(
                "SELECT indexdef FROM pg_indexes WHERE indexname = 'idx_payments_gray_zone_status'", String.class);

        assertTrue(indexDefinition.contains("(status, id)"), indexDefinition);
        for (String status : List.of("CONFIRMING", "CANCELING", "CONFIRM_REVIEW", "CANCEL_REVIEW")) {
            assertTrue(indexDefinition.contains(status), indexDefinition);
        }
        assertTrue(!indexDefinition.contains("APPROVED"), indexDefinition);
    }

    private String constraintDefinition(String constraintName) {
        return jdbcTemplate.queryForObject(
                "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = ?",
                String.class,
                constraintName
        );
    }
}
