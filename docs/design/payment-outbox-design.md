# 결제 Transactional Outbox 설계

## 목적

결제 승인·취소가 확정될 때 그 사실을 상태 전이와 같은 트랜잭션에 이벤트 행으로 남깁니다. 현재 이 Outbox 테이블은 **결제 확정 감사 로그**입니다. 예전에는 이 행을 Kafka로 발행해 감사 Consumer가 별도 테이블에 적재했지만, #98에서 Kafka 파이프라인을 걷어냈습니다(아래 "Kafka 감사 파이프라인 도입과 제거").

## 이벤트 계약

초기 이벤트는 `PaymentApproved.v1`, `PaymentCanceled.v1` 두 종류로 제한합니다. `CONFIRMING`과 `CANCELING`은 회색지대이므로 최종 이벤트를 만들지 않습니다.

공통 payload:

```text
eventId
eventType
eventVersion
paymentId
orderId
reservationGroupId
userId
totalAmount
currency
occurredAt
source: NORMAL | RECOVERY
```

외부 PG의 `paymentKey`는 감사에 필요하지 않고 노출 위험이 있으므로 제외합니다. `payload_hash`는 정규화 JSON의 SHA-256으로, 행 내용이 바뀌지 않았는지 대조하는 무결성 값입니다.

`userId`는 감사용 내부 식별자입니다. `source`는 정상·보정·관리자 경로를 구분하는 감사 메타데이터입니다.

## 원자성 경계

다음 상태 전이와 Outbox INSERT를 같은 로컬 DB 트랜잭션으로 처리합니다.

```text
CONFIRMING -> APPROVED + PaymentApproved.v1
CANCELING  -> CANCELED + PaymentCanceled.v1
```

정상 처리와 보정 처리 모두 같은 원칙을 적용합니다. Outbox 직렬화나 INSERT가 실패하면 결제·예매·좌석 상태 전이도 함께 롤백합니다. PG가 이미 성공했다면 기존 `CONFIRMING` 또는 `CANCELING` 회색지대를 유지하고 보정 경로가 최종 상태와 Outbox를 함께 다시 확정합니다.

## Kafka 감사 파이프라인 도입과 제거 (#98, 2026-12-06)

### 넣었던 것

- DB Polling Relay(paymentId별 선두 이벤트 claim, lease fencing, 재시도·backoff·`HOLD_MANUAL` 격리)와 Kafka Publisher
- 감사 Consumer + 소비자별 Inbox(중복 판정) + `payment_event_audit` 적재, DLT, 보존 정리 스케줄러
- `HOLD_MANUAL` 재진입 관리자 API와 requeue 감사 테이블, backlog·lease·발행 메트릭

넣은 이유: 결제 확정 이후의 감사·알림·통계 같은 후처리를 요청 트랜잭션에서 떼어 내고, 이중 쓰기 없이 at-least-once로 전달하는 구조를 미리 갖추기 위해서였습니다.

### 걷어낸 이유

- Kafka의 유일한 소비자가 **같은 프로세스에서 같은 DB의 `payment_event_audit`에 INSERT만** 했습니다. 감사 테이블은 중복 판정 외에 읽는 곳이 없었습니다.
- 상태 전이와 같은 트랜잭션에 남는 Outbox 행이 이미 감사 로그 역할을 합니다. 같은 내용을 Kafka를 거쳐 한 번 더 적는 것은 장애 지점(브로커·Relay·Consumer·DLT)만 늘렸습니다.
- 알림·통계·정산 같은 실제 두 번째 소비자가 없었고, 단일 인스턴스 포트폴리오 범위에서는 운영·인프라 비용이 이득보다 컸습니다.

### 남긴 것

- `PaymentEventOutbox.append`와 그 호출 위치·트랜잭션(정상·보정 승인, 정상·보정 취소, 관리자 종결). 원자성 규칙은 위 "원자성 경계" 그대로입니다.
- `payment_outbox_events` 테이블(감사 로그 컬럼만). V12가 `payment_event_inbox`·`payment_event_audit`·`payment_outbox_requeue_audit`와 relay 전용 컬럼(`status`, `retry_count`, `next_retry_at`, `last_error`, `claim_token`, `claimed_until`, `published_at`)을 지웁니다.

### 다시 필요해지면

두 번째 소비자(알림·통계 등)가 생기거나 서비스·DB를 나눌 때, 이 Outbox 행을 원본으로 Relay를 다시 붙이면 됩니다. 그때 무엇을 비동기로 넘길지는 아래 기준을 따릅니다.

| 비동기 후보 | 동기 유지 (요청·트랜잭션 안) |
| --- | --- |
| 판매 통계 집계, 운영 알림, 정산용 적재 | 좌석 선점(Redis 락 + 낙관적 락) |
| 캐시·검색 인덱스 갱신 | 결제 승인(confirm)과 금액 검증, 예약 만료, 결제 보정 |
