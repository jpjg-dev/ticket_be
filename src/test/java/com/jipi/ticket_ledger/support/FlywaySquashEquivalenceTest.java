package com.jipi.ticket_ledger.support;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Flyway 이력 통합(squash) 동등성 검증(기본 실행 제외).
 * <p>
 * <b>통합 시점(2026-11-30) 1회 검증용이다. V3 이후 마이그레이션을 추가한 뒤에는 실행하지 않는다</b> — 새 세트에만 있는
 * 변경 때문에 영구히 실패한다. CI 대상도 아니다(git archive 로 통합 전 커밋의 마이그레이션을 꺼내야 하고,
 * FLYWAY_LEGACY_LOCATION 이 없으면 건너뛴다). 통과 결과는 docs/private/history/flyway-squash-equivalence-2026-11-30/ 에 있다.
 * 클래스는 검증 방법의 기록으로 남긴다.
 * <p>
 * 통합 전 마이그레이션 체인(legacy)과 현재 {@code classpath:db/migration} 을 같은 Postgres 컨테이너의 서로 다른 DB 에
 * 각각 적용한 뒤, 최종 스키마와 마이그레이션이 넣은 데이터를 카탈로그 기준으로 비교한다(flyway_schema_history 제외).
 * <ul>
 *   <li>컬럼: 테이블·이름·타입·길이·NULL 여부·기본값·identity (물리 순서 ordinal 은 비교하지 않음 — 새 V1 은 읽기 좋게 재배열)</li>
 *   <li>제약: 이름·종류·정의(pg_get_constraintdef) — PK/UNIQUE/FK/CHECK</li>
 *   <li>인덱스: 이름·정의(pg_indexes.indexdef) — 부분 인덱스 조건 포함</li>
 *   <li>시퀀스·뷰·함수·트리거 존재</li>
 *   <li>데이터: 테이블별 행(시각 컬럼 제외, 마이그레이션 실행 시각에 따라 달라지므로)</li>
 * </ul>
 * 실행: {@code scripts/verify-flyway-squash.ps1} (legacy 마이그레이션을 git 에서 꺼내 FLYWAY_LEGACY_LOCATION 으로 넘긴다).
 * 결과: {@code build/reports/flyway-squash/} 에 양쪽 카탈로그 덤프와 diff.
 */
@EnabledIfEnvironmentVariable(named = "FLYWAY_LEGACY_LOCATION", matches = ".+")
class FlywaySquashEquivalenceTest extends PostgresTestContainerSupport {

    private static final Path REPORT_DIR = Path.of("build", "reports", "flyway-squash");

    @Test
    void squashedMigrationsProduceSameSchemaAndData() throws IOException {
        String legacyLocation = "filesystem:" + Path.of(System.getenv("FLYWAY_LEGACY_LOCATION")).toAbsolutePath();

        JdbcTemplate admin = jdbc("test");
        admin.execute("DROP DATABASE IF EXISTS squash_legacy");
        admin.execute("DROP DATABASE IF EXISTS squash_current");
        admin.execute("CREATE DATABASE squash_legacy");
        admin.execute("CREATE DATABASE squash_current");

        migrate("squash_legacy", legacyLocation);
        migrate("squash_current", "classpath:db/migration");

        String legacy = describe(jdbc("squash_legacy"));
        String current = describe(jdbc("squash_current"));

        Files.createDirectories(REPORT_DIR);
        Files.writeString(REPORT_DIR.resolve("legacy-catalog.txt"), legacy);
        Files.writeString(REPORT_DIR.resolve("current-catalog.txt"), current);
        Files.writeString(REPORT_DIR.resolve("diff.txt"), diff(legacy, current));
        Files.writeString(REPORT_DIR.resolve("legacy-schema.sql"), pgDump("squash_legacy"));
        Files.writeString(REPORT_DIR.resolve("current-schema.sql"), pgDump("squash_current"));

        assertEquals(legacy, current, "스키마/데이터가 다르다. build/reports/flyway-squash/diff.txt 참고");
    }

