package com.jipi.ticket_ledger.paymentaudit.application;

import com.jipi.ticket_ledger.paymentaudit.application.model.PaymentAuditConsumeResult;
import com.jipi.ticket_ledger.paymentaudit.application.model.PaymentAuditEvent;
import com.jipi.ticket_ledger.paymentaudit.application.model.PaymentAuditRecordMetadata;
import com.jipi.ticket_ledger.paymentaudit.application.model.StoredEventFingerprint;
import com.jipi.ticket_ledger.paymentaudit.application.port.out.PaymentAuditInboxStore;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class PaymentAuditInboxTransactionService {

    /**
     * 이 소비자(결제 감사)의 Inbox 이름. Inbox 중복 판정은 (소비자 이름, eventId) 단위라 다른 소비자와 섞이지 않는다.
     * Kafka group id(배포 설정)와 일부러 분리했다 — group id 를 바꿔 offset 을 다시 읽어도 이미 처리한 이벤트는 건너뛴다.
     * V4 마이그레이션이 기존 Inbox 행을 이 값으로 채웠으므로 바꾸지 않는다.
     */
    public static final String CONSUMER_NAME = "payment-audit";

    private final PaymentAuditInboxStore paymentAuditInboxStore;
    private final PaymentAuditEventCodec paymentAuditEventCodec;
    private final PaymentAuditInboxProperties properties;
    private final Clock clock;

    @Transactional
    public PaymentAuditConsumeResult consume(
            String messageKey,
            String payload,
            PaymentAuditRecordMetadata metadata
    ) {
        PaymentAuditEventCodec.DecodedPaymentAuditEvent decoded = paymentAuditEventCodec.decode(payload);
        PaymentAuditEvent event = decoded.event();
        PaymentAuditEventValidator.validate(properties.topic(), messageKey, metadata.topic(), event);
        String payloadHash = decoded.payloadHash();
        Instant processedAt = clock.instant();

        Optional<StoredEventFingerprint> existingAudit =
                paymentAuditInboxStore.findAuditByEventId(event.eventId());
        if (existingAudit.isPresent()) {
            verifySamePayload(event.eventId().toString(), payloadHash, existingAudit.get());
            ensureInbox(event, payloadHash, metadata, processedAt);
            return PaymentAuditConsumeResult.duplicate(event.eventType());
        }

        if (!paymentAuditInboxStore.insertInboxIfAbsent(CONSUMER_NAME, event, payloadHash, metadata, processedAt)) {
            verifyExistingInbox(event, payloadHash, metadata);
            return PaymentAuditConsumeResult.duplicate(event.eventType());
        }

        paymentAuditInboxStore.insertAudit(event, payloadHash, processedAt);
        return PaymentAuditConsumeResult.processed(event.eventType());
    }

    private void ensureInbox(
            PaymentAuditEvent event,
            String payloadHash,
            PaymentAuditRecordMetadata metadata,
            Instant processedAt
    ) {
        if (!paymentAuditInboxStore.insertInboxIfAbsent(CONSUMER_NAME, event, payloadHash, metadata, processedAt)) {
            verifyExistingInbox(event, payloadHash, metadata);
        }
    }

    private void verifyExistingInbox(
            PaymentAuditEvent event,
            String payloadHash,
            PaymentAuditRecordMetadata metadata
    ) {
        Optional<StoredEventFingerprint> byEventId =
                paymentAuditInboxStore.findInboxByEventId(CONSUMER_NAME, event.eventId());
        if (byEventId.isPresent()) {
            verifySamePayload(event.eventId().toString(), payloadHash, byEventId.get());
            return;
        }

        StoredEventFingerprint byRecord = paymentAuditInboxStore.findInboxByRecord(
                        CONSUMER_NAME,
                        metadata.topic(),
                        metadata.partition(),
                        metadata.offset()
                )
                .orElseThrow(() -> new PaymentInboxPayloadConflictException(
                        "Inbox unique conflict가 발생했지만 기존 레코드를 찾을 수 없습니다."
                ));
        if (!event.eventId().equals(byRecord.eventId())) {
            throw new PaymentInboxPayloadConflictException(
                    "같은 Kafka record 위치에 다른 eventId가 저장되어 있습니다."
            );
        }
        verifySamePayload(event.eventId().toString(), payloadHash, byRecord);
    }

    private void verifySamePayload(
            String eventId,
            String payloadHash,
            StoredEventFingerprint existing
    ) {
        if (!payloadHash.equals(existing.payloadHash())) {
            throw new PaymentInboxPayloadConflictException(
                    "같은 eventId에 서로 다른 payload가 전달되었습니다. eventId=" + eventId
            );
        }
    }
}
