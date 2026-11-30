package com.jipi.ticket_ledger.payment;

import com.jipi.ticket_ledger.payment.domain.PaymentReviewReason;
import com.jipi.ticket_ledger.payment.domain.PaymentStatus;
import com.jipi.ticket_ledger.support.PostgresTestContainerSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 결제 스키마 검증. 특히 enum ↔ DB 정합성(상태 CHECK, 사유 CHECK, 회색지대 부분 인덱스 조건)을 확인해
 * 결제 상태/사유를 추가하고 마이그레이션을 빠뜨리면 빌드가 실패하게 한다(컴파일 타임 분류는 DB 쪽을 보지 못한다).
 */
@SpringBootTest
class PaymentManualReviewMigrationIntegrationTest extends PostgresTestContainerSupport {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("스키마↔enum: payments 상태 CHECK 값은 PaymentStatus.values() 와 정확히 같다")
    void paymentStatusCheckMatchesEnum() {
        String definition = constraintDefinition("payments_status_check");

        assertEquals(enumNames(PaymentStatus.values()), quotedValues(definition), definition);
    }

    @Test
    @DisplayName("스키마↔enum: payments.review_reason VARCHAR(30) 이고 사유 CHECK 값은 PaymentReviewReason.values() 와 같다")
    void reviewReasonColumnAndCheck() {
        Integer length = jdbcTemplate.queryForObject("""
                SELECT character_maximum_length
                  FROM information_schema.columns
                 WHERE table_name = 'payments' AND column_name = 'review_reason'
                """, Integer.class);
        String definition = constraintDefinition("payments_review_reason_check");

        assertEquals(30, length);
        assertEquals(enumNames(PaymentReviewReason.values()), quotedValues(definition), definition);
    }

    @Test
    @DisplayName("스키마: payment_manual_resolution_audit 테이블과 (payment_id, resolved_at) 인덱스가 생성된다")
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
    @DisplayName("스키마: payment_event_audit.source CHECK 에 MANUAL 이 추가된다")
    void eventAuditSourceCheckIncludesManual() {
        String definition = constraintDefinition("payment_event_audit_source_check");

        assertTrue(definition.contains("MANUAL"), definition);
        assertTrue(definition.contains("RECOVERY"), definition);
    }

    @Test
    @DisplayName("스키마: payments 의 Instant 컬럼(진입·확정 시각)은 모두 timestamptz 다")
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
    @DisplayName("스키마↔enum: 회색지대 부분 인덱스 조건은 보정·관리자 소유(Driver) 상태 집합과 정확히 같다")
    void grayZonePartialIndexMatchesClassification() {
        String indexDefinition = jdbcTemplate.queryForObject(
                "SELECT indexdef FROM pg_indexes WHERE indexname = 'idx_payments_gray_zone_status'", String.class);
        String predicate = indexDefinition.substring(indexDefinition.indexOf(" WHERE "));
        Set<String> grayZone = Arrays.stream(PaymentStatus.values())
                .filter(status -> status.driver() == PaymentStatus.Driver.RECOVERY_SCHEDULER
                        || status.driver() == PaymentStatus.Driver.ADMIN_REVIEW)
                .map(Enum::name)
                .collect(Collectors.toSet());

        assertTrue(indexDefinition.contains("(status, id)"), indexDefinition);
        assertEquals(grayZone, quotedValues(predicate), indexDefinition);
    }

    // CHECK/인덱스 정의에 나오는 '값' 리터럴들(::character varying 캐스트 등은 무시).
    private static Set<String> quotedValues(String definition) {
        Matcher matcher = Pattern.compile("'([^']+)'").matcher(definition);
        Set<String> values = new HashSet<>();
        while (matcher.find()) {
            values.add(matcher.group(1));
        }
        return values;
    }

    private static Set<String> enumNames(Enum<?>[] values) {
        return Arrays.stream(values).map(Enum::name).collect(Collectors.toSet());
    }

    private String constraintDefinition(String constraintName) {
        return jdbcTemplate.queryForObject(
                "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = ?",
                String.class,
                constraintName
        );
    }
}
