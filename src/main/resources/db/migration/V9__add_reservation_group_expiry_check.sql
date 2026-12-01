-- 예매 묶음 만료 시각은 생성 시각보다 뒤(보류 시간 > 0). V8 머지 뒤 결정돼 별도 버전으로 둔다(적용된 V8 체크섬 보존).
ALTER TABLE reservation_groups
    ADD CONSTRAINT reservation_groups_expires_after_created_check CHECK (expires_at > created_at);
