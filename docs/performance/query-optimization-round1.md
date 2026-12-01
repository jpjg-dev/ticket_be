# 쿼리·연결 최적화 1차 (P1~P4, 2026-12-01)

모든 수치는 Testcontainers Postgres 18(로컬 Docker)에서 쟀습니다. SQL 수는 Hibernate Statistics `prepareStatementCount`이고, 기존 `OsivDisabledReadApiRegressionTest.performWithSqlLimit`·`PaymentReservationLoadingQueryCountTest` 방식을 따랐습니다.

| 항목 | 변경 | 전 | 후 | 회귀 테스트 |
| --- | --- | --- | --- | --- |
| P1 OSIV | `spring.jpa.open-in-view: false` | 좌석 조회 커넥션이 응답 본문 작성 뒤까지 유지(7.0ms) | 컨트롤러 종료 전 반환(3.6ms) | `OsivDisabledReadApiRegressionTest`(yaml 설정 검증), `PaymentServiceIntegrationTest.confirmTx2*`, 수치는 `SeatConnectionLifetimeProbeTest` 출력 |
| P2 예약 생성 | 좌석 조회에 회차·공연 `join fetch`, 사용자 `getReferenceById` | SQL 9 (좌석 2개) | SQL 6 | `ReservationCreationQueryCountTest` (상한 6) |
| P3 마이페이지 | `existsById` 제거 | SQL 4 (인증 조회 포함) | SQL 3 | `OsivDisabledReadApiRegressionTest` (상한 4→3) |
| P4 Outbox 백로그 | 집계에 `WHERE status IN ('PENDING','HOLD_MANUAL')` | 17.7ms, 병렬 Seq Scan, 버퍼 3,279 | 0.20ms, 기존 인덱스 Bitmap, 버퍼 105 | `OutboxBacklogQueryPlanProbeTest`(재현용, 기본 실행 제외) |

## P1 OSIV 끄기 — 정합성 근거

OSIV가 켜져 있으면 HTTP 요청 전체가 한 영속성 컨텍스트를 공유합니다. 결제 승인은 `tx1(READY→CONFIRMING)` → 락 밖 PG 호출 → `tx2(FOR UPDATE 재조회 후 APPROVED)`로 나뉘는데, tx2의 `findByOrderIdForUpdate`가 tx1에서 이미 관리 중인 엔티티를 그대로 돌려줍니다(1차 캐시). `SELECT ... FOR UPDATE`는 나가지만 엔티티 상태를 다시 읽지 않습니다.

- **재현(OSIV 켬):** PG 호출 도중 다른 트랜잭션이 결제를 `CONFIRM_REVIEW`로 바꿨는데, tx2는 낡은 `CONFIRMING`을 보고 `APPROVED`로 덮어썼습니다(`confirmTx2ReadsStaleEntityWithOsiv`). 보정·관리자 경로와 경합하면 결제 상태가 틀어지는 버그 근거입니다. 취소(tx1 `CANCELING` → PG → tx2)도 같은 구조입니다.
- **OSIV 끔:** tx2가 바뀐 상태를 보고 "승인 진행 중인 결제만 확정할 수 있습니다"로 거절해 `CONFIRM_REVIEW`가 유지됩니다(`confirmTx2SeesConcurrentChangeWithoutOsiv`).
- 끈 뒤 전체 테스트에서 `LazyInitializationException`은 없었습니다. 엔티티는 서비스 트랜잭션 밖으로 내보내지 않습니다.
- 부하에서 커넥션 점유 차이(PG 지연 0/500ms × OSIV on/off)는 [OSIV on/off 커넥션 점유 E2E 비교](osiv-connection-hold-comparison.md)에 있습니다.

## P2 예약 생성

- 변경 전 SQL 9: 사용자 SELECT 1, 좌석 1, 회차·공연 지연 로딩 2(예매 오픈·회차 시작 검증), 그룹·예약 INSERT 3, 좌석 UPDATE 2.
- 좌석 조회(낙관적 경로)에 `join fetch s.schedule sc join fetch sc.event`를 넣어 지연 로딩 2회를 없앴습니다.
- 사용자는 인증 필터(`JwtAuthenticationFilter`)가 존재·ACTIVE를 이미 확인하므로 `getReferenceById`로 SELECT를 없앴습니다. main에는 사용자 삭제 경로가 없습니다. 서비스를 직접 없는 사용자로 부르면 404 대신 FK 위반(`DataIntegrityViolationException`)으로 실패하고 좌석 선점은 롤백됩니다(테스트로 확인).
- 비관적 락 폴백(`findAllByIdInForUpdate`)은 바꾸지 않았습니다. `FOR UPDATE`에 join fetch를 붙이면 PostgreSQL이 join된 회차·공연 행까지 잠급니다.

## P3 마이페이지

본인(principal)은 인증 필터가 존재를 확인하므로 `existsById`는 중복입니다. 소유자 비교(불일치 403)는 그대로 맨 앞에 있습니다.

## P4 Outbox 백로그 집계

- 모든 집계가 `PENDING`/`HOLD_MANUAL`로 `FILTER`되므로 `WHERE`를 붙여도 값이 같습니다. 측정에서 pending 100·hold_manual 5·active_lease 0이 전후 동일했습니다.
- PUBLISHED 19.99만 건 + 미발행 105건 분포에서 기존 인덱스(`idx_payment_outbox_unresolved_order`, `idx_payment_outbox_claimable`)를 써서, 새 인덱스(V6)는 추가하지 않았습니다.
