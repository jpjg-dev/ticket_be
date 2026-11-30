# 좌석 응답 분리: 레이아웃(캐시) + 잔여석(실시간)

## 무엇을 바꿨나

이전 `GET /api/v1/event/schedules/{scheduleId}/seats`는 예매 가능한 좌석마다 `{ id, seatNumber, grade, price, status }`를 매번 DB에서 읽어 내려줬습니다. 좌석 번호·등급·가격은 회차가 열린 뒤 거의 바뀌지 않는데도 인기 공연 오픈 순간에 같은 정적 데이터를 반복 조회·직렬화했습니다.

응답을 둘로 나눴습니다.

| API | 응답 | 성격 | 저장소 |
| --- | --- | --- | --- |
| `GET /api/v1/event/schedules/{scheduleId}/seat-layout` | `{ scheduleId, layoutVersion, seats: [{ id, seatNumber, grade, price }] }` | 정적. 판매 상태 없음. 전체 좌석, id 오름차순 | Redis Cache-Aside (`seat:layout`, 키=scheduleId, `cache.seat.layout.ttl`) |
| `GET /api/v1/event/schedules/{scheduleId}/seats` | `{ scheduleId, soldOut, layoutVersion, availableSeatIds: [...] }` | 실시간. 예매 가능한 좌석 id만 | DB 직접 조회(캐시 안 함) |

```json
{ "scheduleId": 1, "layoutVersion": 1,
  "seats": [ { "id": 101, "seatNumber": "A-1", "grade": "VIP", "price": 1000 } ] }

{ "scheduleId": 1, "soldOut": false, "layoutVersion": 1, "availableSeatIds": [101, 102, 104] }
```

클라이언트는 레이아웃을 한 번 받아 두고, 잔여석 응답의 `layoutVersion`이 갖고 있는 레이아웃과 다를 때만 레이아웃을 다시 받습니다. 잔여석 폴링은 좌석 수만큼의 숫자 목록만 오갑니다.

## 레이아웃 캐시

- 공연 상세 캐시와 같은 `CacheAsideLoader`(refresh lock으로 동시 미스 시 DB 적재 1회, Redis 장애 시 DB 폴백·동시 적재 상한)와 같은 Redis Circuit Breaker를 씁니다(`SeatLayoutRedisCacheAdapter`).
- 레이아웃은 회차 시작 시각과 무관한 정적 데이터라 공연 캐시의 "회차 시작 경계 TTL" 대신 고정 TTL(`cache.seat.layout.ttl`, 기본 10m)을 씁니다. TTL은 무효화 누락에 대한 안전망입니다.

## 레이아웃 변경과 무효화

- 회차에 `layout_version`(`V3__add_schedule_layout_version.sql`, 기본 1)을 두고 `Schedule.bumpLayoutVersion()`으로 올립니다.
- **좌석 추가·삭제·등급/가격 변경처럼 레이아웃이 바뀌는 모든 기능은 같은 트랜잭션에서 `SeatLayoutCommandService.changeLayout(scheduleId)`를 호출해야 합니다.** 버전을 올리고 레이아웃 캐시를 비웁니다. 아직 관리자 "레이아웃 편집" API는 없고, 이 메서드가 진입점입니다.
- Redis CacheManager가 transaction-aware라 evict는 커밋 후에 실행됩니다. 커밋 직전에 옛 값을 읽은 요청이 evict 뒤에 다시 쓰는 경합은 남을 수 있습니다. 그때도 잔여석 응답은 DB의 새 버전을 싣기 때문에 클라이언트가 불일치를 알아채며, 최악에도 TTL 안에 수렴합니다.

## 잔여석

- 회차 레이아웃 버전과 `AVAILABLE` 좌석 id를 **한 쿼리**(회차 기준 left join)로 읽습니다(전체 projection 없음). 회차가 없으면 행이 없어 404입니다.
- 잔여석이 하나라도 있으면 매진일 수 없으므로 상태 집계 쿼리를 생략합니다. 그래서 요청당 SQL은 잔여석이 있으면 1회, 없으면 2회입니다(인증 조회 제외, `OsivDisabledReadApiRegressionTest`의 상한 3회 유지). 비어 있을 때만 집계해 기존과 같은 기준(`AVAILABLE=0`, `HELD=0`, `BOOKED>0`)으로 `soldOut`을 정합니다. `HELD`가 남아 있으면 만료로 풀릴 수 있어 매진으로 보지 않습니다.
- 만료 정리는 조회 경로에서 하지 않습니다(스케줄러 전담).
- 없는 회차는 두 API 모두 `404`입니다(이전 `/seats`는 `200`과 빈 목록을 줬습니다).

## 정합성

화면의 잔여석은 참고값입니다. 조회 직후 다른 사용자가 선점할 수 있고, 레이아웃 캐시와도 무관하게 **최종 중복 예매 방지는 예약 시점의 Redis 좌석 락 + `Seat.version` 낙관적 락**이 맡습니다(Redis 장애 시 DB `PESSIMISTIC_WRITE` fallback).

## 검증

`SeatLayoutAvailabilityIntegrationTest`(실제 Postgres·Redis): 레이아웃 두 번째 호출은 DB를 다시 읽지 않음, 선점(HELD)이 다음 잔여석 조회에 바로 반영되고 캐시된 레이아웃은 그대로, 버전 증가가 캐시를 비워 새 버전으로 재적재, 전부 BOOKED면 `soldOut=true`, 없는 회차 404.
k6 스크립트는 새 응답(`availableSeatIds`)을 읽도록 고쳤지만 분리 후 성능은 아직 재측정하지 않았습니다.
