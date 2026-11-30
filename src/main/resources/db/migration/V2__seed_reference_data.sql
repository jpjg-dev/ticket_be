-- 모든 환경에 필요한 기준 데이터. 데모 공연·좌석·계정은 마이그레이션이 아니라 DataInitializer 가 빈 DB 에 넣는다.

-- 대기열 모드 기본값: OFF (관리자 API 로 SHADOW/ENFORCED 전환).
INSERT INTO queue_feature_flags (id, queue_mode, updated_at)
VALUES (1, 'OFF', CURRENT_TIMESTAMP);