    private void migrate(String database, String location) {
        Flyway.configure()
                .dataSource(url(database), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations(location)
                .load()
                .migrate();
    }

    private String describe(JdbcTemplate jdbc) {
        StringBuilder out = new StringBuilder();
        section(out, "tables", jdbc.queryForList("""
                SELECT table_name FROM information_schema.tables
                 WHERE table_schema = 'public' AND table_name <> 'flyway_schema_history'
                 ORDER BY 1""", String.class));
        section(out, "columns", jdbc.query("""
                SELECT table_name, column_name, data_type, character_maximum_length, numeric_precision,
                       is_nullable, column_default, is_identity, identity_generation
                  FROM information_schema.columns
                 WHERE table_schema = 'public' AND table_name <> 'flyway_schema_history'
                 ORDER BY table_name, column_name""",
                (rs, i) -> String.join(" | ", rs.getString(1), rs.getString(2), rs.getString(3),
                        String.valueOf(rs.getObject(4)), String.valueOf(rs.getObject(5)), rs.getString(6),
                        String.valueOf(rs.getString(7)), rs.getString(8), String.valueOf(rs.getString(9)))));
        section(out, "constraints", jdbc.query("""
                SELECT conrelid::regclass::text, conname, contype, pg_get_constraintdef(oid)
                  FROM pg_constraint
                 WHERE connamespace = 'public'::regnamespace
                   AND conrelid::regclass::text <> 'flyway_schema_history'
                 ORDER BY 1, 2""",
                (rs, i) -> String.join(" | ", rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4))));
        section(out, "indexes", jdbc.query("""
                SELECT tablename, indexname, indexdef FROM pg_indexes
                 WHERE schemaname = 'public' AND tablename <> 'flyway_schema_history'
                 ORDER BY 1, 2""",
                (rs, i) -> String.join(" | ", rs.getString(1), rs.getString(2), rs.getString(3))));
        section(out, "sequences", jdbc.query("""
                SELECT sequencename, data_type::text, start_value, increment_by FROM pg_sequences
                 WHERE schemaname = 'public' ORDER BY 1""",
                (rs, i) -> String.join(" | ", rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4))));
        section(out, "views/functions/triggers", jdbc.queryForList("""
                SELECT 'view ' || table_name FROM information_schema.views WHERE table_schema = 'public'
                UNION ALL SELECT 'function ' || routine_name FROM information_schema.routines WHERE routine_schema = 'public'
                UNION ALL SELECT 'trigger ' || trigger_name FROM information_schema.triggers WHERE trigger_schema = 'public'
                ORDER BY 1""", String.class));

        List<String> data = new ArrayList<>();
        for (String table : jdbc.queryForList("""
                SELECT table_name FROM information_schema.tables
                 WHERE table_schema = 'public' AND table_type = 'BASE TABLE' AND table_name <> 'flyway_schema_history'
                 ORDER BY 1""", String.class)) {
            List<String> columns = jdbc.queryForList("""
                    SELECT column_name FROM information_schema.columns
                     WHERE table_schema = 'public' AND table_name = ?
                       AND data_type NOT LIKE 'timestamp%' AND data_type <> 'date'
                     ORDER BY column_name""", String.class, table);
            String select = columns.stream().map(c -> "\"" + c + "\"").collect(Collectors.joining(", "));
            List<String> rows = jdbc.queryForList(
                    "SELECT row_to_json(t)::text FROM (SELECT " + select + " FROM \"" + table + "\" ORDER BY 1) t",
                    String.class);
            data.add(table + " rows=" + rows.size() + (rows.isEmpty() ? "" : " " + rows));
        }
        section(out, "data (timestamp columns excluded)", data);
        return out.toString();
    }

    private static void section(StringBuilder out, String title, List<String> lines) {
        out.append("## ").append(title).append('\n');
        lines.forEach(line -> out.append(line).append('\n'));
        out.append('\n');
    }

    private static String diff(String legacy, String current) {
        List<String> a = legacy.lines().toList();
        List<String> b = current.lines().toList();
        StringBuilder out = new StringBuilder();
        a.stream().filter(line -> !b.contains(line)).forEach(line -> out.append("- ").append(line).append('\n'));
        b.stream().filter(line -> !a.contains(line)).forEach(line -> out.append("+ ").append(line).append('\n'));
        return out.isEmpty() ? "(no differences)\n" : out.toString();
    }

    private String pgDump(String database) {
        try {
            var result = POSTGRES.execInContainer("pg_dump", "-U", POSTGRES.getUsername(), "-d", database,
                    "--schema-only", "--no-owner", "--no-privileges", "--exclude-table=flyway_schema_history");
            return result.getStdout();
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static JdbcTemplate jdbc(String database) {
        return new JdbcTemplate(new DriverManagerDataSource(url(database), POSTGRES.getUsername(), POSTGRES.getPassword()));
    }

    private static String url(String database) {
        return POSTGRES.getJdbcUrl().replaceFirst("/[^/?]+(\\?|$)", "/" + database + "$1");
    }
}
