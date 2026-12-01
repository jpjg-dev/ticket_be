# Caffeine 기준점 OSIV on/off 비교 (2026-12-01)

[인기 공연 전체 여정 성능 개선 요약](performance-e2e-optimization-summary.md)의 "After SoldOut policy 336.94 RPS" 시점 코드에서 OSIV만 바꿔 비교했습니다. 이 시점은 Caffeine 공연 캐시와 SoldOut 정책이 들어가 있고, Redis 전환 전입니다. 현재 코드 기준 비교는 [OSIV on/off 커넥션 점유 E2E 비교](osiv-connection-hold-comparison.md)에 있습니다.

## 결론

- PG가 즉시 응답할 때(0ms)는 OSIV on/off 차이가 없었습니다. 두 쪽 모두 336.9 RPS, dropped 0이었습니다.
- PG 승인이 500ms 걸리면 결과가 갈렸습니다.
  - OSIV on: 처리량이 112 RPS로 떨어지고 dropped iteration이 11,244건, 여정 p95가 27.7초였습니다.
  - OSIV off: 336.94 RPS, dropped 0, 여정 p95 748ms를 유지했습니다.

## 기준 코드와 패치

| 항목 | 값 |
| --- | --- |
| 기준 커밋 | `0f34a1a`. Redis 전환(`d302ed3`) 직전이자 이력서 코드 근거로 고정한 커밋입니다. OSIV 설정이 없어 Spring 기본값(on)입니다. |
| 원본 OSIV off | **동작하지 않았습니다.** `PayMentController.readyPayment`가 트랜잭션 밖에서 `reservation.getSeat().getSchedule().getEvent().getTitle()`로 주문명을 만듭니다. OSIV를 끄면 여기서 `LazyInitializationException`(Seat 프록시, no session)이 나서 결제 준비가 500이 됩니다. 3회(0ms 2회, 500ms 1회) 모두 결제 0건, unexpected 1,000건이었습니다. |
| 측정 패치(양쪽 공통) | 컨트롤러의 지연 로딩 2곳을 서비스의 `@Transactional(readOnly = true)` 메서드로 옮겼습니다. 하나는 결제 준비의 주문명 조립, 다른 하나는 결제 승인 응답의 첫 예약·좌석 상태 읽기입니다. 조회 쿼리와 조립 방식은 바꾸지 않았습니다. |
| 패치가 2곳인 이유 | 주문명만 옮긴 판으로 OSIV off smoke를 돌리면 승인 응답의 `reservation.getSeat().getStatus()`에서 같은 예외가 납니다. |
| 비교 변수 | **OSIV 하나.** 패치는 on/off 양쪽에 공통으로 들어갑니다. off는 `SPRING_JPA_OPEN_IN_VIEW=false`만 추가했습니다. |
| 패치 영향 | 패치판 on(0ms)은 336.94 RPS·p95 246/249ms였습니다. 원본 on 336.92 RPS·p95 243/307ms와 같은 수준입니다(문서 기준 336.94·244ms). |

## 조건

| 항목 | 값 |
| --- | --- |
| 구성 | 로컬 Docker. 백엔드·PostgreSQL 18·Mock PG·k6를 각각 컨테이너로 띄우고 CPU·메모리 제한을 두지 않았습니다. 원래 측정은 같은 장비의 호스트에서 직접 실행했습니다. |
| 백엔드 | `dev,perf` 프로필, HTTP(SSL 끔), Hikari 기본 풀 10 |
| 시나리오 | 기준 커밋의 `popular-event-payment-arrival-rate-spike.js`(`LOAD_PROFILE=arrival`) |
| 부하 | 초당 10 → 100 → 300 → 500 → 1000 → 100, 50초, 최대 VU 3000 |
| 시드 | 회차 18, 좌석 391~1390(1,000석), 사용자 10,000명. 기준 커밋에는 인기 공연 시드가 없어 현재 `seed-popular-event.sql`을 썼습니다. 데모 데이터와 겹쳐 event id는 9로 바꿨습니다. |
| Mock PG | 현재 `performance/mock-pg`. 0ms면 기준 커밋 Mock과 같은 동작이고, 500ms는 `MOCK_PG_DELAY_MS`로 줬습니다. |
| 회차마다 | 백엔드·Mock PG 재생성 → smoke 1회(워밍업) → 좌석 초기화 → 측정 |
| 지표 | k6 summary와 정합성 SQL. Hikari·CPU는 `/actuator/prometheus`를 1초 간격으로 읽었습니다. |
| 정의 | 여정 RPS = 완료 iteration / 50s(요약 문서와 같은 정의) |

## 결과

