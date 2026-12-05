-- #97 대기열 SHADOW 모드 제거: 모드는 OFF/ENFORCED 수동 전환만 남긴다.
-- 기존 SHADOW 행은 OFF 로 바꾼다(SHADOW 는 대기열을 적용하지 않았으므로 사용자 흐름상 OFF 와 같다).
-- 운영 적용 시 설정값이 바뀐다(데이터 변경). main 반영 때 사용자 승인 후 적용한다.
UPDATE queue_feature_flags
SET queue_mode = 'OFF',
    version    = version + 1,
    updated_at = CURRENT_TIMESTAMP
WHERE queue_mode = 'SHADOW';

ALTER TABLE queue_feature_flags DROP CONSTRAINT queue_feature_flags_mode_check;
ALTER TABLE queue_feature_flags
    ADD CONSTRAINT queue_feature_flags_mode_check CHECK (queue_mode IN ('OFF', 'ENFORCED'));
