-- 회색지대(CONFIRMING/CANCELING)·수동 확인(CONFIRM_REVIEW/CANCEL_REVIEW) 결제 조회용 부분 인덱스(#76 마무리).
--
-- 보정 스케줄러·게이지·관리자 목록은 주기마다 status 기준 조회 9회(stale 2 + count 4 + 최장 체류 2 + 목록 1)를 한다.
-- payments 에 status 인덱스가 없어 모두 Seq Scan 이었다. 결제 50만 건(회색지대·REVIEW 120건) 기준 실측(EXPLAIN ANALYZE, 중앙값):
--   인덱스 없음 30.7~57.7 ms/쿼리 (67 MB 힙 전체 스캔) → 부분 인덱스 0.07~0.16 ms/쿼리, 인덱스 크기 16 kB.
-- 근거: GrayZoneQueryPlanProbeTest, docs/design/payment-failure-recovery-design.md.
--
-- 부분 인덱스라 결제가 회색지대에 들어오고 나갈 때만 갱신된다(APPROVED/CANCELED/FAILED 대부분 행은 인덱스에 없음).
-- (status, id): stale 조회의 "status = ? order by id limit n" 을 인덱스 순서로 바로 끊는다.
-- countByStatus(:status) 같은 바인드 파라미터 조회는 custom plan 에서 인덱스를 쓰고(기본 plan_cache_mode=auto),
-- generic plan 으로 바뀌어도 기존과 같은 Seq Scan 으로 돌아갈 뿐 더 나빠지지 않는다.
CREATE INDEX idx_payments_gray_zone_status
    ON payments (status, id)
    WHERE status IN ('CONFIRMING', 'CANCELING', 'CONFIRM_REVIEW', 'CANCEL_REVIEW');
