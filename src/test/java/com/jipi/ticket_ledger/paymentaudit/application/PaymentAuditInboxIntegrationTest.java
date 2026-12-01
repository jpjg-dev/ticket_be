package com.jipi.ticket_ledger.paymentaudit.application;

import com.jipi.ticket_ledger.paymentaudit.application.model.PaymentAuditConsumeResult;
import com.jipi.ticket_ledger.paymentaudit.application.model.PaymentAuditEvent;
import com.jipi.ticket_ledger.paymentaudit.application.port.out.PaymentAuditInboxStore;
import com.jipi.ticket_ledger.paymentaudit.application.model.PaymentAuditRecordMetadata;
import com.jipi.ticket_ledger.support.PostgresTestContainerSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(properties = {
        "spring.jpa.show-sql=false",
        "logging.level.org.hibernate.SQL=OFF"
})
class PaymentAuditInboxIntegrationTest extends PostgresTestContainerSupport {

    @Autowired
    private PaymentAuditInboxTransactionService transactionService;

    @Autowired
    private PaymentAuditInboxStore inboxStore;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @AfterEach
    void cleanup() {
        jdbcTemplate.update("DELETE FROM payment_event_audit");
        jdbcTemplate.update("DELETE FROM payment_event_inbox");
    }

    @Test
    void firstDeliveryCreatesInboxAndAuditAndSemanticDuplicateIsNoop() {
        UUID eventId = UUID.randomUUID();
        String first = payload(eventId, 11000);
        String reordered = reorderedPayload(eventId, 11000);

        PaymentAuditConsumeResult processed = transactionService.consume(
                "1", first, metadata(0)
        );
        PaymentAuditConsumeResult duplicate = transactionService.consume(
                "1", reordered, metadata(1)
        );

        assertEquals(PaymentAuditConsumeResult.Outcome.PROCESSED, processed.outcome());
        assertEquals(PaymentAuditConsumeResult.Outcome.DUPLICATE, duplicate.outcome());
        assertEquals(1, count("payment_event_inbox"));
        assertEquals(1, count("payment_event_audit"));
    }

    @Test
    void sameEventIdWithDifferentPayloadIsRejectedWithoutChangingOriginalAudit() {
        UUID eventId = UUID.randomUUID();
        transactionService.consume("1", payload(eventId, 11000), metadata(0));

        assertThrows(
                PaymentInboxPayloadConflictException.class,
                () -> transactionService.consume("1", payload(eventId, 22000), metadata(1))
        );

        assertEquals(1, count("payment_event_inbox"));
        assertEquals(1, count("payment_event_audit"));
        assertEquals(11000, jdbcTemplate.queryForObject(
                "SELECT total_amount FROM payment_event_audit WHERE event_id = ?",
                Integer.class,
                eventId
        ));
    }

    @Test
    void manualSourceCanceledEventIsRecorded() {
        UUID eventId = UUID.randomUUID();
        String payload = """
                {"eventId":"%s","eventType":"PaymentCanceled","eventVersion":1,"paymentId":1,"orderId":"order-1","reservationGroupId":2,"userId":3,"totalAmount":11000,"currency":"KRW","occurredAt":"2026-08-25T00:00:00Z","source":"MANUAL"}
                """.formatted(eventId);

        PaymentAuditConsumeResult result = transactionService.consume("1", payload, metadata(0));

        assertEquals(PaymentAuditConsumeResult.Outcome.PROCESSED, result.outcome());
        assertEquals("MANUAL", jdbcTemplate.queryForObject(
                "SELECT source FROM payment_event_audit WHERE event_id = ?", String.class, eventId));
    }

    @Test
    void auditConsumerWritesInboxUnderItsOwnConsumerName() {
        UUID eventId = UUID.randomUUID();
        transactionService.consume("1", payload(eventId, 11000), metadata(0));

        assertEquals(PaymentAuditInboxTransactionService.CONSUMER_NAME, jdbcTemplate.queryForObject(
                "SELECT consumer_name FROM payment_event_inbox WHERE event_id = ?", String.class, eventId));
    }

    @Test
    void inboxUniqueKeysAreScopedByConsumer() {
        List<String> uniques = jdbcTemplate.queryForList("""
                SELECT pg_get_constraintdef(oid) FROM pg_constraint
                 WHERE conrelid = 'payment_event_inbox'::regclass AND contype = 'u'
                 ORDER BY 1""", String.class);

        assertEquals(List.of(
                "UNIQUE (consumer_name, event_id)",
                "UNIQUE (consumer_name, topic, record_partition, record_offset)"
        ), uniques);
    }

    @Test
    void differentConsumersEachRecordSameEventAndOffsetWhileSameConsumerStillDedups() {
        UUID eventId = UUID.randomUUID();
        PaymentAuditEvent event = new PaymentAuditEvent(eventId, "PaymentApproved", 1, 1L, "order-1", 2L, 3L,
                11000, "KRW", Instant.parse("2026-08-25T00:00:00Z"), "NORMAL");
        String hash = "a".repeat(64);
        PaymentAuditRecordMetadata sameRecord = metadata(7);
        Instant now = Instant.parse("2026-08-25T00:00:01Z");

        // 같은 Kafka record(같은 eventId·offset)를 두 소비자가 각자 기록한다.
        assertTrue(inboxStore.insertInboxIfAbsent("payment-audit", event, hash, sameRecord, now));
        assertTrue(inboxStore.insertInboxIfAbsent("another-consumer", event, hash, sameRecord, now));
        // 같은 소비자는 eventId 로도, record 위치로도 여전히 중복이 걸러진다.
        assertFalse(inboxStore.insertInboxIfAbsent("payment-audit", event, hash, sameRecord, now));
        assertFalse(inboxStore.insertInboxIfAbsent("payment-audit", event, hash, metadata(8), now));

        assertEquals(2, count("payment_event_inbox"));
        assertTrue(inboxStore.findInboxByEventId("another-consumer", eventId).isPresent());
        assertTrue(inboxStore.findInboxByRecord("another-consumer", "ticketledger-payment-events", 0, 7).isPresent());
        assertTrue(inboxStore.findInboxByEventId("unknown-consumer", eventId).isEmpty());
    }

    private PaymentAuditRecordMetadata metadata(long offset) {
        return new PaymentAuditRecordMetadata(
                "ticketledger-payment-events",
                0,
                offset,
                Instant.parse("2026-08-25T00:00:00Z")
        );
    }

    private int count(String table) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private String payload(UUID eventId, int totalAmount) {
        return """
                {"eventId":"%s","eventType":"PaymentApproved","eventVersion":1,"paymentId":1,"orderId":"order-1","reservationGroupId":2,"userId":3,"totalAmount":%d,"currency":"KRW","occurredAt":"2026-08-25T00:00:00Z","source":"NORMAL"}
                """.formatted(eventId, totalAmount);
    }

    private String reorderedPayload(UUID eventId, int totalAmount) {
        return """
                {"source":"NORMAL","currency":"KRW","totalAmount":%d,"userId":3,"reservationGroupId":2,"orderId":"order-1","paymentId":1,"eventVersion":1,"eventType":"PaymentApproved","occurredAt":"2026-08-25T00:00:00Z","eventId":"%s"}
                """.formatted(totalAmount, eventId);
    }
}
