# 결제 장애 복구 설계 (CONFIRMING · CANCELING 두 회색지대 통합 + 보정 스케줄러)

> **상태: 반영됨.** `CONFIRMING`(승인 미확정)과 `CANCELING`(취소 미확정) 두 중간 상태, PG 호출 전후 트랜잭션 분리, 두 회색지대를 한 스케줄러 주기에서 보정하는 통합 스케줄러가 코드에 반영되었습니다. 아래에는 현재 구현 기준, 트레이드오프, 남은 후보를 함께 정리합니다.

## 문서 목적

PG 호출(승인/취소) 이후 내부 상태가 반영되지 않는 장애를 어떻게 복구할지 정리합니다. 핵심은 승인과 취소 각각에 `CONFIRMING`/`CANCELING` 중간 상태를 두고, 보정 스케줄러가 이를 기준으로 내부 상태를 PG 진실에 수렴시키는 것입니다. 승인과 취소는 "외부 호출을 시도했지만 결과가 미확정"이라는 같은 문제를 공유하므로 **대칭 구조**로 설계했습니다.

## 문제 정의

결제 승인과 취소는 모두 두 시스템에 걸쳐 있어 하나의 트랜잭션으로 묶을 수 없습니다.

```
PG(외부) 승인 = 돈 빠짐 / 취소 = 돈 돌아감   ──┐
                                              ├─ 원자적으로 묶을 수 없음
내부 DB 상태 확정                            ──┘
```

| 실패 모드 | 설명 | 코드가 살아있나 |
| --- | --- | --- |
| ① PG 호출 실패(응답 불명) | 타임아웃·네트워크 | O |
| ② PG 성공 + 커밋 실패 | 호출 직후 DB 커밋 실패 | O |
| ③ PG 성공 + 프로세스 크래시 | 호출 직후 강제 종료(전원·OOM·kill) | X |

승인이 미확정이면 결제는 `CONFIRMING`에, 취소가 미확정이면 `CANCELING`에 남습니다.

## 핵심 아이디어 - `CONFIRMING`/`CANCELING` 중간 상태

confirm 진입 시 `READY -> CONFIRMING`을, 취소 진입 시 `APPROVED -> CANCELING`을 각각 **PG 호출 전에 먼저 커밋**합니다. PG 호출 이후 커밋 실패나 크래시가 나도 결제는 회색지대 상태에 남아, "승인/취소를 시도했지만 확정되지 못한" 결제를 식별할 수 있습니다. 이 `CONFIRMING`/`CANCELING` row가 복구 대상입니다.

`CANCELING`을 한 번 통과한 결제는 어떤 경로로도 `APPROVED`로 되돌아가지 않습니다(**REVERT 없음**). 사용자의 취소 의도를 보존하기 위해 탈출구를 `CANCELED`(또는 판단 불가 시 `CANCEL_REVIEW` 격리)로만 좁혔습니다.

## 공통 위상 — 3단계 (mark → PG → apply)

