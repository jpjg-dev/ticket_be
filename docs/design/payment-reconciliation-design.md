# PG 거래 대사(Spring Batch) 설계

> #101 1차(거래 대사). 정산 대사(`GET /v1/settlements`)는 2차 후보입니다.

## 목적

Toss(PG)와 우리 DB의 결제 상태가 어긋난 건을 **하루 단위로** 찾아 관리자에게 보여 줍니다. 실시간 보정 스케줄러(`CONFIRMING`/`CANCELING` 수렴)가 놓친 건, 관리자 종결 건, 웹훅이 없어 생길 수 있는 불일치를 잡는 마지막 안전망입니다.

- **자동 보정은 하지 않습니다.** 결제 상태 변경·환불 없이 결과 테이블과 로그만 남깁니다. 판정이 틀려도 돈이 움직이지 않게 하기 위해서입니다.

### 보정 스케줄러와의 차이 — 대사는 "검산"

보정은 **우리가 모른다고 알고 있는 건**(회색지대)을 마무리하고, 대사는 **우리가 안다고 믿는 건**이 맞는지 다른 경로로 다시 계산해 봅니다.

| | 보정 스케줄러 | 대사 배치 |
|---|---|---|
| 방향 | 우리 DB → Toss (건별 조회) | Toss → 우리 DB (그날 전체 거래 목록) |
| 대상 | `CONFIRMING`/`CANCELING` | 그날 모든 거래(이미 확정된 `APPROVED`/`FAILED`/`CANCELED` 포함) |
| 주기 | 짧은 주기(실시간에 가까움) | 하루 1회 |
| 하는 일 | 상태를 바꾼다(승인·실패·환불·검토 격리) | 바꾸지 않는다(불일치만 기록) |

보정만으로는 못 잡고 대사가 잡는 경우: 우리가 확정했는데 틀린 건(보정이 `FAILED`로 끝냈는데 Toss는 승인), 우리 밖에서 바뀐 건(Toss 관리 화면에서 직접 취소), 우리가 모르는 거래(`TOSS_ONLY`), 보정 로직 자체의 판단 오류. 보정이 정상이면 대사는 매일 "불일치 0건"을 보고하며, 그 0건이 장부가 맞다는 증거가 됩니다.

## 구조

```text
POST /api/v1/admin/payments/reconciliations/{targetDate}   (관리자, 동기 실행)
@Scheduled 매일 04:30 KST → 전날                             (payment.reconciliation.scheduler.*, prod 만 켬)
        |
PaymentReconciliationService ── JobLauncher.run(paymentReconciliationJob, targetDate)
        |
paymentReconciliationJob
|-- Step1 compareTossTransactionsStep (chunk)
|     Reader  TossTransactionItemReader      Toss GET /v1/transactions, startingAfter 커서로 페이지 읽기
|     Writer  TransactionReconciliationWriter 주문 조회 → 판정(PaymentReconciliationRule) → 결과 INSERT
`-- Step2 findOursOnlyPaymentsStep (tasklet)
      그날 승인·취소했는데 Toss 행이 없는 우리 결제 → OURS_ONLY INSERT ... SELECT
        |
