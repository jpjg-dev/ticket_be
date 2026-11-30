package com.jipi.ticket_ledger.support;

import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.TestExecutionListeners;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * JVM 당 한 번만 띄우는 싱글턴 Postgres 컨테이너.
 * <p>
 * {@code @Testcontainers/@Container} 를 쓰지 않는다 — 그 수명주기는 테스트 클래스마다 컨테이너를 내렸다 새 포트로 다시 띄워,
 * 캐시된 Spring 컨텍스트가 죽은 포트를 가리키게 만들었다. 여기선 static 초기화로 한 번 띄우고 JVM 종료 시 Ryuk 가 정리한다.
 * 실행 간 재사용(reuse)은 하지 않으므로 매 실행은 새 컨테이너로 시작한다.
 * <p>
 * 클래스 간 격리는 {@link TestDatabaseResetListener} 가 맡는다(클래스 시작마다 "막 띄운 DB + 시드" 상태로 되돌림).
 */
@TestExecutionListeners(
        listeners = TestDatabaseResetListener.class,
        mergeMode = TestExecutionListeners.MergeMode.MERGE_WITH_DEFAULTS
)
public abstract class PostgresTestContainerSupport {

    @ServiceConnection
    protected static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:18-alpine")
                    // 컨텍스트 캐시로 여러 컨텍스트의 Hikari 풀이 동시에 살아 있으므로 기본 100 연결로는 부족하다.
                    .withCommand("postgres", "-c", "max_connections=500");

    static {
        POSTGRES.start();
    }
}
