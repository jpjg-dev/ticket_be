package com.jipi.ticket_ledger.support;

import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.containers.GenericContainer;

/**
 * JVM 당 한 번만 띄우는 싱글턴 Redis 컨테이너(Postgres 싱글턴 포함).
 * 클래스 시작마다 {@link TestDatabaseResetListener} 가 FLUSHALL 로 비운다.
 */
public abstract class RedisTestContainerSupport extends PostgresTestContainerSupport {

    @ServiceConnection(name = "redis")
    protected static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.4-alpine")
            .withExposedPorts(6379);

    static {
        REDIS.start();
    }
}
