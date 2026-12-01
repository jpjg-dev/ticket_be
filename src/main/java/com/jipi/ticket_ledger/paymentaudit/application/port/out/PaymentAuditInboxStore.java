package com.jipi.ticket_ledger.paymentaudit.application.port.out;

import com.jipi.ticket_ledger.paymentaudit.application.model.PaymentAuditEvent;
import com.jipi.ticket_ledger.paymentaudit.application.model.PaymentAuditRecordMetadata;
import com.jipi.ticket_ledger.paymentaudit.application.model.StoredEventFingerprint;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Kafka Inbox 와 감사 기록 저장소. Inbox 는 소비자별로 구분된다 — 모든 Inbox 조회·저장은 소비자 이름(consumerName)을
 * 함께 받아 (consumerName, eventId) / (consumerName, topic, partition, offset) 단위로 중복을 판정한다.
 * 감사 기록(payment_event_audit)은 감사 소비자 전용 결과 테이블이라 eventId 만으로 유일하다.
 */
public interface PaymentAuditInboxStore {

    Optional<StoredEventFingerprint> findAuditByEventId(UUID eventId);

    boolean insertInboxIfAbsent(
            String consumerName,
            PaymentAuditEvent event,
            String payloadHash,
            PaymentAuditRecordMetadata metadata,
            Instant processedAt
    );

    Optional<StoredEventFingerprint> findInboxByEventId(String consumerName, UUID eventId);

    Optional<StoredEventFingerprint> findInboxByRecord(String consumerName, String topic, int partition, long offset);

    void insertAudit(PaymentAuditEvent event, String payloadHash, Instant recordedAt);
}
