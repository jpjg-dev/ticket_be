package com.jipi.ticket_ledger.reservation;

import com.jipi.ticket_ledger.reservation.domain.ReservationGroupStatus;
import com.jipi.ticket_ledger.support.PostgresTestContainerSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V5 예약 조회 인덱스(#82) 회귀 테스트. 인덱스가 빠지거나 정의가 바뀌면 실패한다.
 * 실행 계획(EXPLAIN)은 검증하지 않는다 — 테스트 데이터가 적어 플래너가 Seq Scan 을 고를 수 있다. 근거 실측은 이슈 #82.
 */
@SpringBootTest
class ReservationLookupIndexMigrationTest extends PostgresTestContainerSupport {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("V5: 그룹별 예약·사용자별 그룹·PENDING 만료 부분 인덱스가 정의대로 존재한다")
    void reservationLookupIndexesExist() {
        Map<String, String> indexes = jdbcTemplate.queryForList("""
                        SELECT indexname, indexdef FROM pg_indexes
                         WHERE schemaname = 'public'
                           AND indexname IN ('idx_reservations_reservation_group_id',
                                             'idx_reservation_groups_user_id',
                                             'idx_reservation_groups_pending_expires')
                        """)
                .stream()
                .collect(Collectors.toMap(row -> (String) row.get("indexname"), row -> (String) row.get("indexdef")));

        assertEquals(3, indexes.size(), indexes.toString());
        String byGroup = indexes.get("idx_reservations_reservation_group_id");
        assertTrue(byGroup.endsWith("ON public.reservations USING btree (reservation_group_id)"), byGroup);
        String byUser = indexes.get("idx_reservation_groups_user_id");
        assertTrue(byUser.endsWith("ON public.reservation_groups USING btree (user_id)"), byUser);
        // 부분 인덱스 조건의 리터럴이 enum 저장값(@Enumerated STRING)과 같아야 만료 후보 쿼리(JPQL 상수 → SQL 리터럴)가
        // 이 인덱스를 쓸 수 있다. 조건 뒤에 다른 절이 붙어도 실패하도록 정의 끝까지 고정한다.
        String pending = indexes.get("idx_reservation_groups_pending_expires");
        assertTrue(pending.endsWith("ON public.reservation_groups USING btree (expires_at, id) WHERE ((status)::text = '"
                + ReservationGroupStatus.PENDING.name() + "'::text)"), pending);
    }
}
