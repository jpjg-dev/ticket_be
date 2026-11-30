package com.jipi.ticket_ledger.support;

import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.kafka.KafkaContainer;

/**
 * JVM 당 한 번만 띄우는 싱글턴 Kafka 컨테이너(Postgres 싱글턴 포함).
 * 브로커가 클래스 간에 공유되므로, 이 클래스를 쓰는 테스트는 토픽·컨슈머 그룹 이름을 클래스마다 고유하게 둬
 * 앞선 클래스가 남긴 레코드를 읽지 않게 한다.
 */
public abstract class KafkaPostgresTestContainerSupport extends PostgresTestContainerSupport {

    @ServiceConnection
    protected static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.9.2");

    static {
        KAFKA.start();
    }
}
