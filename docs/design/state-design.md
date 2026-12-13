# 상태 전이 설계

## 문서 목적

이 문서는 TicketLedger 백엔드가 좌석 선점, 예약 만료, 결제 승인, 결제 취소를 어떤 상태 전이 규칙으로 처리하는지 정리합니다.

이 프로젝트에서 중요한 지점은 "요청이 성공했는가"보다 **좌석, 예매, 결제 상태가 같은 결과로 수렴하는가**입니다. 그래서 기능별 로직보다 상태 전이와 금지 전이를 먼저 정의했습니다.

## 바로가기

- [핵심 문제](#핵심-문제)
- [상태 전이 한눈에 보기](#상태-전이-한눈에-보기)
- [좌석 상태](#좌석-상태)
- [예매 상태](#예매-상태)
- [결제 상태](#결제-상태)
- [상태 연동 규칙](#상태-연동-규칙)
- [설계 판단과 트레이드오프](#설계-판단과-트레이드오프)
- [검증 근거](#검증-근거)

## 핵심 문제

| 문제 | 상태 전이 기준 |
| --- | --- |
| 같은 좌석에 여러 사용자가 동시에 접근합니다. | 하나의 요청만 `AVAILABLE -> HELD`에 성공해야 합니다. |
| 여러 좌석을 한 번에 예매합니다. | 선택 좌석 전체가 가능할 때만 같은 `ReservationGroup`으로 묶어야 합니다. |
| 선점 후 결제하지 않는 사용자가 생깁니다. | 만료 시 `HELD -> AVAILABLE`, `PENDING -> EXPIRED`로 복구해야 합니다. |
| 결제 승인과 만료가 겹칠 수 있습니다. | 먼저 확정된 상태만 최종 결과로 남아야 합니다. |
| 외부 PG 응답이 불확실할 수 있습니다. | PG 조회 결과를 기준으로 내부 상태를 다시 수렴시켜야 합니다. |

## 상태 전이 한눈에 보기

| 대상 | 생성/선점 | 확정 | 실패/만료 | 취소 |
| --- | --- | --- | --- | --- |
| `Seat` | `AVAILABLE -> HELD` | `HELD -> BOOKED` | `HELD -> AVAILABLE` | `BOOKED -> AVAILABLE` |
| `ReservationGroup` | `PENDING` | `PENDING -> CONFIRMED` | `PENDING -> EXPIRED` | `CONFIRMED -> CANCELED` |
| `Reservation` | `PENDING` | `PENDING -> CONFIRMED` | `PENDING -> EXPIRED` | `CONFIRMED -> CANCELED` |
| `Payment` | `READY` | `READY -> CONFIRMING -> APPROVED` | `READY/CONFIRMING -> FAILED`, `CONFIRMING -> CONFIRM_REVIEW -> FAILED` | `APPROVED -> CANCELING -> CANCELED`, `CANCELING -> CANCEL_REVIEW -> CANCELED` |

## 좌석 상태

| 상태 | 의미 |
| --- | --- |
| `AVAILABLE` | 예매 가능한 좌석입니다. |
| `HELD` | 예약 그룹이 일시 선점한 좌석입니다. |
| `BOOKED` | 결제 승인까지 완료된 좌석입니다. |

좌석은 `AVAILABLE` 상태에서만 선택할 수 있습니다. 예매 오픈 전이면 좌석이 `AVAILABLE`이어도 예약 생성 단계에서 거부합니다.

금지 전이:

```text
BOOKED -> HELD
AVAILABLE -> BOOKED
```

## 예매 상태

`ReservationGroup`은 사용자가 한 번에 선택한 좌석 묶음이고, `Reservation`은 묶음 안의 좌석별 예매 row입니다.

| 상태 | 의미 |
| --- | --- |
| `PENDING` | 결제 대기 중입니다. |
| `CONFIRMED` | 결제 승인 후 예매가 확정됐습니다. |
| `CANCELED` | 결제 취소와 함께 예매가 취소됐습니다. |
| `EXPIRED` | 결제하지 않아 선점 시간이 만료됐습니다. |

금지 전이:

```text
CONFIRMED -> PENDING
EXPIRED -> CONFIRMED
CANCELED -> CONFIRMED
```

## 결제 상태

| 상태 | 의미 |
| --- | --- |
| `READY` | 결제 준비가 생성됐습니다. |
| `CONFIRMING` | 결제 승인을 시도해 PG 호출 단계에 진입했습니다. 승인 결과는 아직 미확정입니다. |
| `APPROVED` | PG 승인까지 완료됐습니다. |
| `FAILED` | 결제 실패 또는 만료로 실패 처리됐습니다. |
| `CANCELING` | 승인된 결제 취소를 시작해 PG 취소 호출 단계에 진입했습니다. 취소 결과는 아직 미확정입니다. |
| `CANCELED` | 승인된 결제가 취소됐습니다. |
| `CONFIRM_REVIEW` | 승인 보정이 판단하지 못해(orderId 불일치, 알 수 없는 PG 상태, PG 승인 금액·통화 불일치) 격리됐습니다. 좌석 `HELD`를 유지하고 자동 보정·만료에서 빠지며 관리자 종결만 기다립니다. |
| `CANCEL_REVIEW` | 취소 보정이 판단하지 못해(응답 불일치, 전액 환불 미확인, 알 수 없는 PG 상태) 격리됐습니다. 좌석 `BOOKED`를 유지하고 관리자 종결만 기다립니다. |

**결제 성공 인정 시점과 좌석 보류 유효(#88):**

- **결제 성공 인정 시점:** 승인 요청 진입(`READY -> CONFIRMING`)입니다.
  - 진입 전에 보류 시간(`expiresAt`)이 지났으면 승인을 거절합니다(`PaymentConfirmValidator`). 돈이 빠지기 전이라 환불이 필요 없습니다.
  - 진입 뒤에는 보류 시간이 지나도 좌석을 보호하고, PG 결과로 결론 냅니다. `DONE`이고 금액·통화가 일치하면 승인합니다.
- **좌석 보류 유효:** 그룹 `PENDING` + 예약 전부 `PENDING` + 좌석 전부 `HELD`입니다. 보류 시간은 보지 않습니다.
  - 단일 출처는 `ReservationGroup.isSeatHoldIntact`입니다. 정상 승인(`applyApproved`)과 보정(스냅샷, APPROVE 재검증)이 같은 함수를 씁니다.
  - 만료 스케줄러는 `CONFIRMING`·`CONFIRM_REVIEW` 그룹을 건너뜁니다(`PaymentStatus.blocksReservationExpiry`). 그래서 진입 뒤 좌석은 시간으로 풀리지 않습니다.
  - 세 경로가 같은 입력에 같은 판단을 내리는지는 `SeatHoldPolicyConsistencyTest`가 확인합니다.

`CONFIRMING`, `CANCELING`과 보정 스케줄러는 현재 코드에 반영되어 있습니다. 결제 승인과 취소는 모두 PG 호출 전후로 트랜잭션을 나누고, `CONFIRMING`/`CANCELING`을 장애 복구 기준이 되는 중간 상태로 사용합니다. 두 상태는 모두 "외부 호출을 시도했지만 결과가 아직 확정되지 못한" 회색지대이며, 보정 스케줄러가 각각 `APPROVED`(또는 `FAILED`)/`CANCELED`로 수렴시킵니다.

### 전이 규칙

```text
READY -> CONFIRMING       // confirm 진입 시 PG 호출 전에 중간 상태를 먼저 커밋
CONFIRMING -> APPROVED    // PG 승인 + 내부 상태 확정
CONFIRMING -> FAILED      // PG 미승인 확인 (보정 또는 재진입 시)
READY -> FAILED           // 결제를 시도하지 않은 채 만료
APPROVED -> CANCELING     // 취소 진입 시 PG 취소 호출 전에 중간 상태를 먼저 커밋
CANCELING -> CANCELED     // PG 취소 확인 + 내부 상태 확정
CONFIRMING -> CONFIRM_REVIEW // 보정 HOLD_MANUAL: 락 + 재확인 후 격리(PG 재조회 중단)
CANCELING -> CANCEL_REVIEW   // 보정/동기 취소 HOLD_MANUAL: 락 + 재확인 후 격리
CONFIRM_REVIEW -> FAILED     // 관리자 resolve(PG 미호출)
CANCEL_REVIEW -> CANCELED    // 관리자 resolve(PG 미호출, 환불은 토스 콘솔에서 선처리)
```

금지 전이:

```text
APPROVED / FAILED / CANCELED -> CONFIRMING
CONFIRMING -> READY
CANCELING -> APPROVED       // 취소 의도 마킹 후 승인 복귀 없음(REVERT 없음)
CANCELING -> FAILED
CANCELED -> *               // 취소 완료는 종단 상태
CONFIRM_REVIEW / CANCEL_REVIEW -> CONFIRMING / CANCELING   // 자동 보정 대상으로 되돌리지 않음
CONFIRM_REVIEW -> APPROVED                                // 관리자 수동 승인 없음(범위 밖)
```

도메인 가드(`Payment`):

| 메서드 | 허용 상태 | 결과 |
| --- | --- | --- |
| `confirming()` | `READY` | `CONFIRMING` |
| `approve()` | `CONFIRMING` | `APPROVED` |
| `fail()` | `READY` 또는 `CONFIRMING` | `FAILED` |
| `startCanceling()` | `APPROVED` | `CANCELING` |
| `cancel()` | `CANCELING` | `CANCELED` |
| `holdForConfirmReview()` | `CONFIRMING` | `CONFIRM_REVIEW` |
| `holdForCancelReview()` | `CANCELING` | `CANCEL_REVIEW` |
| `failFromReview()` | `CONFIRM_REVIEW` | `FAILED` |
| `cancelFromReview()` | `CANCEL_REVIEW` | `CANCELED` |

### `CONFIRMING` 도입 이유

PG 승인(돈이 빠짐)과 내부 상태 확정은 하나의 트랜잭션으로 묶을 수 없습니다. confirm 진입 시 `READY -> CONFIRMING`을 **PG 호출 전에 먼저 커밋**해 두면, PG 호출 이후 커밋 실패나 프로세스 종료가 발생해도 결제가 `CONFIRMING`에 남습니다. 따라서 "승인을 시도했지만 확정되지 못한" 결제를 식별할 수 있고, 이 `CONFIRMING` row가 보정 스케줄러의 처리 대상이 됩니다.

### confirm 재진입 정책

이미 `CONFIRMING`인 결제에 confirm 요청이 다시 들어오면(사용자 재시도 또는 이전 요청 중단), 처음 요청과 **같은 `paymentKey`일 때만** 같은 `orderId` 기반 멱등키로 PG confirm을 다시 호출해 한 방향으로 수렴시킵니다. PG confirm 응답을 받지 못한 경우에는 `paymentKey`로 PG 상태를 재조회합니다.

다른 `paymentKey`로 들어온 재진입은 PG를 호출하지 않고 `409`로 거절하며, 진행 중인 승인은 그대로 둡니다(#105). 처음 요청한 키는 `CONFIRMING` 진입과 함께 `requested_payment_key`에 저장합니다. V14 전에 `CONFIRMING`이 된 행은 저장된 키가 없어 재진입을 모두 거절하고 보정에 맡깁니다.

| PG 확인 결과 | 좌석 | 결과 |
| --- | --- | --- |
| `DONE` + 금액·통화 일치 | 보류 유효(그룹·예약 `PENDING`, 좌석 `HELD`). 보류 시간이 지났어도 해당 | `CONFIRMING -> APPROVED` |
| `DONE` + 금액·통화 일치 | 실제로 `HELD`가 아님. 진입 뒤에는 만료에서 보호되므로 정상 흐름에선 없는 방어 분기 | 정상 승인은 확정하지 않고 `CONFIRMING` 유지. 보정이 환불 후 `CONFIRMING -> FAILED` |
| `DONE` + 금액·통화 불일치 | - | 자동 환불 없이 `CONFIRMING -> CONFIRM_REVIEW`(`PG_AMOUNT_MISMATCH`), 좌석 `HELD` 유지 |
| 미승인 | - | `CONFIRMING -> FAILED` |
| 존재하지 않는 결제로 확정 | - | `CONFIRMING -> FAILED` + 좌석 release |
| 다른 주문의 결제 | - | 우리 결제만 `CONFIRMING -> FAILED` + 좌석 release. 그 결제는 취소·환불하지 않음 |
| 불명 | - | 보류, 보정 스케줄러가 이후 처리 |

"진행 중"으로 일정 시간 결제를 잠그는 방식은 사용자를 불필요하게 대기시키므로 채택하지 않았습니다. 대신 PG 호출 중에는 DB 락을 오래 잡지 않고, 이후 재조회와 보정으로 수렴시킵니다.

승인된 결제만 취소할 수 있습니다. `FAILED` 또는 `CANCELED` 결제는 다시 `APPROVED`로 되돌리지 않습니다.

### `CANCELING` 도입 이유

취소도 승인과 같은 회색지대입니다. PG 취소(돈이 돌아감)와 내부 상태 확정은 하나의 트랜잭션으로 묶을 수 없습니다. 취소 진입 시 `APPROVED -> CANCELING`을 **PG 취소 호출 전에 먼저 커밋**해 두면, 이후 커밋 실패나 프로세스 종료가 발생해도 결제가 `CANCELING`에 남습니다. 이 중간 상태는 두 가지를 보장합니다.

- **사용자의 취소 의도를 보존합니다.** `CANCELING`을 통과한 결제는 어떤 경로로도 `APPROVED`로 되돌아가지 않습니다(REVERT 없음). 탈출구는 `CANCELED`(또는 판단 불가 시 `CANCEL_REVIEW` 격리 후 관리자 종결)뿐입니다.
- **보정 대상을 식별할 수 있습니다.** "취소를 시도했지만 확정되지 못한" 결제를 `CANCELING` row로 남겨 보정 스케줄러가 처리하게 합니다.

`CONFIRMING`이 "승인 시도 후 미확정"이라면 `CANCELING`은 "취소 시도 후 미확정"으로, 두 회색지대는 대칭입니다.

### 환불 마감 정책

공연 시작 **5분 전부터**(정확히 5분 전 포함) 사용자의 환불을 받지 않습니다(#107). 공연이 시작된 뒤에도 마찬가지입니다. 상태를 바꾸거나 PG를 호출하기 전에 `409`와 "공연 시작 5분 전부터는 환불할 수 없습니다."로 거절합니다.

- 규칙은 `RefundDeadlinePolicy` 한 곳에 있고, 시간은 `payment.cancel.refund-cutoff-before-start`(기본 `5m`)로 정합니다. 공연 시각은 `app.time.service-zone`의 벽시계로 해석합니다.
- 사용자가 새로 시작하는 `APPROVED -> CANCELING`에만 적용합니다. 이미 `CANCELING`인 취소의 재진입, 보정 스케줄러의 재취소, 승인 보정의 환불, 관리자 종결, `CANCELED` 멱등 응답에는 적용하지 않습니다. 마감 전에 받은 취소가 중간에 멈추면 돈과 좌석이 어긋나기 때문입니다.

### 취소 재진입 정책

이미 `CANCELING`인 결제에 취소 요청이 다시 들어오면(사용자 재시도, 보정 재취소, confirm 보정의 환불), 거부하지 않고 **추가 마킹 없이** 같은 멱등키 `"cancel:" + paymentId`로 PG 취소를 다시 호출해 한 방향으로 수렴시킵니다. PG 취소 응답을 받지 못하면 `paymentKey`로 PG 상태를 재조회합니다.

| PG 확인 결과 | 결과 |
| --- | --- |
| 취소됨 + paymentKey·원결제 금액·통화 일치 + `balanceAmount=0` | `CANCELING -> CANCELED` + 좌석 release |
| `PARTIAL_CANCELED` + 취소 가능 잔액 존재 | 자동 처리 안 함, `CANCEL_REVIEW`로 격리, `BOOKED` 유지(관리자 종결) |
| 아직 승인(`DONE`) + paymentKey·원결제 금액·통화 일치 | 재취소 발행, `CANCELING` 유지 |
| 응답값 불일치 또는 잔액 불명 | 자동 처리 안 함, `CANCEL_REVIEW`로 격리(관리자 종결) |
| 미확정(timeout·5xx) | 보류, 보정 스케줄러가 이후 처리 |

취소 요청 자체는 확정 응답을 강제하지 않습니다. 확정되지 않으면 예외 대신 `CANCELING` 상태를 반환하고, 스케줄러가 `CANCELED`로 수렴시킵니다. 다만 취소 시작 전 사전 검사(소유자 검증, 상태 검증, `paymentKey` 존재, [환불 마감](#환불-마감-정책))에 실패하면 마킹 없이 예외를 던집니다.

> 스키마: `payments.status`의 CHECK 제약(`payments_status_check`)과 회색지대 진입 시각 `confirming_at`/`canceling_at`, 수동 확인 사유 `review_reason`은 기준 스키마 `V1__init_schema.sql`의 결제 절에 정의돼 있습니다(2026-11-30 Flyway 이력 통합).

## 상태 연동 규칙

| 상황 | `Payment` | `ReservationGroup` | `Reservation` | `Seat` |
| --- | --- | --- | --- | --- |
| 예약 생성 | - | `PENDING` | `PENDING` | `HELD` |
| 결제 준비 | `READY` | `PENDING` 유지 | `PENDING` 유지 | `HELD` 유지 |
| 결제 승인 진행 | `READY -> CONFIRMING` | `PENDING` 유지 | `PENDING` 유지 | `HELD` 유지 |
| 결제 승인 | `CONFIRMING -> APPROVED` | `CONFIRMED` | `CONFIRMED` | `BOOKED` |
| 예약 만료 | `READY -> FAILED` | `EXPIRED` | `EXPIRED` | `AVAILABLE` |
| 결제 취소 진행 | `APPROVED -> CANCELING` | `CONFIRMED` 유지 | `CONFIRMED` 유지 | `BOOKED` 유지 |
| 결제 취소 | `CANCELING -> CANCELED` | `CANCELED` | `CANCELED` | `AVAILABLE` |
| 승인 수동 확인 격리 | `CONFIRMING -> CONFIRM_REVIEW` | `PENDING` 유지 | `PENDING` 유지 | `HELD` 유지 |
| 승인 수동 확인 종결 | `CONFIRM_REVIEW -> FAILED` | `EXPIRED` | `EXPIRED` | `AVAILABLE` |
| 취소 수동 확인 격리 | `CANCELING -> CANCEL_REVIEW` | `CONFIRMED` 유지 | `CONFIRMED` 유지 | `BOOKED` 유지 |
| 취소 수동 확인 종결 | `CANCEL_REVIEW -> CANCELED` | `CANCELED` | `CANCELED` | `AVAILABLE` |

PG 승인/취소 요청 후 서버가 응답을 받지 못한 경우에는 `paymentKey` 조회 결과를 기준으로 내부 상태를 확정합니다. 응답을 받지 못한 채 커밋 실패나 프로세스 종료가 발생하면 결제가 `CONFIRMING`에 남고, 보정 스케줄러가 저장해 둔 `paymentKey`로(키가 없는 기존 행은 `orderId`로) PG를 재조회해 위 [confirm 재진입 정책](#confirm-재진입-정책)과 같은 기준으로 수렴시킵니다. 자세한 설계는 [결제 장애 복구 설계](payment-failure-recovery-design.md)를 참고하세요.

현재 구현에서 승인 보정 대상은 오래된 `CONFIRMING`, 취소 보정 대상은 오래된 `CANCELING` 결제입니다. `CONFIRMING`의 PG 조회 결과가 `DONE`이고 좌석 보류가 유효하며(보류 시간은 보지 않음) 금액·통화가 일치하면 내부 상태를 `APPROVED/CONFIRMED/BOOKED`로 확정합니다. PG는 `DONE`이지만 좌석이 실제로 `HELD`가 아니면 환불 후 실패 상태로 정리합니다(방어 분기). 존재하지 않는 결제키로 확정되거나 다른 주문의 결제키면 우리 결제만 실패 상태로 정리합니다. 금액·통화 불일치, 키가 없는 기존 행의 `orderId` 불일치, 알 수 없는 PG 상태는 자동 처리하지 않고 `CONFIRM_REVIEW`로 격리합니다. 또한 confirm 요청 처리 중 회색지대로 실패하면 컨트롤러가 같은 보정 로직을 동기로 1회 시도하고, 확정되지 않으면 `CONFIRMING`으로 두어 스케줄러에 위임합니다.

결제 취소도 대칭입니다. 취소 시작 시 `APPROVED -> CANCELING` 중간 상태를 PG 취소 호출 전에 먼저 커밋하고, PG 취소가 확인되면 `CANCELING -> CANCELED`로 확정하면서 예매·좌석을 함께 정리합니다. `CANCELING`인 동안에는 `ReservationGroup=CONFIRMED`, `Seat=BOOKED`를 유지하므로, 만료 스케줄러는 이 예약을 만료 대상(예매 `PENDING` + 결제가 `CONFIRMING`이 아님)으로 보지 않아 좌석을 풀지 않습니다. 따라서 `CANCELING`이 오래 남아도 이중 판매나 돈 손실은 발생하지 않고, 보정 스케줄러가 `CANCELED`로 수렴시킵니다. 마이페이지 결제 내역에는 `APPROVED`, `CANCELING`, `CANCEL_REVIEW`(취소 확인 중), `CANCELED`가 노출됩니다. 만료 후보와 만료 트랜잭션은 `CONFIRMING`과 함께 `CONFIRM_REVIEW` 결제 그룹도 건너뜁니다. 판단 불가 건의 좌석을 시간 기준으로 풀면 결제는 됐는데 좌석이 재판매되는 이중 판매가 생기기 때문입니다.

## 설계 판단과 트레이드오프

| 판단 | 선택하지 않은 대안 | 이유 |
| --- | --- | --- |
| 예매를 `ReservationGroup` 기준으로 묶었습니다. | 좌석마다 독립 결제를 생성하는 방식 | 다중 좌석 예매에서 부분 성공을 만들지 않기 위해서입니다. |
| 좌석 상태는 캐시하지 않습니다. | 좌석 상태를 Redis나 로컬 캐시에 저장하는 방식 | 예약, 만료, 결제 취소가 모두 좌석 상태를 바꾸므로 캐시 동기화 비용이 커집니다. |
| 만료 정리는 스케줄러가 전담합니다. | 좌석 조회마다 회차별 만료를 먼저 처리하는 방식 | 조회마다 만료 후보 SELECT가 실행되는 비용을 없애기 위해서입니다. 만료 후 재판매까지 스케줄러 주기(운영 1분)만큼의 지연을 허용하고, 가장 오래 만료된 그룹부터 처리합니다. 결제 준비·승인·보정은 각자 `expiresAt`을 검사하므로 정합성은 유지됩니다. |
| 만료 후보에서 `CONFIRMING` 결제 그룹을 제외합니다. | 후보로 가져온 뒤 트랜잭션 안에서만 건너뛰는 방식 | 건너뛴 그룹이 매 주기 페이지 앞자리를 차지해 다른 만료 그룹을 막지 않도록 하기 위해서입니다. 조회 직후 경합은 트랜잭션 안 재확인이 계속 막습니다. |
| 결제 승인·취소 중간 상태로 `CONFIRMING`/`CANCELING`을 둡니다. | PG 호출 동안 DB 락을 계속 잡는 방식 | 외부 호출 시간을 트랜잭션 밖으로 빼면서 크래시 이후 보정할 상태를 남기기 위해서입니다. 취소도 승인과 같은 회색지대라 대칭 구조로 둡니다. |
| 판단 불가 건을 `CONFIRM_REVIEW`/`CANCEL_REVIEW`로 격리하고 관리자가 종결합니다. | 시간 기반 자동 만료·자동 실패, 또는 `CONFIRMING`/`CANCELING` 유지 후 매 주기 재조회 | 돈이 빠졌는지 모르는 건을 자동으로 풀면 이중 판매가 생기고, 그대로 두면 매 주기 같은 PG 재조회와 보류가 반복됩니다. 상태를 둘로 나눠 상태만 보고 종결 결과(실패 vs 취소 완료)가 정해지게 했습니다. |
| 화면 표시 상태는 프론트에서 계산합니다. | 백엔드가 `displayStatus`를 내려주는 방식 | `UPCOMING`, `NOW_SHOWING`, `ENDED`는 도메인 정합성이 아니라 화면 표시값이기 때문입니다. |
| 좌석 ID 순서로 Redis 락을 즉시 획득하고 `Seat.version`으로 최종 충돌을 검출합니다. | 정상 경로에서 DB 비관적 락 대기 | 같은 좌석의 대기자를 DB 커넥션 밖에서 거부해 Hikari 고갈을 줄입니다. Redis 락이 작업 중 만료되거나 보호가 사라져도 `@Version`이 늦은 커밋을 거부하며 서버 자동 재시도는 하지 않습니다. Redis 장애·회로 OPEN 시에는 DB로 우회하지 않고 `503` + `Retry-After`로 응답합니다(#95). |

## DB 값 제약 (V8)

상태 전이 규칙은 도메인 메서드가 맡고, DB는 저장 가능한 값의 범위만 막습니다(`V8__add_domain_checks_and_email_normalization.sql`).

| 대상 | 제약 |
| --- | --- |
| `users` | `role`·`status` CHECK. 이메일 소문자 CHECK(`email = lower(email)`) |
| `seats` | `status` CHECK, `price >= 0` |
| `schedules` | `end_at > start_at` |
| `reservation_groups`, `reservations` | `status` CHECK. 예매 묶음은 `expires_at > created_at`(V9, 보류 시간 > 0) |
| `payments` | `amount > 0`. 0원 결제는 PG 승인 대상이 아닙니다. `Payment` 생성자가 먼저 0원 이하를 거절해 400으로 응답합니다(좌석 가격은 0 이상 허용, 무료석 결제 흐름은 없음). |
| `payment_outbox_events` | `payload_hash` NOT NULL. 엔티티 생성 시에도 null이면 바로 실패합니다. |
| 결제 감사(`payment_manual_resolution_audit`) | `payment_id` → `payments(id)` FK. `admin_user_id`에는 걸지 않습니다. 관리자 계정과 감사 보존을 분리하기 위해서입니다. (`payment_outbox_requeue_audit`은 #98의 V12에서 삭제) |

- **CHECK 목록 유지:** 상태 CHECK 값은 Java enum의 STRING 저장값과 같아야 합니다. enum을 바꾸고 마이그레이션을 빠뜨리면 `DomainCheckConstraintMigrationTest`가 실패합니다.
- **이메일 정규화:**
  - 저장(생성자)과 가입 중복 확인·로그인 조회가 모두 `User.normalizeEmail`(trim + `toLowerCase(Locale.ROOT)`)을 거칩니다. 사용자는 대소문자를 자유롭게 입력합니다.
  - 앞뒤 공백: API 요청은 `@Email` 검증에서 400이 됩니다. trim은 서비스를 직접 부르는 경로(시드·내부 호출)를 위한 방어입니다.
  - 비ASCII 문자: Java와 PostgreSQL의 소문자 변환이 다를 수 있어 정규화는 ASCII 이메일을 전제로 합니다.
  - 동시 가입: 같은 이메일 요청은 사전 확인을 함께 통과해도 유니크(`users_email_key`) 위반에서 갈립니다. 이 제약 위반만 409로 바꾸고, 다른 무결성 위반은 그대로 올립니다.

운영 DB에 적용하기 전에 아래 쿼리가 모두 `0`인지 확인합니다.

```sql
SELECT COUNT(*) FROM (SELECT lower(trim(email)) FROM users GROUP BY 1 HAVING COUNT(*) > 1) duplicated;
SELECT COUNT(*) FROM users WHERE email !~ '^[!-~]+
SELECT COUNT(*) FROM payments WHERE amount <= 0;
SELECT COUNT(*) FROM schedules WHERE end_at <= start_at;
SELECT COUNT(*) FROM seats WHERE price < 0;
SELECT COUNT(*) FROM payment_outbox_events WHERE payload_hash IS NULL;
SELECT COUNT(*) FROM payment_manual_resolution_audit a WHERE NOT EXISTS (SELECT 1 FROM payments p WHERE p.id = a.payment_id);
SELECT COUNT(*) FROM payment_outbox_requeue_audit a WHERE NOT EXISTS (SELECT 1 FROM payments p WHERE p.id = a.payment_id);
```

- **첫 번째 쿼리:** 대소문자만 다른 중복 계정을 찾습니다. `0`이 아니면 V8의 정규화 UPDATE가 유니크 위반으로 실패합니다. 어느 계정을 남길지는 사람이 정합니다.
- **두 번째 쿼리:** 비ASCII·제어문자가 섞인 이메일을 찾습니다. 이런 행은 Java와 DB의 정규화 결과가 달라 로그인이 안 될 수 있습니다.
- **적용 시 잠금:** V8은 한 트랜잭션에서 여러 테이블에 CHECK·NOT NULL·FK를 걸며 전체를 스캔합니다. 적용 중에는 해당 테이블 쓰기가 멈추므로 앱을 내린 뒤 적용합니다. 무중단이 필요해지면 `NOT VALID` 후 `VALIDATE CONSTRAINT`로 나눕니다.

## 검증 근거

- 겹치는 좌석 묶음 동시 요청에서 하나의 `ReservationGroup`만 성공했습니다.
- 다중 좌석 예매에서 부분 성공 예매 그룹 `0`을 확인했습니다.
- 결제 승인 후 `Payment=APPROVED`, `ReservationGroup=CONFIRMED`, `Reservation=CONFIRMED`, `Seat=BOOKED` 상태 불일치 `0`을 확인했습니다.
- PG 조회 결과가 `DONE`이고 좌석이 아직 `HELD`인 오래된 `CONFIRMING` 결제가 승인 상태로 수렴하는 것을 확인했습니다.
- PG 조회 결과가 `DONE`이지만 좌석이 실제로 `HELD`가 아닌 경우(정상 흐름에선 없는 방어 분기) 환불 후 실패 상태로 정리되는 것을 확인했습니다. 이때 우리 예약이 이미 끝났으면 다른 예약의 좌석 보류는 건드리지 않습니다.
- 결제 취소 후 좌석이 다시 `AVAILABLE`로 복구되는 흐름을 확인했습니다.
- 인기 공연 E2E 부하 테스트 후 중복 활성 좌석 배정 `0`, 부분 성공 그룹 `0`, 상태 불일치 `0`을 확인했습니다.

관련 문서:

- [동시성 검증](../testing/concurrentTest.md)
- [성능 개선 요약](../performance/performance-e2e-optimization-summary.md)
- [성능 테스트 전략](../performance/performance-test-strategy.md)
;
SELECT COUNT(*) FROM users WHERE role NOT IN ('ROLE_ADMIN', 'ROLE_USER') OR status NOT IN ('ACTIVE', 'DORMANT', 'WITHDRAWN');
SELECT COUNT(*) FROM seats WHERE status NOT IN ('AVAILABLE', 'HELD', 'BOOKED');
SELECT COUNT(*) FROM reservation_groups WHERE status NOT IN ('PENDING', 'CONFIRMED', 'CANCELED', 'EXPIRED');
SELECT COUNT(*) FROM reservations WHERE status NOT IN ('PENDING', 'CONFIRMED', 'CANCELED', 'EXPIRED');
SELECT COUNT(*) FROM reservation_groups WHERE expires_at <= created_at; -- V9
SELECT COUNT(*) FROM payments WHERE amount <= 0;
SELECT COUNT(*) FROM schedules WHERE end_at <= start_at;
SELECT COUNT(*) FROM seats WHERE price < 0;
SELECT COUNT(*) FROM payment_outbox_events WHERE payload_hash IS NULL;
SELECT COUNT(*) FROM payment_manual_resolution_audit a WHERE NOT EXISTS (SELECT 1 FROM payments p WHERE p.id = a.payment_id);
SELECT COUNT(*) FROM payment_outbox_requeue_audit a WHERE NOT EXISTS (SELECT 1 FROM payments p WHERE p.id = a.payment_id);
```

- 첫 번째 쿼리는 대소문자만 다른 중복 계정입니다. `0`이 아니면 V8의 정규화 UPDATE가 유니크 위반으로 실패합니다. 어느 계정을 남길지는 사람이 정합니다.

## 검증 근거

- 겹치는 좌석 묶음 동시 요청에서 하나의 `ReservationGroup`만 성공했습니다.
- 다중 좌석 예매에서 부분 성공 예매 그룹 `0`을 확인했습니다.
- 결제 승인 후 `Payment=APPROVED`, `ReservationGroup=CONFIRMED`, `Reservation=CONFIRMED`, `Seat=BOOKED` 상태 불일치 `0`을 확인했습니다.
- PG 조회 결과가 `DONE`이고 좌석이 아직 `HELD`인 오래된 `CONFIRMING` 결제가 승인 상태로 수렴하는 것을 확인했습니다.
- PG 조회 결과가 `DONE`이지만 좌석이 실제로 `HELD`가 아닌 경우(정상 흐름에선 없는 방어 분기) 환불 후 실패 상태로 정리되는 것을 확인했습니다. 이때 우리 예약이 이미 끝났으면 다른 예약의 좌석 보류는 건드리지 않습니다.
- 결제 취소 후 좌석이 다시 `AVAILABLE`로 복구되는 흐름을 확인했습니다.
- 인기 공연 E2E 부하 테스트 후 중복 활성 좌석 배정 `0`, 부분 성공 그룹 `0`, 상태 불일치 `0`을 확인했습니다.

관련 문서:

- [동시성 검증](../testing/concurrentTest.md)
- [성능 개선 요약](../performance/performance-e2e-optimization-summary.md)
- [성능 테스트 전략](../performance/performance-test-strategy.md)
