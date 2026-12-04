# 백엔드 기능 확장 로드맵

## 문서 목적

이 문서는 TicketLedger 백엔드의 후속 확장 후보와 리팩토링 후보를 정리합니다. 현재 포트폴리오의 핵심 범위는 예약/결제 정합성과 성능 최적화이며, 이 문서는 그 다음 단계에서 무엇을 넓히고 무엇을 다듬을지 보여주기 위한 자료입니다.

## 현재 구현 범위

| 범위 | 현재 상태 |
| --- | --- |
| 좌석 선점 | 좌석 ID를 정렬해 Redis 락을 먼저 획득하고 `Seat.version`으로 DB 최종 충돌을 검출하며, `ReservationGroup` 기준으로 다중 좌석을 원자적으로 선점합니다. Redis 장애·회로 OPEN 시에는 DB로 우회하지 않고 `503` + `Retry-After`로 응답합니다(#95). |
| 예약 만료 | 결제하지 않은 선점 좌석을 만료 후 복구합니다. |
| 결제 승인/취소 | 승인은 `CONFIRMING`, 취소는 `CANCELING` 회색지대를 거쳐 PG 호출 전후 트랜잭션을 대칭으로 분리합니다. 취소는 소유자 검증 후에만 수행합니다. |
| 결제 보정 | 오래된 `CONFIRMING`/`CANCELING` 결제를 PG 조회 결과 기준으로 승인/실패/환불/취소 확정 처리합니다. 결정 규칙은 순수 함수 정책 객체로 분리했습니다. |
| 결제 Outbox | 최종 상태와 Outbox INSERT를 함께 커밋하고, paymentId별 선두 이벤트만 claim하는 Polling Relay가 Kafka로 발행합니다. 실패 이벤트는 해당 결제의 후속 이벤트만 차단하며 다른 결제는 계속 처리합니다. |
| 결제 Audit Inbox | 감사 Consumer가 `eventId`와 canonical payload hash로 중복·충돌을 판정하고 Inbox와 감사 이력을 같은 DB 트랜잭션으로 저장합니다. malformed 이벤트는 DLT로 격리하고 DB 장애는 offset을 진행하지 않습니다. |
| 운영 관측 | 회색지대 보정, Outbox backlog·발행·수동 재처리, Audit Consumer 처리·DLT, Inbox 보존과 retention 결과를 Micrometer 지표로 노출합니다. Prometheus 경보와 Grafana 패널은 infra repository에서 관리합니다. |
| 대기열 Feature Flag | 관리자 제어와 실제 입장 경로를 연결했습니다. `SHADOW`에서는 요청률·CPU·Tomcat·Hikari 포화 신호를 관찰해 대기열을 자동 활성화하고, `ENFORCED`에서는 회차별 Redis ZSET, SSE 순번 갱신, 배치 승격, 입장 토큰 claim을 거쳐 예약을 생성합니다. `15명/초`, 최소 입장률 `10명/초`, 최대 backlog `10,000명`, TTL `30분`의 용량 불변식을 기동 시 검증하며 Redis 중단·SSE 단절·토큰 만료/중복·재기동 backlog·자동 모드 전환을 테스트했습니다. |
| 정합성 검증 | 동시성 테스트와 E2E 부하 테스트 후 중복 좌석/부분 성공/상태 불일치 `0`을 확인했습니다. |

## 리팩토링 후보

| 후보 | 이유 |
| --- | --- |
| 회색지대 보정 retry·백오프 | 현재 보정은 bounded batch와 상태별 수렴 규칙을 사용합니다. retry 횟수·백오프·dead-letter는 분산 아키텍처 도입 시 함께 설계합니다. |

> 완료됨: 회색지대 조회 부분 인덱스(실행 계획 근거), Flyway 이력 통합(V1 기준 스키마 + V2 기준 데이터), 장기 체류 지표·알림과 수동 확인 상태·관리자 종결 API(#76), 보정 환불 호출 트랜잭션 밖 분리, 결제 보정 정책 객체 분리, 결제 취소 `CANCELING` 중간 상태 도입, 운영 관측 지표 보강, 관측성 패키지 중립화, PG·JWT 출력 포트 분리, 공연/좌석 조회 책임 분리, ArchUnit 계층 규칙 추가.

## Kafka 1차 도입 완료와 다음 검증

서비스 경계와 정합성 책임을 먼저 확정한 뒤, 결제 확정 이후 감사 처리를 첫 비동기 경계로 구현했습니다.

- [x] `event/seat`, `reservation`, `payment`, `auth/user`의 데이터 소유권과 변경 권한을 정리했습니다.
- [x] 좌석 선점·결제 승인·보정 최종 상태 전이는 동기로 유지하고, 확정 이후 후처리만 비동기 후보로 분류했습니다.
- [x] `PaymentApproved.v1`, `PaymentCanceled.v1`의 발행 조건, payload와 `eventId` 멱등 기준을 정의했습니다.
- [x] DB 커밋과 이벤트 발행 사이의 유실을 막기 위한 결제 Outbox 저장 경계를 구현했습니다.
- [x] Audit Consumer가 Inbox와 감사 이력을 같은 로컬 트랜잭션으로 저장하고, 중복·payload 충돌·malformed record를 구분하도록 구현했습니다.
- [x] DLT 격리, 관리자 수동 requeue 감사, Outbox/Inbox retention과 운영 지표를 구현했습니다.
- [x] Inbox 중복 판정을 소비자별 `(consumer_name, eventId)`로 바꿔, 같은 결제 이벤트를 읽는 새 소비자를 기존 감사 소비자와 충돌 없이 추가할 수 있게 했습니다.
- [x] 기존 E2E·Grafana 자료를 기준선으로 재사용해 Outbox 도입 후 결제 지연·DB 부하와 Kafka 장애 시 backlog 복구를 회귀 측정했습니다. 2 vCPU 공유 환경에서는 정합성을 유지했지만 CPU·DB pool 경쟁에 따른 지연 증가를 확인했습니다.

초기에는 단일 DB를 유지하고 애플리케이션 내부의 소유권과 계약부터 분리합니다. 서비스와 DB의 물리 분리는 이벤트 계약과 장애 복구를 검증한 뒤 진행합니다.

Outbox 전달은 `at-least-once`로 보고, 발행 완료 반영 전 장애로 생기는 중복은 Consumer가 `eventId`로 제거합니다. Audit Inbox와 retention까지 검증했습니다. 현재 모놀리스에서는 예약·좌석 핵심 상태 전이를 동기로 유지하므로 상태형 Booking Consumer는 구현하지 않으며, 서비스와 DB 경계를 분리할 때 이벤트 version·순서·보상 계약과 함께 다시 설계합니다. 당장의 후속 검증은 Relay/Audit Consumer 처리율과 E2E 회귀입니다.

**비동기 처리 기준**: 비동기는 (a) 늦게 도착해도 되고 (b) 사용자가 결과를 직접 보거나 쓰지 않는 작업만입니다. 감사 이력, 판매 통계, 운영 알림, 정산 적재, 캐시·검색 인덱스 갱신이 후보입니다. 좌석 선점·결제 승인·만료·보정·금액 검증처럼 예매 성공을 결정하는 판단과, 모바일 티켓 발급(#75 — 결제 승인 트랜잭션 안에서 동기 생성)처럼 사용자가 바로 보는 결과는 동기로 둡니다. 자세한 표는 [결제 Outbox 설계의 비동기 처리 기준](../design/payment-outbox-design.md#비동기-처리-기준)에 있습니다.

성능 회귀와 장애 복구 결과는 [Kafka Outbox 회귀·장애 테스트](../performance/kafka-outbox-regression-test.md)에 정리했습니다. 다음 운영 조정은 Relay/Consumer 처리량 제한과 Kafka 자원 격리를 먼저 검토합니다.

## 보류한 기능 확장 후보

### 모바일 티켓 및 입장 처리

모바일 티켓은 현재 Kafka·서비스 경계 정리 범위에서 제외합니다. 예약·결제 분리와 이벤트 전달 구조를 먼저 검증한 뒤 별도 도메인 확장으로 다시 검토합니다.

- [ ] 결제 완료 후 모바일 티켓 발급 구조를 추가합니다.
- [ ] `Reservation 1건 = 좌석 1개 = Ticket 1개` 기준으로 `Ticket` 엔티티를 추가하는 방식을 검토합니다.
- [ ] 결제 승인 성공 시 group 안의 각 reservation에 대해 Ticket을 생성합니다.
- [ ] 기존 예약/결제 도메인을 다시 설계하기보다 Ticket 도메인을 추가로 붙이는 확장으로 봅니다.

### 티켓 상태 전이 정책

후보 상태:

```text
ISSUED -> USED
ISSUED -> CANCELED
ISSUED -> EXPIRED
```

설계 기준:

- 예약/결제 상태는 "좌석을 구매했는가"를 나타냅니다.
- 티켓 상태는 "현장에서 입장했는가"를 나타냅니다.
- 결제 취소 시 연결된 Ticket은 `CANCELED` 처리되어야 합니다.

### 티켓 사용 처리 API

- [ ] 관리자 또는 검표 담당자가 모바일 티켓의 QR/티켓 번호를 확인해 `USED` 처리하는 API를 검토합니다.
- [ ] 이미 `USED` 처리된 티켓은 다시 사용할 수 없어야 합니다.
- [ ] 입장 처리도 상태 전이이므로 동시 검표 요청에 대한 정합성 검증이 필요합니다.

## 설계 기준

| 기준 | 설명 |
| --- | --- |
| 기존 예약/결제 흐름 유지 | 핵심 포트폴리오 범위인 예약/결제 정합성을 흔들지 않습니다. |
| 새 도메인 추가 중심 | Ticket 도메인을 추가하고 기존 모델 변경은 최소화합니다. |
| 상태 전이 우선 | 티켓도 `ISSUED`, `USED`, `CANCELED` 같은 상태 전이로 관리합니다. |
| 동시성 검증 포함 | 중복 입장 처리 같은 현장 운영 문제도 테스트 대상으로 봅니다. |

## 관련 문서

- [상태 전이 설계](../design/state-design.md)
- [결제 장애 복구 설계](../design/payment-failure-recovery-design.md)
- [테스트 체크리스트](../testing/TestCase.md)
