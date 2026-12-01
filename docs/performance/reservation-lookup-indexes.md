# 예약 조회 인덱스 (#82, V5)

`V5__add_reservation_lookup_indexes.sql`로 예약 조회 경로에 인덱스 3개를 추가했습니다. 실측 원본은 이슈 #82 댓글에 있습니다.

## 실측 (2026-12-01, PostgreSQL 18, 예약 100만·그룹 50만·사용자 10만, warm)

| 쿼리 | 인덱스 없음 | 인덱스 추가 |
| --- | --- | --- |
| 그룹의 예약 조회 `findByReservationGroupIdWithSeat` (결제 ready/confirm/cancel·만료) | Parallel Seq Scan 25.6ms (100만 행 스캔) | Index Scan 0.036ms |
| 만료 스케줄러 `findExpiredPendingIdsExcluding` | Parallel Seq Scan 17.2ms | 부분 인덱스 Index Only Scan 0.10ms |
| 마이페이지 `findByReservationGroupUserId…` | Hash Join + Seq Scan ×2 61ms | Index Scan ×2 0.069ms |

인덱스 크기: `reservations(reservation_group_id)` 19MB, `reservation_groups(user_id)` 5.7MB, 부분 인덱스 `reservation_groups(expires_at, id) WHERE status = 'PENDING'` 16kB.

## 판단

- **추가:**
  - `reservations(reservation_group_id)`
  - `reservation_groups(user_id)`
  - `reservation_groups(expires_at, id) WHERE status = 'PENDING'`
- **부분 인덱스 조건:** `'PENDING'`은 `ReservationGroupStatus.PENDING`의 STRING 저장값입니다. 만료 후보 JPQL도 상수 비교라 SQL에 같은 리터럴로 들어가 인덱스 조건과 맞습니다. `PENDING`은 잠깐 머무는 상태라 인덱스가 작게 유지됩니다.
- **제외:**
  - `reservations(seat_id)` — seat_id로 조회하는 쿼리가 없습니다(가용성은 `seats.status`).
  - `refresh_tokens(user_id)` — 조회는 `jti` UNIQUE 인덱스로 처리됩니다. 사용자별 일괄 revoke(#83)를 넣을 때 다시 판단합니다.
- 운영 DB는 새로 만들 예정이라 `CREATE INDEX CONCURRENTLY`는 쓰지 않았습니다.
- **회귀 테스트:** `ReservationLookupIndexMigrationTest`가 세 인덱스의 존재와 정의(부분 인덱스 리터럴 = enum 저장값)를 확인합니다. 실행 계획(EXPLAIN)은 테스트 데이터가 적어 플래너가 Seq Scan을 고를 수 있으므로 검증하지 않습니다.
