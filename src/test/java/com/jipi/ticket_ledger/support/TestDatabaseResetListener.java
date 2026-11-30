package com.jipi.ticket_ledger.support;

import com.jipi.ticket_ledger.global.config.DataInitializer;
import org.flywaydb.core.api.MigrationVersion;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.context.ApplicationContext;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.support.AbstractTestExecutionListener;

import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * 싱글턴 컨테이너를 클래스 간에 공유하면서도 각 테스트 클래스가 "막 띄운 DB" 에서 시작하도록 되돌린다.
 * <p>
 * 이전에는 클래스마다 컨테이너가 재기동돼 DB 가 새것이었고, 컨텍스트 시작 시 {@link DataInitializer} 가 데모 데이터를 넣었다.
 * 이제 컨테이너와 컨텍스트가 공유·캐시되므로, 클래스 시작(beforeTestClass)마다 같은 상태를 재현한다:
 * <ol>
 *   <li>flyway_schema_history 를 뺀 public 테이블 전부 TRUNCATE ... RESTART IDENTITY CASCADE</li>
 *   <li>마이그레이션이 넣는 기준 데이터 복원 — {@code db/migration/V*__seed_*.sql} 을 그대로 다시 실행(SQL 중복 없음)</li>
 *   <li>컨텍스트에 {@link DataInitializer} 가 있으면 다시 실행(빈 DB 이므로 데모 데이터를 새로 넣음)</li>
 *   <li>Redis 싱글턴이 떠 있으면 FLUSHALL</li>
 * </ol>
 * 컨텍스트를 먼저 로드(Flyway 마이그레이션 포함)한 뒤 되돌리므로 첫 클래스에서도 테이블이 존재한다.
 */
public class TestDatabaseResetListener extends AbstractTestExecutionListener {

    // 기준 데이터 마이그레이션(버전 순). 실제 마이그레이션 파일을 다시 실행해 시드 SQL 을 테스트에 복제하지 않는다.
    private static final List<Resource> SEED_MIGRATIONS = loadSeedMigrations();

    @Override
    public void beforeTestClass(TestContext testContext) throws Exception {
        ApplicationContext context = testContext.getApplicationContext();
        resetDatabase();
        context.getBeansOfType(DataInitializer.class).values()
                .forEach(initializer -> initializer.run(new DefaultApplicationArguments()));
        flushRedisIfRunning(testContext.getTestClass());
    }

    private void resetDatabase() throws SQLException {
        var postgres = PostgresTestContainerSupport.POSTGRES;
        try (Connection connection = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement statement = connection.createStatement()) {
            List<String> tables = new ArrayList<>();
            try (ResultSet rs = statement.executeQuery(
                    "SELECT tablename FROM pg_tables WHERE schemaname = 'public' AND tablename <> 'flyway_schema_history'")) {
                while (rs.next()) {
                    tables.add("\"" + rs.getString(1) + "\"");
                }
            }
            if (tables.isEmpty()) {
                return;
            }
            statement.execute("TRUNCATE TABLE " + String.join(", ", tables) + " RESTART IDENTITY CASCADE");
            for (Resource seed : SEED_MIGRATIONS) {
                ScriptUtils.executeSqlScript(connection, seed);
            }
        }
    }

    private static List<Resource> loadSeedMigrations() {
        try {
            Resource[] resources = new PathMatchingResourcePatternResolver()
                    .getResources("classpath:db/migration/V*__seed_*.sql");
            if (resources.length == 0) {
                // 조용히 건너뛰면 기준 데이터 없는 DB 에서 테스트가 돌아 엉뚱한 곳에서 실패한다.
                throw new IllegalStateException("기준 데이터 마이그레이션(db/migration/V*__seed_*.sql)을 찾지 못했다");
            }
            return Arrays.stream(resources)
                    .sorted(Comparator.comparing(TestDatabaseResetListener::version))
                    .toList();
        } catch (IOException e) {
            throw new IllegalStateException("기준 데이터 마이그레이션을 읽지 못했다", e);
        }
    }

    // Flyway 와 같은 규칙으로 버전 정렬(V2 < V10, V2.1 등 점 버전 포함).
    private static MigrationVersion version(Resource resource) {
        String name = resource.getFilename();
        return MigrationVersion.fromVersion(name.substring(1, name.indexOf("__")));
    }

    private void flushRedisIfRunning(Class<?> testClass) throws Exception {
        if (!RedisTestContainerSupport.class.isAssignableFrom(testClass)) {
            return;
        }
        // Redis 하위 클래스일 때만 참조하므로 여기서 Redis 컨테이너를 새로 띄우지 않는다(이미 static 초기화로 떠 있음).
        var result = RedisTestContainerSupport.REDIS.execInContainer("redis-cli", "FLUSHALL");
        if (result.getExitCode() != 0) {
            throw new IllegalStateException("Redis FLUSHALL 실패: " + result.getStderr());
        }
    }
}