승인과 취소는 같은 3단계 위상을 공유합니다. **어떤 트랜잭션·행 락 안에서도 PG를 호출하지 않습니다**(confirm 보정의 환불 분기 포함, 아래 [반영됨](#반영됨) 참고).

```text
동기: mark(write tx: 락 → 상태 검증 → 회색지대 마커 커밋)
      → 외부 PG 호출 (멱등키, tx 밖)
      → apply(write tx: 재락 + 상태 재확인 → 결정 적용)
보정: snapshot(readonly tx) → decide(순수 함수) → 외부 PG 호출(tx 밖) → apply(재락 + 재확인)
```

## 방어 계층

| 계층 | 언제 | 무엇 | 비고 |
| --- | --- | --- | --- |
| 동기 — confirm 서비스 | 코드 살아있음 | confirm PG 호출이 `RestClientException`이면 `paymentKey`로 PG 최종 조회 → `DONE`이면 내부 상태 확정 | `PaymentConfirmService`에서 처리 |
| 동기 — confirm 재진입 | 코드 살아있음 | `CONFIRMING`이면 처음과 같은 결제키일 때만 같은 멱등키로 confirm 재호출, `APPROVED`면 기존 결과 재사용 | 중복 완료 요청 방어. 다른 결제키는 PG 호출 없이 `409`(#105) |
| 동기 — 컨트롤러 최종 조회 | 코드 살아있음 | confirm이 `PaymentGatewayException`/`IllegalStateException`으로 빠져나오면, 결제가 `CONFIRMING`일 때만 보정 로직을 즉시 1회 적용. 해소되면 그 상태, 아니면 `CONFIRMING` 응답 후 스케줄러 위임 | `PaymentService.confirmPaymentResult` try-catch → `PaymentRecoveryService.reconcileConfirmingPaymentByOrderId`. `CONFIRMING`이 아니면(정상 비즈니스 거절) 원래 예외 전파 |
| 동기 — cancel 서비스 | 코드 살아있음 | 취소 PG 호출이 `RestClientException`이면 `paymentKey`로 조회 폴백. 취소·조회 모두 미확정이면 `CANCELING` 유지 후 `200`(예외 아님) | `PaymentCancelService`에서 처리 |
| 동기 — cancel 재진입 | 코드 살아있음 | 이미 `CANCELING`이면 추가 마킹 없이 같은 멱등키로 재취소, 이미 `CANCELED`면 즉시 멱등 종료(외부 호출 없음) | 중복 취소 요청 방어 |
| 비동기 — 보정 스케줄러 | 크래시 등으로 동기 복구 불가 | 나중에 DB 스캔 → PG 재조회 → 수렴. 한 주기에서 confirm 배치 → cancel 배치 → backlog gauge 순차 처리 | 최종 일관성 보장 |

> 자동 Retry는 도입하지 않습니다. 승인·취소 중복 호출과 지연을 늘리지 않고, 결과 불명은 중간 상태와 보정 스케줄러가 담당합니다. Circuit Breaker는 승인·조회·취소별로 분리해 외부 장애 중 반복 호출만 차단합니다.

## confirm 흐름

PG 호출은 DB 트랜잭션 밖에서 수행합니다. 트랜잭션은 PG 호출 전 `CONFIRMING` 마커를 남기는 구간과, PG 결과를 내부 상태에 반영하는 구간으로 나눕니다.

```text
Tx1: 락 → READY 검증 → READY -> CONFIRMING → 커밋        // 복구 기준 확보
PG confirm 호출 (멱등키, 트랜잭션 밖)
Tx2: 락 → CONFIRMING -> APPROVED + 예매 CONFIRMED + 좌석 BOOKED → 커밋
```

Tx2에서 커밋 실패/크래시 시 결제는 `CONFIRMING`에 남습니다.

## cancel 흐름

취소도 confirm과 대칭입니다. PG 취소 호출을 트랜잭션 밖에서 수행하고, 마커 커밋과 결과 반영 트랜잭션을 나눕니다.

```text
Tx1: 락 → 소유자 검증 + APPROVED 검증 → APPROVED -> CANCELING → 커밋   // 복구 기준 확보
PG cancel 호출 (멱등키 "cancel:{id}", 트랜잭션 밖. 실패 시 paymentKey 조회 폴백)
Tx2: 락 → CANCELING 재확인 → CANCELING -> CANCELED + 예매 CANCELED + 좌석 release → 커밋
```

Tx2에서 커밋 실패/크래시 시 결제는 `CANCELING`에 남고, 다음 주기 보정이 같은 멱등키로 재취소해 `CANCELED`로 수렴합니다. Tx1 통과(소유자·상태·`paymentKey` 사전 검사 성공) 이후에는 미확정이어도 예외를 던지지 않고 `CANCELING`을 유지한 채 `200`으로 응답합니다 — 사용자의 취소 의도를 되돌리지 않기 위해서입니다.

## 보정 스케줄러 설계

스케줄러(`PaymentRecoveryScheduler.recoverGrayZonePayments`)는 한 주기에서 **confirm 배치 → cancel 배치 → backlog gauge 갱신**을 순차 실행합니다. Spring 기본 `TaskScheduler`가 단일 스레드라 `@Scheduled`를 쪼개도 직렬로 돌기 때문에, 두 배치와 게이지 갱신을 각각 예외로 격리해 하나의 실패가 나머지를 건너뛰지 않게 합니다. 설정 노브 `payment.recovery-scheduler.{grace-ms, batch-size, fixed-delay-ms}`는 두 배치가 공유합니다(취소 전용 노브는 두지 않았습니다). `payment-not-found-fail-after`(0 초과, 필수)는 confirm 배치에만 쓰며, 이유는 아래 "존재하지 않는 결제" 항목에 있습니다.

`grace-ms`, `batch-size`, `fixed-delay-ms`는 모두 필수이며 각각 `0 이상`, `1 이상`, `1 이상`의 밀리초/건수 값으로 검증합니다. Docker 환경변수 계약은 `PAYMENT_RECOVERY_SCHEDULER_GRACE_MS`와 `PAYMENT_RECOVERY_SCHEDULER_FIXED_DELAY_MS`를 유지하며, `perf` 프로필은 이 두 값과 자신의 `batch-size: 10`을 함께 사용합니다.

PG 상태 조회 회로가 OPEN이면 외부 상태를 판단할 수 없으므로 confirm/cancel 보정 배치를 시작하지 않고 backlog gauge만 갱신합니다. 배치 처리 중 lookup 회로가 열리면 남은 건도 다음 주기로 넘깁니다. cancel 회로만 OPEN인 경우에는 PG 조회로 이미 취소된 건을 내부 확정할 수 있으므로 배치 전체를 미리 차단하지 않습니다.

### 1. 후보 선정 — `CONFIRMING` / `CANCELING` 상태

```text
status = CONFIRMING AND confirming_at < now - grace   // confirm 배치
status = CANCELING  AND canceling_at  < now - grace   // cancel 배치
```

- `grace = 1분`: 정상 confirm/cancel은 수초 안에 끝나므로, 진행 중 요청과 보정 스케줄러가 과하게 겹치지 않도록 둔 완충 시간입니다(두 배치 공유).
- 스케줄러는 최종 반영 직전에 `Payment` row를 다시 잠그고 각각 `CONFIRMING`/`CANCELING` 상태인지 재확인합니다.

### 2. 조회 키 — 둘 다 `paymentKey`, 키가 없는 기존 confirm 행만 `orderId`

- confirm 보정: `READY -> CONFIRMING`을 커밋할 때 요청받은 결제키를 `requested_payment_key`에 저장하고, 보정은 이 키로 PG를 조회합니다(#105).
  - **왜 저장하나**: 예전에는 키를 저장하지 않고 `orderId`로만 조회했습니다. 그래서 가짜 키나 다른 주문의 키로 승인을 요청하면 우리 주문의 PG 결제가 없어 조회가 계속 404였고, 결제는 `CONFIRMING`에, 좌석은 `HELD`에 끝없이 묶였습니다.
  - **왜 `payment_key`가 아닌가**: 검증 전 값을 유니크 컬럼에 넣으면, 남의 결제키를 먼저 적어 그 사람의 정상 승인을 유니크 위반으로 막을 수 있습니다. `payment_key`는 PG 응답을 검증한 뒤(`approve`)에만 채우고, `requested_payment_key`에는 유니크를 걸지 않습니다.
  - V14 전이거나 배포 중 구버전 인스턴스가 만든 `CONFIRMING` 행은 키가 없습니다. 지금처럼 `orderId`로 조회하고, 404여도 자동으로 끝내지 않습니다. 배포 뒤 `status = 'CONFIRMING' AND requested_payment_key IS NULL`인 오래된 행이 있으면 PG 관리 화면에서 확인합니다.
- confirm 멱등키 `"confirm:" + orderId`는 deterministic이라 재호출해도 안전합니다(15일 윈도우 = 안전 상한).
- cancel 보정: 취소 대상은 이미 `APPROVED`를 거쳤으므로 `paymentKey`가 존재합니다. `paymentKey`로 PG를 조회하고, 재취소 멱등키 `"cancel:" + paymentId`를 사용자 취소·보정 재취소·confirm 보정 환불이 **공유**합니다(아래 트레이드오프 3).

### 3. 락은 PG 조회 밖에서

```text
[락 없음] PG 상태 조회(paymentKey, 키가 없는 기존 confirm 행은 orderId)  // 외부 호출
[락]      상태 재확인(CONFIRMING?/CANCELING?) → 적용/환불/재취소  // 짧게만 락
```

### 4. 결정 매트릭스 (정책 순수 함수)

결정 로직은 트랜잭션·외부 호출과 분리한 두 순수 함수에 있습니다: confirm은 `RecoveryPolicy.decide`, cancel은 `PaymentCancelPolicy.decide`. 부수효과 없이 스냅샷 + PG 상태만으로 액션을 반환합니다.

**confirm — `RecoveryPolicy.decide`**

| PG 조회 | 필드 일치 | 좌석 | 액션 |
| --- | --- | --- | --- |
| 상태 무관 | 저장된 결제키로 조회했는데 다른 주문의 결제 | - | `FAIL`: 우리 결제만 `CONFIRMING -> FAILED` + 좌석 release. **그 결제는 취소·환불하지 않음** |
| `DONE` | `orderId`+금액+통화 일치 | 보류 유효(그룹·예약 `PENDING`, 좌석 `HELD`, 보류 시간 무관) | `APPROVE`: `CONFIRMING -> APPROVED` (내정립) |
| `DONE` | `orderId`+금액+통화 일치 | 실제로 `HELD` 아님(방어 분기) | `REFUND_THEN_FAIL(SEAT_UNAVAILABLE)`: 환불 → `CONFIRMING -> FAILED`. 우리 예약이 아직 `PENDING`일 때만 예약 만료 + 좌석 release(다른 예약의 보류는 건드리지 않음). 건너뛴 전이는 `log.error` |
| `DONE` | `orderId` 일치, 금액/통화 불일치 | - | `HOLD_MANUAL(PG_AMOUNT_MISMATCH)`: 자동 환불 없이 `CONFIRMING -> CONFIRM_REVIEW` 격리, 좌석 `HELD` 유지 |
| `DONE` | `orderId` 불일치(키가 없는 기존 행의 `orderId` 조회, 또는 응답의 결제키가 요청과 다름) | - | `HOLD_MANUAL(ORDER_ID_MISMATCH)`: 락 + 재확인 후 `CONFIRMING -> CONFIRM_REVIEW` 격리, PG 재조회 중단 |
| `READY` / `IN_PROGRESS` / `WAITING_FOR_DEPOSIT` | - | - | `RETRY_LATER`: `CONFIRMING` 유지 후 다음 주기 재조회 |
| `ABORTED` / `EXPIRED` / `CANCELED` | - | - | `FAIL`: `CONFIRMING -> FAILED` + 좌석 release |
| 알 수 없는 상태 | - | - | `HOLD_MANUAL(UNKNOWN_PG_STATUS)`: 동일하게 `CONFIRM_REVIEW` 격리 |
| 404 `NOT_FOUND_PAYMENT` | 저장된 결제키 있음 + (승인 API도 404 `NOT_FOUND_PAYMENT`·`NOT_FOUND_PAYMENT_SESSION` 또는 승인 요청 후 40분 경과) | - | `FAIL`: `CONFIRMING -> FAILED` + 좌석 release(`RecoveryPolicy.canFailAsNotFound`) |
| 404 `NOT_FOUND_PAYMENT` | 위 조건에 안 맞음 | - | 보류, 다음 주기 |
| 불명(PG 미응답, 인증 오류, 429, 5xx, 다른 4xx, 해석할 수 없는 본문) | - | - | 보류, 다음 주기 |

**cancel — `PaymentCancelPolicy.decide`**

| PG 조회 | 필드 일치 | 액션 |
| --- | --- | --- |
| 취소됨 | `paymentKey`+원결제 금액+통화 일치, `balanceAmount=0` | `FINALIZE`: `CANCELING -> CANCELED` + 좌석 release |
| `PARTIAL_CANCELED` | 취소 가능 잔액 존재 | `HOLD_MANUAL(REFUND_NOT_CONFIRMED)`: `CANCELING -> CANCEL_REVIEW`, `BOOKED` 유지 |
| 취소됨 | 응답값 불일치 또는 잔액 불명 | `HOLD_MANUAL(PG_RESPONSE_MISMATCH 또는 REFUND_NOT_CONFIRMED)`: `CANCEL_REVIEW` |
| 승인(`DONE`, 아직 취소 안 먹음) | `paymentKey`+원결제 금액+통화 일치 | `CANCEL_AGAIN`: 같은 멱등키로 재취소, `CANCELING` 유지 |
| 승인 | 응답값 불일치 | `HOLD_MANUAL(PG_RESPONSE_MISMATCH)`: `CANCEL_REVIEW` |
| 그 외 status | - | `HOLD_MANUAL(UNKNOWN_PG_STATUS)`: `CANCEL_REVIEW` |

- **좌석 보류 유효(#88):** 결제 성공 인정 시점은 승인 요청 진입(`READY -> CONFIRMING`)입니다.
  - 진입 뒤에는 보류 시간이 지나도 만료 스케줄러가 좌석을 풀지 않습니다(`blocksReservationExpiry`).
  - 그래서 보정도 보류 시간을 보지 않고, 그룹·예약·좌석 상태만으로 판단합니다(`ReservationGroup.isSeatHoldIntact`). 정상 승인 `applyApproved`와 같은 함수입니다.
  - 예전에는 보정만 `expiresAt`을 봤습니다. 그래서 보류 시간이 지난 `CONFIRMING`을 보정은 환불로, 재시도 승인은 확정으로 판단해, 둘이 겹치면 "PG 환불 + 내부 APPROVED"가 남을 수 있었습니다(#88).
- **좌석 유실 방어 분기:** 좌석이 실제로 `HELD`가 아니면 환불합니다. 정상 흐름에선 생기지 않습니다. 이 경우 정상 승인도 확정하지 않고(`applyApproved`가 거절) `CONFIRMING`으로 남깁니다. 환불 호출 자체가 실패하면 다음 주기에 재시도합니다(멱등 cancel).
- **금액/통화 불일치:** `HOLD_MANUAL(PG_AMOUNT_MISMATCH)`로 격리합니다. 대개 우리 계산·파싱 문제이거나 PG 데이터 이상입니다.
  - 자동 환불로 덮으면 가격 버그가 묻히므로 `CONFIRM_REVIEW`로 격리하고, 사람이 원인을 보고 종결합니다.
  - 정상 승인 경로에서는 `PaymentPgApprovalValidator`가 불일치를 거절합니다. 그러면 컨트롤러 동기 재조회가 같은 보정 결정으로 격리합니다.
  - 사유 값은 `V10__add_pg_amount_mismatch_review_reason.sql`에서 CHECK에 추가했습니다.
- **다른 주문의 결제키(#105)**: 승인 요청과 재진입은 저장된 키로만 하고 PG 결제의 주문번호는 바뀌지 않으므로, 저장된 키가 다른 주문의 결제라면 우리 주문이 그 키로 승인됐을 수 없습니다. 그래서 우리 결제만 실패로 끝냅니다. 그 결제는 다른 사람의 것이므로 환불 분기를 타지 않습니다.
- **존재하지 않는 결제(#105)**: 승인된 결제를 `FAILED`로 만들지 않도록 조회 404 하나로는 끝내지 않습니다.
  - 확정으로 보는 응답은 HTTP 404이면서 본문 코드가 `NOT_FOUND_PAYMENT`인 경우뿐입니다([토스 에러 코드](https://docs.tosspayments.com/reference/error-codes)). 승인 API는 승인 전용 코드인 `NOT_FOUND_PAYMENT_SESSION`도 포함합니다.
  - 테스트 키로 가짜 결제키를 호출하면 승인은 `NOT_FOUND_PAYMENT_SESSION`, 결제키 조회는 `NOT_FOUND_PAYMENT`로 답했습니다(2026-12-14 실측).
  - 토스 문서는 두 조회 API를 "승인된 결제"의 조회로 설명하고, 승인 전 결제도 조회되는지는 정하지 않습니다. 승인 타임아웃 직후의 404는 아직 처리 중이라는 뜻일 수 있습니다.
  - 그래서 승인 API도 같은 키를 없는 결제라고 답했거나, 승인 요청 후 `payment.recovery-scheduler.payment-not-found-fail-after`(40분)가 지나 더는 승인될 수 없을 때만 끝냅니다. 토스 문서의 유효 시간은 승인 API 설명이 10분, `EXPIRED` 상태 설명이 30분이라, 긴 쪽에 마지막 순간에 받은 승인의 처리 시간 여유 10분을 더했습니다.
  - 결제키는 조회 주소의 경로에 들어갑니다. `..`이나 `/`처럼 주소를 바꾸는 값은 조회가 확정 응답을 받지 못하므로 승인 요청에서 `400`으로 거절합니다(`ConfirmPaymentRequest`).
- **그 밖의 `orderId` 불일치**는 우리 결제건 여부 자체가 의심스러워(다른 주문 환불 위험) 자동 환불/실패를 하지 않고 `CONFIRM_REVIEW`로 격리한 뒤 알립니다. 저장된 결제키가 없는 기존 행 등에서만 남는 방어 분기입니다.
- **`REVERT` 없음**: cancel 결정에는 `CANCELING -> APPROVED` 복귀가 없습니다. 탈출구는 `FINALIZE`(→`CANCELED`), `HOLD_MANUAL`(→`CANCEL_REVIEW` 격리), `CANCEL_AGAIN`(→`CANCELING` 유지)뿐입니다.
- **전액 취소 확정 기준**: 본 시스템은 부분 취소를 제공하지 않습니다. PG 상태가 `CANCELED` 또는 `PARTIAL_CANCELED`여도 `paymentKey`·원결제 금액·통화가 일치하고 `balanceAmount=0`인 경우에만 전액 환불로 확정합니다. 잔액이 남거나 불명확하면 `CANCEL_REVIEW`로 격리하고 `BOOKED`를 유지합니다(트레이드오프 4).

### 5. 주기

`fixedDelay` 약 30초~1분(`payment.recovery-scheduler.fixed-delay-ms`, 두 배치 공유). 만료 스케줄러 패턴(`ReservationExpirationScheduler`)을 재사용합니다. 한 주기에 confirm 배치와 cancel 배치가 순차로 돌고, 마지막에 backlog gauge를 갱신합니다.

### 6. 재기동 후 backlog 보호

서버가 중단된 동안 오래된 `CONFIRMING` 결제나 만료 예약이 많이 쌓일 수 있습니다. 이때 중요한 목표는 "한 번에 얼마나 많이 복구할 수 있는가"가 아니라, **backlog 처리 자체가 서버를 다시 압박해 재장애를 만들지 않도록 하는 것**입니다.

그래서 스케줄러는 한 주기에 처리할 후보 수를 설정값으로 제한합니다.

```text
payment.recovery-scheduler.batch-size
reservation.expire-scheduler.batch-size
```

처리하지 못한 후보는 상태를 유지하고 다음 주기에 이어서 처리합니다. 이 방식은 복구 속도를 일부 포기하는 대신, 재기동 직후 DB 커넥션·외부 PG 호출·락 경합이 한 번에 몰리는 위험을 줄입니다. batch-size는 최적값이 아니라 안전한 시작점이며, backlog 테스트와 운영 지표를 보고 조정합니다.

운영 기본값:

| 작업 | 기본 batch-size | 이유 |
| --- | ---: | --- |
| 결제 보정 | `20` | PG 조회/취소 외부 호출이 포함되므로 작게 시작합니다. |
| 예약 만료(스케줄러) | `100` | 외부 호출 없이 DB 상태 전이가 중심이라 결제 보정보다 크게 둡니다. |

> 만료 정리는 **스케줄러 경로**(`expireAll`)만 담당합니다. 좌석 조회(`/seats`)는 만료를 처리하지 않습니다. 조회마다 만료 후보 SELECT를 실행하던 비용을 없애고, 만료 후 재판매까지 스케줄러 주기만큼의 지연을 허용했습니다. 스케줄러는 가장 오래 만료된 그룹부터(`expiresAt, id` 순) batch-size만큼 처리합니다. 만료됐지만 아직 정리되지 않은 그룹은 결제 준비·승인·보정이 각자 `expiresAt`을 검사해 거절하므로 정합성은 조회 경로의 만료 처리에 의존하지 않습니다.

## 만료 스케줄러와의 경합

- **만료 스케줄러는 결제가 `CONFIRMING`/`CANCELING`인 예약의 좌석을 풀지 않습니다.**
  - `CONFIRMING`: 예매는 `PENDING`이지만 만료 후보 쿼리가 `CONFIRMING` 결제가 걸린 그룹을 제외합니다(`not exists`). 후보에 포함한 뒤 건너뛰면 그런 그룹이 매 주기 페이지 앞자리를 차지해, batch-size 이상 쌓일 때(PG 장애, 수동 보류) 다른 만료 그룹이 처리되지 못하기 때문입니다.
  - `CONFIRM_REVIEW`: 예매는 `PENDING`이지만 `CONFIRMING`과 같은 `not exists` 조건과 만료 트랜잭션 가드로 제외합니다. **안전 핵심** — 빠지면 판단 불가 건의 `HELD` 좌석이 풀려 이중 판매가 생깁니다. `CANCEL_REVIEW`는 그룹이 `CONFIRMED`라 자연 면제됩니다.
  - `CANCELING`: 예매가 `CONFIRMED`라 `PENDING` 조건에 걸리지 않아 자연히 면제됩니다. 좌석이 `BOOKED`로 유효하므로 오래 남아도 이중 판매·돈 손실이 없습니다.
- 생애주기 분리: 만료는 결제가 `CONFIRMING`이 아닌(결제 없음, `READY`, 만료 전 실패로 남은 `FAILED`) `PENDING` 예약을, 보정은 `CONFIRMING`/`CANCELING`을 처음부터 끝까지 다룹니다. 보정이 실패로 끝나면 그룹 만료와 좌석 해제도 보정이 직접 수행합니다.
- 후보 조회 직후 결제가 `CONFIRMING`으로 바뀌는 경합은 만료 트랜잭션이 막습니다. 락 순서 일관(`Payment` 먼저) + 상태 재확인으로 `CONFIRMING`이면 건너뛰므로 데드락·중복 처리도 없습니다. 후보 쿼리 필터는 처리 효율, 트랜잭션 안 재확인은 정합성을 담당합니다.

## 멱등키 배타성 불변식

한 결제는 **CONFIRMING 계열(→환불→`FAILED`) 또는 APPROVED 계열(→취소→`CANCELED`) 중 하나만** 탑니다. `CONFIRMING`에서 승인이 확정돼야 `APPROVED`가 되고, 그래야만 취소를 시작할 수 있으므로 두 흐름은 시간상 배타적입니다. 그래서 confirm 보정의 환불과 cancel 취소가 같은 멱등키 `"cancel:" + paymentId`를 공유해도 충돌하지 않습니다. 오히려 재취소 경로들(사용자 취소·보정 재취소·confirm 보정 환불)이 **반드시 동일 키**여야 동시 요청 레이스에서 Toss가 원취소로 dedupe합니다 — **키 프리픽스를 분리하면 안 됩니다**(트레이드오프 3).

## 메트릭 (Micrometer)

confirm/cancel 두 회색지대를 대칭 이름으로 노출하는 얇은 래퍼(`PaymentRecoveryMetrics`)로 기록합니다.

| 메트릭 | 태그 | 의미 |
| --- | --- | --- |
| `payment_gray_zone_recovery_total` | `operation`=confirm\|cancel, `outcome` | 보정 결과(approved/canceled/held_manual/…). `held_manual`은 **보정 경로의** 격리 전이만 건당 1회 셉니다. 동기 취소가 `CANCEL_REVIEW`로 격리한 건은 이 카운터에 잡히지 않으므로, 격리 총량은 아래 `backlog{status=~".*_review"}` 게이지와 알림으로 봅니다(두 경로 모두 포함) |
| `payment_gray_zone_pg_failure_total` | `operation`, `call`=lookup\|cancel | 외부 PG 호출 실패 |
| `payment_gray_zone_backlog` | `status`=confirming\|canceling\|confirm_review\|cancel_review | 회색지대 잔량과 수동 확인 대기 건수 |
| `payment_gray_zone_oldest_age_seconds` | `status`=confirming\|canceling | 가장 오래 머문 결제의 체류 시간(초). 대상이 없으면 0 |

### 장기 체류 알림과 수동 확인 절차

Prometheus rule(`ticket_infra/monitoring/prometheus/rules/payment-gray-zone.yml`)이 두 신호를 평가합니다.

| 알림 | 조건 | 의미 |
| --- | --- | --- |
| `PaymentGrayZoneHoldManualDetected` (critical) | `payment_gray_zone_backlog{status=~".*_review"} > 0` | 보정이 자동 결정을 못 해 결제를 `CONFIRM_REVIEW`(좌석 `HELD`) 또는 `CANCEL_REVIEW`(좌석 `BOOKED`)로 격리했습니다. 관리자가 종결할 때까지 유지됩니다. |
| `PaymentGrayZoneOldestExceeded` (warning) | 최장 체류 10분 초과가 5분 지속 | `CONFIRMING`/`CANCELING`이 grace(1분) + 보정 주기(1분) 안에 수렴하지 못하는 상태입니다. REVIEW 격리 건은 포함하지 않습니다. |

격리는 `increase()`가 아니라 현재 건수로 알립니다. 격리된 건은 자동 보정에서 빠져 같은 결과가 반복되지 않으므로, 처리될 때까지 남는 건수가 정확한 신호입니다.

수동 확인 절차:

1. `GET /api/v1/admin/payments/reviews`(ROLE_ADMIN)로 대상(`paymentId`, `orderId`, `status`, `reviewReason`, 진입 시각, VAT 포함 `amount`)을 확인합니다. 판단 근거 로그(`HOLD_MANUAL decided`, `PG_CANCEL_RECOVERY_HOLD_MANUAL`/`PG_CANCEL_HOLD_MANUAL`)에 PG 쪽 orderId·상태가, 실제 격리 전이 로그(`moved to CONFIRM_REVIEW for manual review`, `HOLD_MANUAL_CANCEL_REVIEW`)에 사유가 남습니다. 전이 로그는 confirm·cancel 모두 락 후 실제 전이가 일어났을 때만 찍히므로, 경합으로 이미 해소된 건은 남지 않습니다. `paymentKey`는 마스킹되어 있습니다.
2. 체류 알림(`OldestExceeded`)이면 먼저 PG 조회 Circuit Breaker 상태와 PG 장애 여부를 확인합니다. PG가 복구되면 다음 보정 주기에 자동 수렴하므로 상태를 직접 바꾸지 않습니다.
3. 격리 건은 토스 콘솔에서 실제 결제 상태를 확인하고, 필요한 PG 조치(환불 등)를 **먼저** 콘솔에서 끝냅니다. 종결 API는 PG를 호출하지 않습니다.
   - `PG_AMOUNT_MISMATCH`(PG 승인 금액·통화 불일치): 돈이 빠진 상태입니다. 원인(가격 버그·PG 데이터)을 확인하고, 토스 콘솔에서 전액 환불을 먼저 한 뒤 `resolve`(→ `FAILED`)로 종결합니다.
4. `POST /api/v1/admin/payments/{paymentId}/resolve` body `{"reason": "1~200자"}`로 종결합니다. 한 트랜잭션에서 결제 비관적 락 → 상태 재확인 → 도메인 전이 → 예약/좌석 반영 → 감사 행(`payment_manual_resolution_audit`) 기록을 수행합니다.
   - `CONFIRM_REVIEW` → 결제 `FAILED`, 예매 그룹·예약 `EXPIRED`, 좌석 `HELD -> AVAILABLE`(`failFromReview`, `expireReservations`). 이벤트 없음(자동 FAIL 경로와 동일).
   - `CANCEL_REVIEW` → 결제 `CANCELED`, 예매 그룹·예약 `CANCELED`, 좌석 `BOOKED -> AVAILABLE`(`cancelFromReview`, `Seat.releaseBooked`) + `PaymentCanceled(source=MANUAL)` Outbox.
   - 응답: 결제 없음 404, REVIEW 아님(이미 처리 포함) 409, 사유 누락/200자 초과 400, 관리자 아님 403.
5. 감사 기록은 `payment_id, from_status, to_status, review_reason, admin_user_id, reason, resolved_at`이며 `(payment_id, resolved_at)` 인덱스로 조회합니다.

관리자 수동 승인(`REVIEW -> APPROVED`), API에서 PG 환불 호출, REVIEW를 자동 보정 대상으로 되돌리는 기능은 두지 않습니다.

`CONFIRM_REVIEW`는 마이페이지에서 사용자에게 따로 보이지 않습니다(예매 그룹이 `PENDING` 그대로라 결제 확인 중으로 남음). 승인 여부가 확정되지 않은 건을 사용자에게 성공·실패로 단정해 보여주지 않기 위한 의도된 동작입니다. 확정된 예매를 취소하다 격리된 `CANCEL_REVIEW`만 마이페이지에 노출합니다.

동기 취소가 재락 시점에 이미 `CANCELING`이 아니어서(보정 스케줄러가 먼저 확정·격리) 이 요청의 전이가 no-op이 되면, 응답은 `CANCELING`으로 추측하지 않고 결제의 실제 현재 상태(`CANCELED`/`CANCEL_REVIEW` 등)를 다시 읽어 돌려줍니다.

지표 갱신이 실패하면 스케줄러가 예외를 삼키고 게이지는 마지막 값을 유지합니다(backlog와 같은 동작). 스케줄러 정지나 DB 장애 시 체류 알림이 오래된 값으로 계속 울리거나 침묵할 수 있으므로, 알림을 볼 때 스케줄러 로그도 함께 확인합니다.

- `backlog` gauge는 `AtomicLong`을 스케줄러 주기마다 `countByStatus`로 갱신합니다. Prometheus 스크레이프 시 DB 조회가 없습니다(트레이드오프 5).
- **동기 취소는 메트릭을 기록하지 않습니다**(메트릭 스코프가 "보정"). 사용자 취소 볼륨은 backlog gauge로 간접 관측합니다(트레이드오프 8).
- `/actuator/prometheus`에서 회색지대 지표와 Resilience4j의 연산별 회로 상태·호출 결과를 함께 수집합니다. 운영에서는 nginx가 `/actuator`를 차단하고 내부 Prometheus만 접근합니다.

## DB 스키마 (Flyway)

결제 관련 스키마는 기준 스키마 `V1__init_schema.sql`의 "결제" 절에 모여 있습니다(2026-11-30 이력 통합, [flyway-history-squash.md](flyway-history-squash.md)).

```sql
CONSTRAINT payments_status_check
    CHECK (status IN ('READY', 'CONFIRMING', 'APPROVED', 'FAILED', 'CANCELED', 'CANCELING',
                      'CONFIRM_REVIEW', 'CANCEL_REVIEW')),
CONSTRAINT payments_review_reason_check
    CHECK (review_reason IN ('ORDER_ID_MISMATCH', 'UNKNOWN_PG_STATUS', 'PG_RESPONSE_MISMATCH', 'REFUND_NOT_CONFIRMED',
                             'PG_AMOUNT_MISMATCH')),   -- PG_AMOUNT_MISMATCH 는 V10 에서 추가
CONSTRAINT payments_review_status_reason_check   -- REVIEW 상태면 사유 필수
    CHECK (status NOT IN ('CONFIRM_REVIEW', 'CANCEL_REVIEW') OR review_reason IS NOT NULL)
```

- `confirming_at`/`canceling_at`은 각각 회색지대 진입 시각으로 grace 판정에 쓰며 둘 다 `timestamptz`입니다. 통합 전에는 `canceling_at`만 `timestamp`(시간대 없음)여서, 두 컬럼을 한 SQL 식(CASE 정렬)에서 섞으면 DB 세션 타임존만큼(Asia/Seoul이면 9시간) 어긋났습니다(#76에서 발견해 `timestamptz`로 통일, 기존 값은 UTC 벽시계라 `AT TIME ZONE 'UTC'`로 해석). 이제 수동 확인 목록은 한 쿼리에서 `CASE` 진입 시각 순으로 정렬하며, 세션 타임존을 Asia/Seoul로 둔 통합 테스트(`PaymentReviewAdminIntegrationTest`)가 이 회귀를 막습니다. `payments`에 시간대 없는 시각 컬럼이 없다는 것은 `PaymentManualReviewMigrationIntegrationTest`가 확인합니다.
- 수동 확인 종결 감사 테이블 `payment_manual_resolution_audit`(`(payment_id, resolved_at)` 인덱스)과 `payment_event_audit.source`의 `MANUAL` 값도 같은 파일에 있습니다.
- **요청 결제키(`V14__add_payment_requested_payment_key.sql`)**: 승인 요청 때 받은, 아직 검증되지 않은 키를 `requested_payment_key`(nullable, 유니크 아님)에 저장합니다. 이유는 위 [조회 키](#2-조회-키--둘-다-paymentkey-키가-없는-기존-confirm-행만-orderid) 절을 봅니다.
- **금액 스냅샷(`V6__add_payment_amount_snapshot.sql`)**:
  - `amount`(좌석 합계, 부가세 제외) 옆에 `vat_amount`, `total_amount`를 `NOT NULL`로 저장합니다. `CHECK (total_amount = amount + vat_amount)`도 겁니다.
  - `Payment` 생성자가 `PaymentAmount`로 한 번 계산해 저장합니다. 이후 승인 요청 금액, 승인 검증(요청·PG 응답 대조), 보정, 환불·취소, 이벤트, 수동 확인 목록은 모두 저장값(`totalAmountWithVat()`)을 씁니다.
  - VAT 규칙이 바뀌어도 이미 만든 결제의 기대 금액은 바뀌지 않습니다. 다시 계산하면 진행 중인 결제의 PG 금액 대조가 어긋나 금액 불일치(현재는 `PG_AMOUNT_MISMATCH` 격리)로 빠질 수 있었습니다.
  - 기존 행은 같은 규칙(10%, 원 단위 반올림)으로 백필했고, Java 계산과 같은지는 `PaymentAmountSnapshotMigrationTest`가 확인합니다.

## 회색지대 조회 인덱스

보정 스케줄러·게이지·관리자 목록은 주기마다 `payments.status` 기준 조회 9회(stale 2 + count 4 + 최장 체류 2 + 수동 확인 목록 1)를 합니다. `status` 인덱스가 없어 모두 Seq Scan이었으므로, 운영과 비슷한 분포에서 실행 계획을 재고 결정했습니다.

- **측정**: Testcontainers Postgres 18, 결제 500,100건(`APPROVED` 97% · `CANCELED` 2% · `FAILED` 1%, `CONFIRMING`/`CANCELING` 각 50, REVIEW 각 10). `EXPLAIN (ANALYZE, BUFFERS)` 5회 중앙값. 재현: `PROBE_GRAY_ZONE_EXPLAIN=true ./gradlew test --tests "*GrayZoneQueryPlanProbeTest"`.

| 조회 | 인덱스 없음 | 부분 인덱스 |
| --- | ---: | ---: |
| stale `CONFIRMING` id (batch 20) | 58.5 ms | 0.10 ms |
| stale `CANCELING` id (batch 20) | 32.2 ms | 0.09 ms |
| count × 4 (`CONFIRMING`/`CANCELING`/`CONFIRM_REVIEW`/`CANCEL_REVIEW`) | 28.4~29.4 ms | 0.04~0.07 ms |
| `min(confirming_at)` / `min(canceling_at)` | 29.6 / 31.7 ms | 0.08 / 0.14 ms |
| 수동 확인 목록 (top 100) | 35.6 ms | 0.12 ms |

- **판단**: 인덱스 없이는 쿼리마다 67 MB 힙 전체를 읽어 주기당 약 300 ms의 DB 시간과 버퍼 압박이 생기고, 결제가 쌓일수록 선형으로 늘어납니다. 회색지대 행은 늘 소수라 부분 인덱스는 16 kB이고 전이 순간에만 갱신됩니다. 그래서 부분 인덱스 `idx_payments_gray_zone_status` — `payments (status, id) WHERE status IN ('CONFIRMING','CANCELING','CONFIRM_REVIEW','CANCEL_REVIEW')` — 를 추가했습니다(현재 기준 스키마 `V1__init_schema.sql`에 포함). `(status, id)`는 stale 조회의 `order by id limit n`을 인덱스 순서로 끊습니다.
- **바인드 파라미터**: `countByStatus(:status)`를 서버측 prepared statement로 9회 실행해도 custom plan으로 Index Only Scan을 썼습니다. `force_generic_plan`(최악)에서는 인덱스 이전과 같은 병렬 Seq Scan으로 돌아갑니다(트레이드오프 6).
- 원본 실행 계획은 비공개 노트(`docs/private/performance/`)에 남겼습니다.

## 반영된 코드

| 영역 | 파일 |
| --- | --- |
| 상태/도메인 가드 | `Payment`(`startCanceling`/`cancel` 가드 CANCELING→CANCELED), `PaymentStatus` |
| 마이그레이션 | `V1__init_schema.sql`(결제 절) |
| 동기 승인 오케스트레이션 | `PaymentConfirmService` |
| confirm 트랜잭션 경계 | `PaymentConfirmTransactionService` |
| PG 승인 응답 검증 | `PaymentPgApprovalValidator` |
| confirm 결정 정책(순수 함수) | `payment.application.recovery.RecoveryPolicy` |
| cancel 오케스트레이션 | `payment.application.cancel.PaymentCancelService` |
| cancel 트랜잭션 경계 | `payment.application.cancel.PaymentCancelTransactionService` |
| cancel 결정 정책(순수 함수) | `payment.application.cancel.PaymentCancelPolicy` |
| 통합 보정 스케줄러 | `PaymentRecoveryScheduler`(confirm→cancel→gauge) |
| 비동기 보정 | `PaymentRecoveryService`, `PaymentRecoveryTransactionService` |
| 메트릭 | `PaymentRecoveryMetrics` |
| PG 장애 차단 | `PaymentGatewayCircuitState`, `Resilience4jPaymentGatewayCircuitState`, `PaymentGatewayCircuitBreakers` |
| 취소 응답 DTO | `CancelPaymentResponse(paymentId, paymentStatus)` |
| 수동 확인 조회·종결 | `payment.application.review.PaymentReviewAdminService`, `AdminPaymentReviewController`, `JdbcPaymentManualResolutionAuditStore` |

## 남은 리팩토링 후보

> **아래 항목은 향후 분산 아키텍처에서 함께 설계합니다** (Kafka + 분산락 + 분산 트랜잭션 + 서비스/DB 분해 도입 시):
> retry 카운터·백오프·최대 횟수, dead-letter, 알림 임계, ShedLock(다중 인스턴스 가드), `CANCELING` 전용 워커 분리. 현재 규모에서는 중간 상태 + 단일 주기 보정으로 정합성이 보장되므로 도입하지 않습니다.

### 반영됨

- **회색지대 부분 인덱스(#76 마무리)**: 위 [회색지대 조회 인덱스](#회색지대-조회-인덱스) 참고.
- **수동 확인 상태 분리 + 관리자 조치 API**: `HOLD_MANUAL`을 `CONFIRM_REVIEW`/`CANCEL_REVIEW`로 격리해 매 주기 PG 재조회·재보류(핫루프)를 끊고, 운영 DB 직접 SQL 대신 도메인 메서드를 호출하는 `resolve` API와 감사 테이블로 종결합니다. 만료는 `CONFIRM_REVIEW`를 건너뜁니다.
- **회색지대 장기 체류 관측과 알림(#76)**: 수동 보류와 장기 체류를 `log.error`에만 의존하지 않고 `payment_gray_zone_oldest_age_seconds` 지표와 Prometheus rule로 발견합니다(위 [장기 체류 알림과 수동 확인 절차](#장기-체류-알림과-수동-확인-절차)). 인덱스는 실제 backlog와 실행 계획 근거가 생길 때 추가합니다.
- **confirm/cancel 두 회색지대 통합**: 취소도 승인과 같은 회색지대(`CANCELING`)로 다루고, 한 스케줄러 주기에서 confirm 배치 → cancel 배치 → backlog gauge를 순차 처리합니다. `Payment.cancel()` 가드를 `CANCELING -> CANCELED`로 좁혀 `APPROVED` 직행을 금지했습니다(REVERT 없음).
- **cancel 크래시 갭(CANCELING 중간 상태) 해소**: PG 취소 성공 직후 커밋 전 크래시로 결제가 `APPROVED`로 남던 갭을, `APPROVED -> CANCELING`을 PG 호출 전에 커밋하는 방식으로 메웠습니다. 이제 취소 미확정은 `CANCELING`에 남아 보정이 `CANCELED`로 수렴합니다.
- **confirm 보정 환불을 트랜잭션 밖으로 분리**: 좌석 소실/데이터 불일치 환불 분기의 Toss cancel 호출을 보정 트랜잭션 밖으로 빼, **어떤 트랜잭션·행 락 안에서도 PG를 호출하지 않는** 구조로 통일했습니다(`PaymentRecoveryService.recover`가 apply 트랜잭션 전에 환불을 호출). 이전에는 환불이 보정 트랜잭션 안에서 실행됐습니다.
- **결정 규칙 정책 객체화(순수 함수)**: confirm은 `RecoveryPolicy.decide`, cancel은 `PaymentCancelPolicy.decide`로 결정 로직을 순수 함수로 추출해 트랜잭션·외부 호출과 분리했습니다(닫힌 고정 매트릭스라 전략 패턴까지는 가지 않고 메서드 추출 수준 유지).
- **보정 메트릭 노출(Micrometer)**: `payment_gray_zone_recovery_total`/`pg_failure_total`/`backlog`를 confirm/cancel 대칭으로 기록합니다(위 [메트릭](#메트릭-micrometer) 참고). `/actuator/health`와 `/actuator/prometheus`만 HTTP endpoint로 노출합니다. Backend는 Docker 내부 네트워크에서 Prometheus와 healthcheck가 접근하고, host port를 publish하지 않으며 Nginx도 `/actuator` 경로를 차단합니다. Endpoint exposure와 외부 네트워크 접근 통제는 별개입니다 ([Spring Boot Actuator endpoint exposure/security](https://docs.spring.io/spring-boot/reference/actuator/endpoints.html)).
- **소유자 검증(403)**: cancel 엔드포인트가 `@AuthenticationPrincipal Long userId`를 받아 `ReservationGroup.user.id`와 대조하고, 불일치 시 `ForbiddenAccessException` → `403`을 반환합니다. 검증은 `markCanceling` 트랜잭션 안에서 마킹 전에 수행합니다.
- **보정 스케줄러 건별 예외 격리**: confirm/cancel 배치 루프를 건별 try-catch로 감싸(`runRecoveryBatch`), 한 건의 실패(PG 오류·NPE·데이터 이상 등)가 배치 전체를 중단시키지 않도록 했습니다. 실패 건은 회색지대로 남아 다음 주기에 재시도되며 `log.error` + `recovery_total{outcome=batch_exception}`로 노출됩니다. 이 격리 전에는 한 건의 결정적 예외(poison pill)가 그 뒤 결제들을 영구히 방치할 수 있었습니다. 배치·게이지 갱신도 서로 독립 격리됩니다.
- **보정/만료 스케줄러 batch-size 제한**: 재기동 후 backlog가 한 번에 몰려 서버를 다시 압박하지 않도록, 결제 보정과 예약 만료 후보 조회를 한 주기당 설정된 개수로 제한했습니다.
- **Toss Payments timeout 명시**: 외부 PG 호출이 무한 대기하지 않도록 connect/read timeout을 설정했습니다. timeout은 결제 실패 확정이 아니라 결과 불명 상태로 보고, 기존 회색지대 조회/보정 흐름으로 수렴시킵니다.
- **연산별 PG Circuit Breaker**: 승인·조회·취소 회로를 분리하고, 승인 permit을 `CONFIRMING` 전이에 앞서 확보합니다. lookup 회로가 OPEN이면 보정 배치를 다음 주기로 넘기며, 일반 4xx는 외부 장애율에서 제외합니다. 자동 Retry는 추가하지 않았습니다.
- **관측성 패키지 분리**: `PaymentRecoveryMetrics`는 confirm/cancel 서비스가 함께 사용하는 `payment.application.observability` 패키지에 배치해 양방향 패키지 참조를 제거했습니다.

## 트레이드오프

1. **(수용) confirm 보정 APPROVE 결정 + apply 시점 좌석 유실 → 환불 최대 1주기(~60s) 지연.** 예전엔 같은 트랜잭션에서 즉시 환불했습니다. 근거: 돈은 PG가 보관하고, 좌석은 `CONFIRMING`이라 만료가 skip되어 이중 판매가 없습니다. 다음 주기에 `REFUND_THEN_FAIL`로 자가 치유합니다.
2. **(수용) cancel 미확정(timeout/5xx/불일치) → 예외 대신 `200` + `CANCELING` 유지.** 스케줄러가 `CANCELED`로 수렴시킵니다. `markCanceling`을 통과한 뒤에는 `APPROVED`로 복귀하지 않아 사용자의 취소 의도가 보존됩니다. 사전 검사(소유자/상태/`paymentKey`/[환불 마감](state-design.md#환불-마감-정책)) 실패만 예외를 던집니다.
3. **멱등키 배타성 불변식**: 한 결제는 CONFIRMING 계열(→환불→`FAILED`) 또는 APPROVED 계열(→취소→`CANCELED`) 중 하나만 타므로, `cancel:{id}`를 공유해도 충돌이 없습니다. 재취소 경로들끼리는 **반드시 동일 키**여야 동시 요청 레이스가 방어됩니다 — 키 프리픽스를 분리하면 안 됩니다.
4. **전액 취소 확정 기준**: PG 응답의 원결제 금액과 취소 가능 잔액을 검증합니다. `balanceAmount=0`인 전액 환불만 내부 취소로 확정하고, 잔액이 남으면 `CANCEL_REVIEW`로 격리하고 `BOOKED`를 유지해 좌석을 잘못 재판매하지 않습니다.
5. **gauge push 방식**: 스크레이프 시 DB 조회가 없다는 장점 대신, 스케줄러가 지속 실패하면 gauge가 stale해지는 단점이 있습니다(배치와 독립 격리로 완화).
6. **부분 인덱스 범위**: `idx_payments_gray_zone_status`는 회색지대·REVIEW 4개 상태만 담습니다(대부분 행인 `APPROVED`/`CANCELED`/`FAILED`는 인덱스에 없어 쓰기 비용이 전이 순간에만 생김). 대신 바인드 파라미터 조회(`countByStatus(:status)`)는 custom plan일 때만 인덱스를 쓰며, generic plan으로 바뀌면 인덱스 이전과 같은 Seq Scan으로 돌아갑니다(더 나빠지지 않음). 기본 `plan_cache_mode=auto`에서 custom plan이 유지되는 것을 실측했습니다.
7. **동기 취소 메트릭 미기록**: 메트릭 스코프가 "보정"이라 사용자 동기 취소는 카운터를 남기지 않습니다. 사용자 취소 볼륨은 backlog gauge로 간접 관측합니다.
8. **Circuit Breaker와 보정의 역할 분리**: 회로는 장애 중 신규 외부 호출을 줄이고, 중간 상태와 보정은 이미 시작된 결제의 최종 일관성을 담당합니다. 회로가 정합성 복구를 대신하지 않습니다.

## 관련 문서

- [상태 전이 설계](state-design.md)
- [PG 연동 클라이언트 트레이드오프](external-api-client-tradeoffs.md)