| 회차 | 완료 iteration | 여정 RPS | dropped | 최대 VU | 여정 p95 | 좌석 조회 p95 | 결제 완료 | HTTP req/s | Hikari pending 최대/평균 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 원본 on, 0ms (1) | 16,846 | 336.92 | 0 | 201 | 243ms | 6ms | 1,000 | 1,068 | 118 / 5.3 |
| 원본 on, 0ms (2) | 16,846 | 336.92 | 0 | 217 | 307ms | 33ms | 1,000 | 1,067 | 19 / 0.9 |
| 원본 off (0ms ×2, 500ms ×1) | 16,846~16,847 | - | - | - | - | - | **0** (unexpected 1,000) | - | - |
| 패치 on, 0ms (1) | 16,847 | 336.94 | 0 | 203 | 246ms | 7ms | 1,000 | 1,067 | 0 / 0.0 |
| 패치 on, 0ms (2) | 16,847 | 336.94 | 0 | 203 | 249ms | 16ms | 1,000 | 1,067 | 0 / 0.0 |
| 패치 off, 0ms (1) | 16,846 | 336.92 | 0 | 291 | 259ms | 9ms | 1,000 | 1,067 | 9 / 0.4 |
| 패치 off, 0ms (2) | 16,846 | 336.92 | 0 | 200 | 239ms | 8ms | 1,000 | 1,067 | 0 / 0.0 |
| 원본 on, 500ms | 5,440 | 108.80 | 11,407 | 3,000 | 28,648ms | 9,276ms | 1,000 | 357 | 189 / 88.8 |
| **패치 on, 500ms** | 5,602 | **112.04** | **11,244** | 3,000 | **27,696ms** | 9,045ms | 1,000 | 364 | 189 / 79.3 |
| **패치 off, 500ms** | 16,847 | **336.94** | **0** | 438 | **748ms** | 123ms | 1,000 | 1,067 | 27 / 2.1 |

- 정합성: 원본 off를 뺀 모든 회차에서 다음 값을 확인했습니다.
  - 승인 결제·CONFIRMED 그룹·CONFIRMED 예약·BOOKED 좌석: 각각 1,000
  - 중복 활성 좌석·부분 성공 그룹·상태 불일치·승인 없는 BOOKED: 모두 0
- 원본 off는 결제 준비에서 실패해 결제 0건이고, 승인 없는 BOOKED 좌석도 0건입니다.
- 500ms OSIV on 두 회차는 1초 샘플 중 40개가 시간 초과로 빠졌습니다. 그래서 Hikari pending 평균은 일부 구간만의 값입니다. 최대 189는 풀 10에 대기가 쌓인 상태입니다.
- 500ms OSIV on에서는 결제와 무관한 공연 목록 p95도 8.4초까지 늘었습니다. 승인 요청이 PG 응답을 기다리는 동안 커넥션을 쥐고 있어 풀 10이 차고, 다른 요청이 그 뒤에 줄을 섰습니다.

## 해석

- **0ms:** on/off 각 2회가 모두 336.9 RPS, dropped 0, p95 239~259ms였습니다. PG가 즉시 응답하면 OSIV가 커넥션을 더 오래 쥐는 시간이 짧아 병목이 되지 않습니다.
- **500ms:** OSIV on에서는 결제 승인 요청이 tx1 커밋 뒤에도 커넥션을 반환하지 않습니다. 그 상태로 PG 응답 500ms를 기다립니다.
  - 풀 10개 중 상당수가 PG 대기로 묶입니다. 그러면 공연 목록·좌석 조회·예약 같은 짧은 요청까지 커넥션 대기에 걸려 전체 처리량이 1/3로 떨어집니다.
  - OSIV off에서는 PG를 기다리는 동안 커넥션이 풀로 돌아갑니다. 처리량은 0ms와 같았고, 여정 p95만 PG 지연만큼 늘었습니다(748ms).
- 같은 방향의 결과가 현재 코드의 [OSIV on/off 커넥션 점유 E2E 비교](osiv-connection-hold-comparison.md)에도 있습니다. 그쪽은 CPU 2개 제한 환경이라 0ms에서도 포화 상태였고, 차이 폭이 이번보다 작았습니다.
- 정합성 측면의 OSIV 끄기 근거(OSIV on에서 tx2가 낡은 엔티티를 읽는 문제)는 [쿼리·연결 최적화 1차](query-optimization-round1.md) P1에 있습니다.

## 한계

- 로컬 단일 장비와 Mock PG에서 측정했습니다. 원래 측정은 호스트 직접 실행이었고 이번은 제한 없는 Docker입니다. 0ms on이 원래 수치와 일치해 같은 조건으로 봤습니다.
- 500ms 조합은 on/off 각 1회입니다. 원본 on 500ms 1회를 더하면 on은 2회이고, 두 회차가 108.8·112.0 RPS로 일치했습니다. on과 off 차이(약 3배)는 회차 편차보다 훨씬 큽니다.
- OSIV off를 쓰려면 측정 패치가 필요했습니다. 기준 코드는 OSIV on을 전제로 작성됐습니다. 현재 dev는 컨트롤러 밖으로 엔티티를 내보내지 않도록 바뀌어 OSIV off가 기본입니다.
- 원본 자료: `docs/private/performance/baseline-osiv-20261201/`
  - k6 출력·summary, Hikari 1초 샘플, 정합성 CSV
  - compose·실행 스크립트
  - 측정 패치 diff(`osiv-off-minimal-patch.diff`)
