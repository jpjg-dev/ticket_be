# 테스트 검증 체크리스트

## 문서 목적

이 문서는 TicketLedger 백엔드에서 구현한 상태 전이, 동시성, 인증, 조회 최적화가 어떤 테스트로 검증됐는지 정리합니다.

포트폴리오 관점에서는 테스트 개수보다 **어떤 장애 가능성을 테스트로 막았는지**가 중요하므로, 핵심 검증 범위와 체크리스트를 함께 남깁니다.

## 검증 범위 요약

| 영역 | 검증한 문제 |
| --- | --- |
| 예약 생성 | 좌석 선점, 다중 좌석 원자성, 예매 오픈 전 차단 |
| 좌석 동시성 | Redis 선행 락, `Seat.version` 충돌 검출, Redis 장애 시 `503`(DB fallback 없음, #95) |
| 예약 만료 | `PENDING -> EXPIRED`, `HELD -> AVAILABLE`, `READY -> FAILED`, `CONFIRMING`/`CONFIRM_REVIEW` 그룹 제외 |
| 결제 승인 | `CONFIRMING` 마커, 중복 결제 방어, 금액 검증, PG 응답 검증, 상태 확정 |
| 결제 취소 | 승인 결제만 취소, 좌석 복구, 중복 취소 방어 |
| 조회 | 공연 캐시, 좌석 조회는 만료를 처리하지 않음(스케줄러 전담) |
| 사용자 | 현재 사용자 조회, 본인 마이페이지 접근 제어 |
| 인증 | Refresh Token 조건부 재발급과 동시성 방어 |
| 대기열 | Redis ZSET 순번, SSE 연결, 입장 토큰, 장애 fail-closed, AOF 연속성 |
| 운영 제어 | Feature Flag 버전 충돌, OFF/ENFORCED 수동 전환(SHADOW 거부), 용량 불변식 |

<details>
<summary>ReservationService</summary>

### `createReservation()`

성공 케이스:

- [x] 정상적으로 예약 group이 생성됩니다.
- [x] 생성된 `ReservationGroup` 상태는 `PENDING`입니다.
- [x] 선택 좌석들의 `Seat` 상태는 `AVAILABLE -> HELD`로 전이됩니다.
- [x] group 안의 `Reservation` 상태는 `PENDING`입니다.
- [x] 환경 설정의 선점 유지 시간으로 `expiresAt`이 설정됩니다.
- [x] 하나의 group과 group 안의 `Reservation`은 동일한 `expiresAt`을 공유합니다.
- [x] 겹치는 좌석 묶음 동시 요청 시 하나의 group만 성공합니다.
- [x] Redis 좌석 락은 좌석 ID 순서로 획득하고 역순으로 해제합니다.
- [x] Redis 보호가 중간에 사라져도 `Seat.version` 충돌로 하나의 트랜잭션만 커밋됩니다.
- [x] 낙관적 락 충돌은 자동 재시도하지 않고 즉시 좌석 충돌로 반환합니다.
- [x] 일부 좌석 락 획득 후 Redis 장애가 발생하면 얻은 락을 해제하고 fail-closed 합니다.

실패 케이스:

- [x] 존재하지 않는 사용자면 `EntityNotFoundException`을 반환합니다.
- [x] 존재하지 않는 좌석이면 `EntityNotFoundException`을 반환합니다.
- [x] 예매 오픈 전 공연의 좌석이면 `IllegalStateException`을 반환합니다.
- [x] 좌석이 `AVAILABLE`이 아니면 `IllegalStateException`을 반환합니다.

</details>

<details>
<summary>ReservationExpirationService</summary>

성공 케이스:

- [x] 만료된 group 안의 pending `Reservation`은 `PENDING -> EXPIRED`로 전이됩니다.
- [x] 만료된 `ReservationGroup`은 `PENDING -> EXPIRED`로 전이됩니다.
- [x] 만료된 group 안의 좌석은 `HELD -> AVAILABLE`로 복구됩니다.
- [x] 만료된 group에 연결된 결제가 `READY`면 `FAILED`로 전이됩니다.
- [x] 만료 정리는 스케줄러 전체 만료 처리(`expireAll`)가 담당하고, 가장 오래 만료된 group부터 처리합니다.
- [x] `CONFIRMING` 결제 group은 만료 후보에서 제외되어, 가장 오래된 후보가 `CONFIRMING`이어도 다음 `READY` group이 같은 주기에 만료됩니다.
- [x] 좌석 조회는 만료 group을 정리하지 않습니다(PENDING/HELD/READY 유지).
- [x] 좌석 레이아웃(`/seat-layout`)은 캐시되어 두 번째 조회가 DB를 읽지 않고, 판매 상태를 담지 않습니다(`SeatLayoutAvailabilityIntegrationTest`).
- [x] 잔여석(`/seats`)은 선점(HELD)을 다음 조회에 바로 반영하고, 레이아웃 버전 증가는 레이아웃 캐시를 비워 새 버전으로 다시 읽습니다.
- [x] 전부 BOOKED면 `soldOut=true`, `availableSeatIds=[]`이고, 없는 회차는 두 API 모두 404입니다.
- [x] 전역 만료 배치의 각 group은 독립 트랜잭션으로 처리됩니다.

검증 포인트:

- [x] 만료 대상 group이 없으면 상태 변화가 없습니다.
- [x] 결제가 없거나 `READY`가 아니면 결제 상태는 변경하지 않습니다.
- [x] 만료 처리 반환값(`expiredCount`)이 실제 만료 처리 reservation 건수와 일치합니다.
- [x] `createReservation()`은 전체 만료 정리를 호출하지 않고 좌석 선점 생성만 담당합니다.
- [x] 중간 group의 만료가 실패해도 해당 트랜잭션만 롤백되고 이후 group은 계속 만료됩니다.

</details>

<details>
<summary>EventQueryService / SeatQueryService</summary>

### `getEvents()`

- [x] 같은 공연 목록 조회는 캐시되어 DB 조회를 반복하지 않습니다.

### `getEvent()`

- [x] 같은 공연 상세 조회는 캐시되어 DB 조회를 반복하지 않습니다.
- [x] Redis 회로가 OPEN이면 Redis 호출을 생략하고 인프라 예외로 끝내며, DB로 우회하지 않고 `503` + `Retry-After: 1`로 응답합니다(`RedisSeatLockManagerTest`, `SeatReservationCoordinatorTest`, `ReservationControllerTest`).
- [x] HALF_OPEN probe 성공 후 Redis 회로가 CLOSED로 복구됩니다.
- [x] Redis 캐시 읽기·쓰기 회로는 분리되어 한쪽 OPEN이 정상 연산을 차단하지 않습니다.

### `getSeats()`

- [x] 만료 정리를 호출하지 않고 상태 집계 후 좌석을 조회합니다.

</details>

<details>
<summary>PaymentService</summary>

### `readyPayment()`

성공 케이스:

- [x] group 안의 모든 `Reservation`이 `PENDING`이면 `Payment`가 `READY`로 생성됩니다.
- [x] `Payment.amount`는 그룹에 포함된 `Seat.price` 합계 기준으로 저장됩니다.
- [x] 그룹의 예약을 읽을 때 좌석을 함께 읽어, 좌석 수와 무관하게 쿼리 1회입니다(N+1 없음, 좌석 3개 기준 4회 → 1회).
- [x] `Payment.orderId`가 생성됩니다.
- [x] 동일 `reservationGroupId` 재요청 시 기존 `Payment`를 재사용합니다.
- [x] 동일 `reservationGroupId` 재요청 후에도 결제 row는 1건만 유지됩니다.

실패 케이스:

- [x] 존재하지 않는 `reservationGroupId`면 `EntityNotFoundException`을 반환합니다.
- [x] group 안에 `PENDING`이 아닌 `Reservation`이 있으면 `IllegalStateException`을 반환합니다.
- [x] `ReservationGroup`이 만료됐으면 `IllegalStateException`을 반환합니다.

### `confirmPayment()`

성공 케이스:

- [x] `orderId`로 `Payment`를 조회합니다.
- [x] `Payment` 상태가 `READY`일 때 `CONFIRMING`을 거쳐 승인됩니다.
- [x] group 안의 `Reservation` 상태가 모두 `PENDING`일 때 승인됩니다.
- [x] amount 검증 통과 시 승인됩니다.
- [x] 승인 성공 시 `Payment APPROVED / ReservationGroup CONFIRMED / Reservation CONFIRMED / Seat BOOKED`로 확정됩니다.
- [x] `paymentKey`, `method`, `pgStatus`가 저장됩니다.
- [x] PG confirm 응답을 받지 못해도 조회 결과가 `DONE`이면 승인 상태를 확정합니다.
- [x] 동일 `orderId` 동시 승인 요청은 같은 멱등키로 PG를 호출하고 내부 상태는 확정 상태로 수렴합니다.
- [x] 동일 `orderId` 동시 승인 요청 후에도 승인 결제 row는 1건만 유지됩니다.
- [x] 오래된 `CONFIRMING` 결제는 PG 조회 결과가 `DONE`이고 좌석이 `HELD`이면 승인 상태로 보정됩니다.
- [x] PG 조회 결과가 `IN_PROGRESS`이면 `CONFIRMING/PENDING/HELD`를 유지하고, 다음 조회가 `DONE`이면 `APPROVED/CONFIRMED/BOOKED`로 수렴합니다.
- [x] PG는 `DONE`이지만 좌석이 실제로 `HELD`가 아니면(방어 분기) 환불 후 실패 상태로 정리됩니다.
- [x] #88 보류 시간이 지났어도 `CONFIRMING` 진입 뒤 좌석이 `HELD`면 PG `DONE` + 금액·통화 일치 시 환불 없이 승인합니다(만료 보호·정상 승인·보정이 같은 판단).
- [x] #88 PG `DONE`이지만 금액·통화가 불일치하면 자동 환불 없이 `CONFIRM_REVIEW(PG_AMOUNT_MISMATCH)`로 격리하고 좌석 `HELD`를 유지합니다.
- [x] #88 보정과 재시도 승인이 겹쳐도 "PG 환불 + 내부 APPROVED" 조합이 생기지 않습니다.
- [x] 승인 회로가 OPEN이면 `READY`를 `CONFIRMING`으로 바꾸기 전에 `503`으로 거절합니다.
- [x] 승인 permit 획득 후 결과가 불명이면 `CONFIRMING`을 유지해 보정 대상으로 남깁니다.
- [x] PG 일반 4xx 거절은 Circuit Breaker 실패율에 포함하지 않습니다.
- [x] PG 조회 orderId 불일치·알 수 없는 상태면 `CONFIRM_REVIEW`로 격리하고 좌석 `HELD`를 유지하며, 다음 보정 주기에는 PG를 다시 조회하지 않습니다.

실패 케이스:

- [x] 존재하지 않는 `orderId`면 `EntityNotFoundException`을 반환합니다.
- [x] `Payment` 상태가 `READY`, `CONFIRMING`, `APPROVED` 처리 조건에 맞지 않으면 `IllegalStateException`을 반환합니다.
- [x] group 안의 `Reservation` 상태가 `PENDING`이 아니면 `IllegalStateException`을 반환합니다.
- [x] `ReservationGroup`이 만료됐으면 `IllegalStateException`을 반환합니다.
- [x] amount 불일치면 `IllegalStateException`을 반환합니다.
- [x] PG 승인 응답 금액/통화 불일치면 `IllegalStateException`을 반환합니다.
- [x] PG 승인 응답 결제키/orderId/status 불일치면 `IllegalStateException`을 반환합니다.

### `resolve()` (관리자 수동 확인 종결)

- [x] `CONFIRM_REVIEW` → `Payment FAILED / ReservationGroup EXPIRED / Reservation EXPIRED / Seat AVAILABLE`, Outbox 이벤트 없음.
- [x] `CANCEL_REVIEW` → `Payment CANCELED / ReservationGroup CANCELED / Reservation CANCELED / Seat AVAILABLE` + `PaymentCanceled(source=MANUAL)`.
- [x] 재호출(이미 처리됨)은 `409`이고 감사 행은 1건만 남습니다.
- [x] 결제가 없으면 `404`, 사유 누락/200자 초과는 `400`, 관리자가 아니면 `403`입니다.
- [x] PG를 호출하지 않습니다.
- [x] 목록은 REVIEW 두 상태만 진입 시각(`confirming_at`/`canceling_at`) 오름차순으로 반환합니다.

### `cancelPayment()`

- [x] `APPROVED` 결제만 `CANCELING`으로 전이할 수 있습니다.
- [x] PG 취소 성공 후 `Payment CANCELED / ReservationGroup CANCELED / Reservation CANCELED / Seat AVAILABLE`로 전이됩니다.
- [x] PG cancel 응답을 받지 못해도 조회 결과가 `CANCELED`면 취소 상태를 확정합니다.
- [x] PG cancel 실패 후 조회 결과가 아직 `DONE`이면 `CANCELING`을 유지합니다.
- [x] PG cancel timeout과 조회 실패가 겹치면 `CANCELING`을 유지하고 보정 대상으로 남깁니다.
- [x] 동일 `paymentId` 동시 취소 요청은 PG cancel을 1회만 호출하고 취소 상태를 재사용합니다.
- [x] 이미 `CANCELED`인 결제는 멱등하게 `CANCELED`를 반환합니다.
- [x] `APPROVED`/`CANCELING`이 아니면 `IllegalStateException`을 반환합니다.
- [x] `paymentKey`가 없으면 `IllegalStateException`을 반환합니다.
- [x] 결제 소유자가 아니면 `ForbiddenAccessException`(HTTP `403`)을 반환합니다.
- [x] PG 응답의 결제키/원결제 금액/통화가 불일치하면 `CANCEL_REVIEW(PG_RESPONSE_MISMATCH)`로 격리하고 응답 상태도 `CANCEL_REVIEW`입니다.
- [x] PG 상태가 `PARTIAL_CANCELED`이고 취소 가능 잔액이 남으면 `CANCEL_REVIEW(REFUND_NOT_CONFIRMED) / CONFIRMED / BOOKED`가 됩니다.
- [x] PG 상태명과 무관하게 `balanceAmount=0`인 전액 환불 결과만 내부 취소와 좌석 반환으로 확정합니다.

### `recoverCanceling()`

- [x] 조회 결과가 취소 상태이고 `balanceAmount=0`이면 취소를 확정합니다.
- [x] 조회 결과가 `DONE`이면 같은 idempotency key로 PG 취소를 재요청한 뒤 확정합니다.
- [x] 재취소 후에도 `DONE`이면 `CANCELING`을 유지합니다.
- [x] 재취소와 재조회가 모두 실패하면 `CANCELING`을 유지합니다.
- [x] 결제키 불일치면 `CANCEL_REVIEW`로 격리하고 다음 주기에 PG를 다시 조회하지 않습니다.
- [x] 대상이 이미 `CANCELING`이 아니면 아무것도 하지 않습니다.
- [x] 어떤 경로에서도 `CANCELING -> APPROVED` 되돌림은 발생하지 않습니다.

### `PaymentQueryService.getPayment()`

- [x] `paymentId`로 현재 결제 상태를 조회합니다.
- [x] `Payment / Reservation / Seat` 상태를 함께 반환합니다.
- [x] 프론트 폴링 기준으로 사용할 수 있습니다.

</details>

<details>
<summary>Controller</summary>

### `ReservationController`

- [x] 예약 생성 성공은 `200`을 반환합니다.
- [x] validation 실패는 `400`을 반환합니다.
- [x] 존재하지 않는 user/seat는 `404`를 반환합니다.

### `PaymentController`

- [x] `/payments/ready` 성공은 `200`을 반환합니다.
- [x] `/payments/confirm` 성공은 `200`을 반환합니다.
- [x] `/payments/{id}/status` 성공은 `200`을 반환합니다.
- [x] `/payments/{id}/cancel` 성공은 `200`을 반환합니다.
- [x] `/payments/fail-redirect` 성공은 `200`을 반환합니다.
- [x] 잘못된 상태 전이는 `409`를 반환합니다.

</details>

<details>
<summary>User API</summary>

### `users/me`

- [x] 로그인 사용자 id로 현재 사용자 기본 정보를 반환합니다.
- [x] 존재하지 않는 사용자면 `EntityNotFoundException`을 반환합니다.
- [x] 컨트롤러가 `@AuthenticationPrincipal Long userId`를 서비스로 전달합니다.

### `mypage`

- [x] 본인 `userId`만 조회 가능합니다.
- [x] 다른 사용자 조회 시 `IllegalStateException`을 반환합니다.
- [x] `ReservationGroup.status`가 `CONFIRMED`, `CANCELED`인 예매를 group 기준으로 반환합니다.
- [x] 마이페이지 예매 상태 값은 `ReservationGroup.status`를 사용합니다.
- [x] `APPROVED`, `CANCELING`, `CANCEL_REVIEW`, `CANCELED` 결제를 group 기준으로 반환합니다.
- [x] 결제 취소에 필요한 `paymentId`와 좌석 목록을 포함합니다.
- [x] 결제 금액은 `amount`(좌석 합계, VAT 제외)와 `totalAmount`(VAT 포함 실제 결제액, `payments.total_amount` 스냅샷)를 함께 반환합니다.
- [x] 컨트롤러가 path variable `userId`와 principal `userId`를 서비스로 전달합니다.

</details>

<details>
<summary>AuthService</summary>

### `reissue()`

- [x] 정상 재발급 시 기존 Refresh Token을 소비하고 새 토큰을 저장합니다.
- [x] 이미 소비된 Refresh Token이면 재발급을 거부합니다.
- [x] 동일 Refresh Token `20`개 동시 재발급 요청은 하나만 성공하고 나머지 `19`개는 거부합니다.
- [x] 같은 사용자의 서로 다른 Refresh Token은 각각 독립적으로 재발급됩니다.

</details>

<details>
<summary>Queue</summary>

- [x] Redis 중단 시 대기열을 우회하지 않고 `503`과 `Retry-After`를 반환합니다.
- [x] Redis 연결 복구 후 기존 토큰과 대기 순번을 이어서 조회합니다.
- [x] AOF `everysec` 내구성 구간 이후 Redis 재기동 시 기존 `WAITING` 상태를 복구합니다.
- [x] 대기 상태가 유실되면 기존 토큰을 거부하고 새 토큰으로 재등록합니다.
- [x] SSE 연결 종료 후 작업과 활성 연결 지표를 회수하고 동일 토큰 재연결을 허용합니다.
- [x] 만료된 입장 토큰과 이미 claim된 토큰을 거부합니다.
- [x] store 재생성 후에도 Redis backlog를 이어서 조회합니다.
- [x] `ENFORCED -> OFF` 전환 시 기존 대기 요청을 즉시 `BYPASSED` 처리합니다.
- [x] 회차별 `1,000`건과 `10,000`건 등록 기준선에서 예상 밖 오류가 발생하지 않았습니다.
- [x] 최대 예상 backlog `10,000`건을 실제 batch 단위로 모두 승격하고 마지막 토큰까지 `ADMITTED`가 되는지 확인합니다.
- [x] 최소 입장률과 안전 여유로 계산한 시간이 대기 TTL 이상이면 애플리케이션 설정을 거부합니다.

</details>

<details>
<summary>Payment Outbox</summary>

- [x] 정상 승인과 보정 승인은 `PaymentApproved.v1`을 `PENDING`으로 한 건 저장합니다.
- [x] 정상 취소와 보정 취소는 `PaymentCanceled.v1`을 `PENDING`으로 한 건 저장합니다.
- [x] `CONFIRMING`과 `CANCELING` 중간 상태에서는 최종 이벤트를 생성하지 않습니다.
- [x] Outbox UNIQUE 위반으로 INSERT가 실패하면 승인·취소 최종 상태 전이도 함께 롤백합니다.
- [x] Outbox 저장 포트는 기존 도메인 트랜잭션 밖에서 단독 실행할 수 없습니다.
- [x] payload는 JSONB 객체로 저장하며 `paymentKey`를 포함하지 않습니다.
- [x] 같은 결제의 후속 이벤트는 선행 이벤트가 `PUBLISHED`된 뒤에만 claim합니다.
- [x] 한 결제가 `HOLD_MANUAL`이어도 다른 결제 이벤트는 계속 claim합니다.
- [x] lease 만료 후 새 token으로 재claim하고 이전 token의 결과 반영을 거부합니다.
- [x] Kafka ACK를 받은 이벤트만 `PUBLISHED` 처리합니다.
- [x] Kafka broker 중단 시 이벤트를 `PENDING`으로 유지하고, broker 복구 후 재발행해 `PUBLISHED`로 수렴합니다.
- [x] 전역 스케줄링 속성을 생략한 기본 활성 상태에서도 Outbox relay와 retention scheduler가 등록됩니다.
- [x] 같은 `paymentId`의 승인·취소 이벤트가 같은 partition에서 순서대로 전달됩니다.
- [x] Inbox와 감사 이력은 같은 DB 트랜잭션으로 커밋됩니다.
- [x] 같은 `eventId`와 같은 canonical payload는 중복 처리하지 않습니다.
- [x] 같은 `eventId`와 다른 payload는 기존 감사 이력을 변경하지 않고 충돌로 격리합니다.
- [x] malformed 이벤트를 DLT로 보낸 뒤 같은 partition의 정상 이벤트를 계속 처리합니다.
- [x] DB 장애가 발생하면 offset을 진행하지 않고 같은 record를 재처리합니다.
- [x] ADMIN만 `HOLD_MANUAL` Outbox 이벤트를 requeue할 수 있습니다.
- [x] Outbox와 Inbox retention은 cutoff와 batch-size를 만족하는 행만 삭제합니다.
- [x] Audit 처리 증거가 없거나 payload hash가 다른 `PUBLISHED` Outbox는 삭제하지 않습니다.

</details>

## 핵심 목표

- 상태 전이 정합성을 보장합니다.
- PG 호출 전후로 나뉜 트랜잭션에서도 `Seat`, `Reservation`, `Payment` 상태가 같은 결과로 수렴하는지 확인합니다.
- 만료, 이탈, 취소 같은 예외 상황에서도 상태 불일치가 없도록 검증합니다.

테스트 프로필에서는 운영 스케줄러를 자동 실행하지 않습니다. 각 스케줄러 테스트는 대상 메서드를 직접 호출해 검증합니다.

Testcontainers(Postgres·Kafka·Redis)는 `support/*TestContainerSupport`의 static 초기화로 **JVM당 한 번** 띄우고 Ryuk가 JVM 종료 시 정리합니다. 실행 간 재사용(`testcontainers.reuse.enable`)은 쓰지 않아 매 실행은 새 컨테이너로 시작합니다. 컨테이너가 살아 있으므로 Spring 컨텍스트 캐시가 클래스 간에 공유됩니다.

- **클래스 간 격리**: `TestDatabaseResetListener`가 클래스 시작마다 `flyway_schema_history`를 뺀 테이블을 `TRUNCATE ... RESTART IDENTITY CASCADE`하고, 마이그레이션 기준 데이터(`V2__seed_reference_data.sql`의 `queue_feature_flags`)를 복원한 뒤 `DataInitializer`를 다시 실행하며 Redis를 `FLUSHALL`합니다. 이전의 "클래스마다 새 DB + 시작 시 데모 데이터" 상태를 그대로 재현합니다.
- **Kafka**: 브로커를 공유하므로 Kafka 통합 테스트는 토픽·DLT·컨슈머 그룹을 클래스 전용 이름으로 둡니다. relay·consumer를 켠 컨텍스트는 백그라운드로 계속 돌기 때문에 `@DirtiesContext(AFTER_CLASS)`로 클래스 종료 시 닫습니다.
- 여러 컨텍스트의 Hikari 풀이 동시에 살아 있으므로 테스트 Postgres는 `max_connections=500`으로 띄웁니다.
