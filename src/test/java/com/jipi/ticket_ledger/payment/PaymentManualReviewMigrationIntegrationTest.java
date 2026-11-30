package com.jipi.ticket_ledger.payment;

import com.jipi.ticket_ledger.support.PostgresTestContainerSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

// 공유 Postgres 컨테이너는 클래스마다 재기동되므로, 같은 설정의 캐시된 컨텍스트를 재사용하지 않도록 고유 설정 + AFTER_CLASS 로 둔다.
@SpringBootTest(properties = "app.scheduling.enabled=false")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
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

    private String constraintDefinition(String constraintName) {
        return jdbcTemplate.queryForObject(
                "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = ?",
                String.class,
                constraintName
        );
    }
}
