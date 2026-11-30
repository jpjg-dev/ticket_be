package com.jipi.ticket_ledger.paymentaudit.infrastructure.kafka;

import com.jipi.ticket_ledger.paymentaudit.application.PaymentAuditInboxTransactionService;
import com.jipi.ticket_ledger.paymentaudit.application.model.PaymentAuditConsumeResult;
import com.jipi.ticket_ledger.support.KafkaPostgresTestContainerSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest(properties = {
        "app.scheduling.enabled=false",
        "payment.outbox.relay.enabled=true",
        "payment.audit.consumer.enabled=true",
        "payment.audit.consumer.group-id=ticketledger-payment-audit-db-retry-test",
        "payment.audit.consumer.database-retry-delay=100ms",
        // 싱글턴 Kafka 공유: 토픽·DLT 를 클래스 전용으로 둬 다른 클래스 레코드를 읽지 않게 한다.
        "payment.outbox.relay.topic=" + PaymentAuditKafkaDatabaseRetryIntegrationTest.TOPIC,
        "payment.audit.consumer.topic=" + PaymentAuditKafkaDatabaseRetryIntegrationTest.TOPIC,
        "payment.audit.consumer.dlt-topic=it-audit-db-retry-dlt"
})
// relay·consumer 가 켜진 컨텍스트를 캐시에 남기면 다른 클래스 실행 중에도 계속 돌므로 클래스 종료 시 닫는다.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PaymentAuditKafkaDatabaseRetryIntegrationTest extends KafkaPostgresTestContainerSupport {

    static final String TOPIC = "it-audit-db-retry-payment-events";

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @MockitoBean
    private PaymentAuditInboxTransactionService transactionService;

    @Test
    void databaseFailureDoesNotCommitOffsetAndRecordIsRedelivered() throws Exception {
        UUID eventId = UUID.randomUUID();
        String payload = payload(eventId);
        when(transactionService.consume(eq("1"), eq(payload), any()))
                .thenThrow(new DataAccessResourceFailureException("database unavailable"))
                .thenReturn(PaymentAuditConsumeResult.processed("PaymentApproved"));

        kafkaTemplate.send(TOPIC, "1", payload).get(10, TimeUnit.SECONDS);

        verify(transactionService, timeout(15000).times(2))
                .consume(eq("1"), eq(payload), any());
    }

    private String payload(UUID eventId) {
        return """
                {"eventId":"%s","eventType":"PaymentApproved","eventVersion":1,"paymentId":1,"orderId":"order-1","reservationGroupId":2,"userId":3,"totalAmount":11000,"currency":"KRW","occurredAt":"2026-08-25T00:00:00Z","source":"NORMAL"}
                """.formatted(eventId);
    }
}
