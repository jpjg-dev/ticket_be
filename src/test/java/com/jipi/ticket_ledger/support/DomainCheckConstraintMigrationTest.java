package com.jipi.ticket_ledger.support;

import com.jipi.ticket_ledger.reservation.domain.ReservationGroupStatus;
import com.jipi.ticket_ledger.reservation.domain.ReservationStatus;
import com.jipi.ticket_ledger.seat.domain.SeatStatus;
import com.jipi.ticket_ledger.user.domain.UserRole;
import com.jipi.ticket_ledger.user.domain.UserStatus;
import com.jipi.ticket_ledger.featureflag.domain.QueueMode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V8 도메인 CHECK 검증. 상태/역할 enum 에 값을 추가하고 마이그레이션을 빠뜨리면 여기서 실패한다
 * (PaymentManualReviewMigrationIntegrationTest 의 결제 상태 대조와 같은 방식).
 */
@SpringBootTest
class DomainCheckConstraintMigrationTest extends PostgresTestContainerSupport {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    static Stream<Arguments> enumChecks() {
        return Stream.of(
                Arguments.of("users_role_check", UserRole.values()),
                Arguments.of("users_status_check", UserStatus.values()),
                Arguments.of("seats_status_check", SeatStatus.values()),
                Arguments.of("reservation_groups_status_check", ReservationGroupStatus.values()),
                Arguments.of("reservations_status_check", ReservationStatus.values()),
                // V11(#97): SHADOW 제거 후 OFF/ENFORCED 만 허용한다.
                Arguments.of("queue_feature_flags_mode_check", QueueMode.values())
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("enumChecks")
    @DisplayName("스키마↔enum: 상태·역할 CHECK 값은 enum values() 와 정확히 같다")
    void enumCheckMatchesEnum(String constraintName, Enum<?>[] values) {
        String definition = constraintDefinition(constraintName);

        assertEquals(enumNames(values), quotedValues(definition), definition);
    }

    @Test
    @DisplayName("스키마: 값 범위 CHECK(좌석 가격 >= 0, 결제 금액 > 0, 회차 종료 > 시작, 예매 만료 > 생성(V9), 이메일 소문자)와 outbox payload_hash NOT NULL")
    void rangeChecksAndNotNull() {
        assertTrue(constraintDefinition("seats_price_check").contains("price >= 0"));
        assertTrue(constraintDefinition("payments_amount_check").contains("amount > 0"));
        assertTrue(constraintDefinition("schedules_end_after_start_check").contains("end_at > start_at"));
        assertTrue(constraintDefinition("reservation_groups_expires_after_created_check").contains("expires_at > created_at"));
        assertTrue(constraintDefinition("users_email_lowercase_check").contains("lower"));
        assertEquals("NO", jdbcTemplate.queryForObject("""
                SELECT is_nullable FROM information_schema.columns
                 WHERE table_name = 'payment_outbox_events' AND column_name = 'payload_hash'""", String.class));
    }

    @Test
    @DisplayName("스키마: 수동 종결 감사 payment_id 는 payments 를 참조하고, admin_user_id 에는 FK 가 없다")
    void auditForeignKeys() {
        assertTrue(constraintDefinition("fk_payment_manual_resolution_audit_payment").contains("REFERENCES payments(id)"));
        Integer otherForeignKeys = jdbcTemplate.queryForObject("""
                SELECT COUNT(*)
                  FROM pg_constraint c
                  JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = ANY (c.conkey)
                 WHERE c.contype = 'f'
                   AND c.conrelid::regclass::text = 'payment_manual_resolution_audit'
                   AND a.attname = 'admin_user_id'""", Integer.class);
        assertEquals(0, otherForeignKeys);
    }

    @Test
    @DisplayName("스키마(V12, #98): Kafka 감사 테이블은 없고, outbox 는 감사 로그 컬럼만 남는다(relay 컬럼 제거)")
    void kafkaAuditTablesAndRelayColumnsAreDropped() {
        List<String> droppedTables = jdbcTemplate.queryForList("""
                SELECT table_name FROM information_schema.tables
                 WHERE table_schema = 'public'
                   AND table_name IN ('payment_event_inbox', 'payment_event_audit', 'payment_outbox_requeue_audit')""",
                String.class);
        List<String> outboxColumns = jdbcTemplate.queryForList("""
                SELECT column_name FROM information_schema.columns
                 WHERE table_schema = 'public' AND table_name = 'payment_outbox_events'""", String.class);

        assertEquals(List.of(), droppedTables);
        assertEquals(Set.of("id", "event_id", "payment_id", "event_type", "event_version", "payload", "payload_hash",
                "occurred_at", "created_at"), Set.copyOf(outboxColumns));
    }

    @Test
    @DisplayName("스키마: 대문자가 섞인 이메일은 DB 가 거절한다(앱은 저장 전에 정규화)")
    void uppercaseEmailRejected() {
        assertThrows(DataIntegrityViolationException.class, () -> jdbcTemplate.update("""
                INSERT INTO users (created_at, name, email, password, role, status)
                VALUES (now(), 'check', 'Upper@Test.com', 'x', 'ROLE_USER', 'ACTIVE')"""));
    }

    // CHECK 정의에 나오는 '값' 리터럴들(::character varying 캐스트 등은 무시).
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
                "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = ?", String.class, constraintName);
    }
}