payment_reconciliation_items (V13)  ── GET /api/v1/admin/payments/reconciliations/{targetDate} (불일치만)
```

| 패키지 | 클래스 |
| --- | --- |
| `payment.application.reconciliation` | Job 설정, Reader·Writer·Tasklet, 판정 규칙, 실행 서비스, 스케줄러, 설정 |
| `payment.application.port.out` | `PaymentGateway.getTransactions`, `PaymentGatewayTransaction` |
| `payment.infrastructure` | `TossPaymentClient.getTransactions`, `TossTransactionResponse`, `TossPaymentStatus.isPartialCanceled` |
| `payment.domain` | `PaymentReconciliationItem`(조회용 엔티티), 결과 enum, Repository(멱등 INSERT) |
| `payment.presentation` | `AdminPaymentReconciliationController` |

## 트랜잭션 경계 (핵심 규칙: 트랜잭션 안 외부 PG 호출 금지)

Spring Batch의 chunk Step은 기본적으로 "read N건 → write → 커밋"을 **한 트랜잭션**으로 묶습니다. Reader가 Toss를 부르면 DB 트랜잭션·커넥션을 잡은 채 최대 60초짜리 HTTP가 나갑니다(Toss 문서: 거래 조회는 최대 60초). 이를 피하려고 다음처럼 나눴습니다.

| 구간 | 트랜잭션 | 이유 |
| --- | --- | --- |
| Step1 chunk 트랜잭션 | `ResourcelessTransactionManager`(DB 없음) | Reader의 Toss 호출 동안 DB를 잡지 않습니다. 빈으로 등록하지 않아 일반 `@Transactional`의 기본 매니저는 그대로입니다. |
| Step1 Writer의 DB 작업 | `TransactionTemplate`(JPA)으로 chunk마다 짧게 | 주문 조회 + 결과 INSERT만 담고 외부 호출은 없습니다. |
| Step1 커서 저장 | JobRepository(자체 트랜잭션) | chunk가 끝날 때마다 `ExecutionContext`에 마지막 transactionKey를 저장합니다. |
| Step2 tasklet | JPA 트랜잭션 하나 | DB 안에서 끝나는 `INSERT ... SELECT` 두 번입니다. |

- **비용:** Writer 커밋과 커서 저장이 한 트랜잭션이 아니라서, 그 사이에 죽으면 재시작 때 마지막 chunk를 다시 읽을 수 있습니다. 결과 INSERT를 `(대상일, transactionKey)` 유니크 + `ON CONFLICT DO NOTHING`으로 멱등하게 만들어 중복이 남지 않게 했습니다.
- **고려한 대안:** Step을 "Toss를 읽어 임시 테이블에 저장"과 "비교"로 나누는 방법도 있습니다. 그래도 첫 Step의 Toss 호출 문제는 똑같이 남고 테이블만 하나 늘어서 쓰지 않았습니다.

## 판정 규칙 (`PaymentReconciliationRule`)

Toss 거래 한 행과 같은 `orderId`의 우리 결제를 비교합니다. 순서대로 보고, 앞에서 어긋나면 뒤는 보지 않습니다.

| 조건 | 결과 | 사유 |
| --- | --- | --- |
| 우리 주문 없음 | `TOSS_ONLY` | `ORDER_NOT_FOUND` |
| 결제키 다름(우리 결제키가 있을 때) | `STATUS_MISMATCH` | `PAYMENT_KEY_MISMATCH` |
| 승인 행(`DONE`) + 우리가 한 번도 승인되지 않음(`READY`/`CONFIRMING`/`FAILED`/`CONFIRM_REVIEW`) | `STATUS_MISMATCH` | `PG_APPROVED_BUT_NOT_APPROVED` |
| 승인 행 + 금액(VAT 포함 total) 다름 | `AMOUNT_MISMATCH` | `APPROVAL_AMOUNT_MISMATCH` |
| 부분 취소 행(`PARTIAL_CANCELED`) | `STATUS_MISMATCH` | `PARTIAL_CANCEL` (우리는 전액 취소만 함) |
| 취소 행(`CANCELED`) + 우리 `CANCELED` 아님 | `STATUS_MISMATCH` | `PG_CANCELED_BUT_NOT_CANCELED` |
| 취소 행 + 금액 다름 | `AMOUNT_MISMATCH` | `CANCEL_AMOUNT_MISMATCH` |
| 실패 행(`ABORTED`/`EXPIRED`) + 우리가 승인 이력 있음 | `STATUS_MISMATCH` | `PG_FAILED_BUT_APPROVED` |
| 진행 중 등(`READY`/`IN_PROGRESS`/`WAITING_FOR_DEPOSIT`/알 수 없음) | `STATUS_MISMATCH` | `UNSUPPORTED_PG_STATUS` |
| 그 외 | `MATCHED` | 행 종류별 |

- **승인 행의 기준:** 승인 행은 "그날 승인이 있었다"는 기록이라, 우리 결제가 지금 `CANCELING`/`CANCELED`/`CANCEL_REVIEW`여도 일치로 봅니다.
- **우리에만 있음(`OURS_ONLY`):** Step1이 그날 Toss 행을 모두 남긴 뒤 Step2가 판정합니다.
  - 그날 승인됐는데 그날 `DONE` 행이 없으면 `APPROVAL_NOT_IN_PG`입니다.
  - 그날 취소 확정됐는데 그날 취소 행이 없으면 `CANCEL_NOT_IN_PG`입니다.
  - 그래서 Toss 행이 없더라도 `MATCHED` 행까지 모두 결과 테이블에 남깁니다.
- **하루의 범위:** Toss에는 서비스 타임존(KST) 로컬 시각 `D 00:00:00 ~ D 23:59:59`를 보냅니다. 우리 결제는 `[D 00:00 KST, D+1 00:00 KST)`의 `approved_at`/`canceled_at`으로 고릅니다.

## Toss 거래 조회 API (확인한 문서)

- 문서: https://docs.tosspayments.com/reference#거래-조회 (Transaction 객체, `GET /v1/transactions`)
- 인증: https://docs.tosspayments.com/reference/using-api/authorization (`Authorization: Basic base64({SECRET_KEY}:)`)
- 문서에서 확인한 것:
  - `startDate`·`endDate`는 필수이며 `yyyy-MM-dd'T'HH:mm:ss` 형식입니다. 조회 기준은 거래 처리 시각(`transactionAt`)입니다.
  - `startingAfter`에는 transactionKey를 넘깁니다.
  - `limit`은 기본 100, 최대 5000입니다.
  - 응답은 Transaction 객체의 배열입니다.
  - 같은 paymentKey를 가진 거래 기록은 transactionKey로 구분합니다(승인·취소가 각각 한 행).
  - 거래 조회는 최대 60초가 걸릴 수 있어 타임아웃을 60초 이상으로 잡으라고 합니다.
- **실제 테스트 환경에서 확인(2026-12-06):** 테스트 키(`test_` 접두 확인, 값은 출력하지 않음)로 호출했습니다.
  - 테스트 가맹점은 거래내역을 **최대 3일까지만** 조회할 수 있습니다(`400 INVALID_DATE`). 대사 Job은 하루씩 조회하므로 영향이 없습니다.
  - 최근 3일 거래는 0건이었고, 전날 대사 Job은 `COMPLETED`(읽기 0건)로 끝났습니다. 빈 배열 파싱과 인증은 확인했지만, 실제 거래 행으로 판정을 검증하지는 못했습니다.
- 문서에 없어서 방어적으로 처리한 것:
  - **취소 행 `amount`의 부호:** 문서에 없어서 절대값으로 비교합니다.
  - **마지막 페이지 판정:** 문서에 없어서 "받은 건수 < limit이면 끝"으로 봅니다. limit과 같으면 한 번 더 요청하고, 빈 배열이 오면 끝냅니다.
  - **승인 후 취소된 결제의 승인 행 `status`:** 승인 행 자신의 상태(`DONE`)로 오는지 문서에 없습니다. 실제 데이터로 확인한 뒤 규칙을 다듬습니다.

## Spring Batch를 쓴 이유와 대안

| 방식 | 장점 | 단점 | 판단 |
| --- | --- | --- | --- |
| **Spring Batch (선택)** | 일 단위 실행 이력, 같은 파라미터(날짜) 재실행 방지, 실패 지점부터 재시작(`ExecutionContext` 커서), chunk 단위 커밋을 프레임워크가 제공합니다. | 메타 테이블 9개와 개념 학습 비용이 듭니다. | 사용자 결정(2026-12-06)입니다. 대사의 요구(이력·중복 방지·재시작)와 맞습니다. |
| `@Scheduled` + 실행 기록 테이블 | 가볍습니다. | 중복 방지·재시작·커서를 직접 만들어야 합니다. | 보정·만료(실시간·건별)는 이 방식을 유지합니다. |
| Quartz | cron·클러스터 잡 저장소를 줍니다. | 대사에 필요한 chunk·재시작 개념이 없고 테이블이 따로 필요합니다. | 쓰지 않았습니다. |
| db-scheduler | 가벼운 DB 기반 스케줄러입니다. | 페이지 읽기·재시작은 직접 만들어야 합니다. | 쓰지 않았습니다. |
| 외부 cron(호스트·K8s CronJob) | 앱 밖에서 트리거합니다. | 실행 이력·중복 방지는 여전히 앱이 맡아야 하고 배포 구성이 늘어납니다. | 쓰지 않았습니다. 필요하면 관리자 API를 호출하는 방식으로 붙일 수 있습니다. |

- **Boot 3 설정:**
  - `@EnableBatchProcessing`은 붙이지 않습니다. 붙이면 Boot 배치 자동 설정이 꺼집니다.
  - `spring.batch.job.enabled=false`로 기동 시 자동 실행을 끕니다. 이 Job은 날짜 파라미터가 필요하기 때문입니다.
  - `spring.batch.jdbc.initialize-schema=never`로 두고, 메타 테이블은 Flyway가 만듭니다.
- **같은 날짜 재실행:**
  - `COMPLETED`인 날짜를 다시 실행하면 `JobInstanceAlreadyCompleteException`이 나고, API는 409를 반환합니다.
  - `FAILED`인 날짜를 다시 실행하면 새 JobExecution으로 커서 다음부터 이어 읽습니다.
  - 오늘·미래 날짜는 거래가 아직 쌓이는 중이라 400으로 거부합니다.

## 다중 인스턴스

단일 인스턴스를 전제로 합니다. 인스턴스가 여럿이면 `@Scheduled`가 모든 인스턴스에서 울립니다. 같은 날짜의 이중 완료는 메타데이터(JobInstance 유니크)가 막지만, 트리거 자체는 #38(ShedLock)로 보정·만료·대기열 스케줄러와 함께 보호해야 합니다.

## 데이터 (V13)

- **Spring Batch 메타 테이블:** spring-batch-core 5.2.5의 `schema-postgresql.sql`을 그대로 옮겼습니다.
- **`payment_reconciliation_items`:** 대상일·Toss 거래 키·우리 결제·양쪽 상태와 금액·결과·사유를 담습니다.
  - 유니크 `(target_date, transaction_key)`: Toss 행을 멱등하게 남깁니다.
  - 유니크 `(target_date, payment_id, reason) WHERE result='OURS_ONLY'`: OURS_ONLY를 멱등하게 남깁니다.
  - 관리자 조회용 인덱스 `(target_date, result, id)`를 둡니다.

## 후보 (범위 밖)

- 정산 대사(`GET /v1/settlements`, 익일 데이터)
- 불일치 건수 지표·알림
- 관리자 조회 페이지네이션
- 결과 테이블 보존 기간 정리
