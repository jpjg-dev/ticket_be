# Flyway 마이그레이션 이력 통합 (2026-11-30)

## 무엇을 했나

통합 전 `V1`~`V21`(+ 데모 시각 패치)을 아래 세 파일로 합쳤습니다.

| 파일 | 내용 |
| --- | --- |
| `V1__init_schema.sql` | 최종 스키마 전체. 도메인별(회원/인증 · 공연/회차/좌석 · 예매 · 결제 · Outbox · 감사 Consumer · 기능 플래그)로 묶고 짧은 주석을 달았습니다. 모든 CHECK(결제 상태·수동 확인 사유·Outbox 상태·감사 source 등), 부분/보존 인덱스, `timestamptz` 컬럼을 포함합니다. |
| `V2__seed_reference_data.sql` | 모든 환경에 필요한 기준 데이터(대기열 모드 `queue_feature_flags` 단일 행, `OFF`). |
| `R__demo_schedule_times.sql` | 데모 공연·회차 시각 재적용(repeatable). 통합 전 데모 시각 패치들(versioned)이 하던 일을 이 파일 하나가 맡습니다. SQL은 바꾸지 않았습니다. |

데모 공연·좌석·계정은 원래대로 마이그레이션이 아니라 `DataInitializer`가 빈 DB에 넣습니다. 통합 전 데모 시각 패치와 데모 예약 초기화 마이그레이션은 빈 DB에서는 0행을 갱신하는 no-op이라 결과에 영향이 없습니다.

## 왜, 언제

- **보존할 DB가 없음**: GCP 운영 DB는 클라우드 재연결 때 새로 만듭니다. 로컬·dev·perf DB도 다시 만들 수 있습니다. 그래서 기존 DB의 `flyway_schema_history`와 호환할 필요가 없습니다.
- 21개 파일에 흩어진 `ALTER`(상태 CHECK 재생성 3회, 시각 타입 변환 2회, 데모 시각 패치 6회 등)를 따라가지 않고 한 파일에서 최종 스키마를 읽을 수 있게 했습니다.

## 동등성 검증

`scripts/verify-flyway-squash.ps1`이 통합 전 커밋(`5ea6e7b`)의 마이그레이션을 git에서 꺼내, `FlywaySquashEquivalenceTest`로 통합 전 체인과 새 세트를 각각 빈 DB에 적용한 뒤 비교합니다(`flyway_schema_history` 제외).

- 비교 대상: 테이블, 컬럼(타입·길이·NULL·기본값·identity), 제약(PK/UNIQUE/FK/CHECK 정의와 이름), 인덱스(부분 인덱스 조건 포함), 시퀀스, 뷰·함수·트리거, 마이그레이션이 넣은 행(시각 컬럼 제외).
- 결과(2026-11-30): **차이 없음**. 제약 하나를 일부러 바꾸면 차이를 잡아 실패하는 것도 확인했습니다.
- 컬럼 물리 순서는 비교하지 않습니다. 새 `V1`은 읽기 좋게 `id` 먼저·도메인 의미 순으로 재배열했습니다(코드는 컬럼을 이름으로만 씁니다).
- FK 제약 이름(`fk...`)은 초기 Hibernate 생성 이름을 그대로 유지했습니다.

## 이후 규칙

- 새 마이그레이션은 **`V3__...`부터** 이어 씁니다. 적용된 파일은 수정하지 않습니다(체크섬 불일치로 기동 실패).
- 데모 시각 갱신은 versioned를 늘리지 않고 `R__demo_schedule_times.sql`만 고칩니다.
- 통합 전 체인으로 만든 DB(로컬 Docker 볼륨 등)는 새 `V1` 체크섬과 맞지 않아 기동에 실패합니다. 볼륨을 지우고 새로 만듭니다.
- Flyway 설정은 기본값(`baseline-on-migrate=false`, `validate-on-migrate=true`, `out-of-order=false`)을 그대로 씁니다.
