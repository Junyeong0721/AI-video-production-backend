-- v6.1 전체 보안·QA 보강 마이그레이션
-- 1) V16 시나리오 프리셋의 잘못된 bgm_preset 값('warm_piano')을 유효 enum 코드('acoustic_calm')로 교정
UPDATE scenario_presets
SET bgm_preset = 'acoustic_calm'
WHERE bgm_preset = 'warm_piano';

-- 2) 명시적 로그아웃 JWT의 서버 재시작 후 부활 방지를 위한 영속 토큰 폐기 테이블
CREATE TABLE IF NOT EXISTS revoked_tokens (
    token_digest VARCHAR(64) PRIMARY KEY,
    expires_at   TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_revoked_tokens_expires_at
    ON revoked_tokens (expires_at);
