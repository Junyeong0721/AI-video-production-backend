-- =============================================================================
-- V4: 사용자 단위 JWT 무효화 기준 시각 영속화
-- - 비밀번호 변경·관리자 비밀번호 초기화·계정 비활성화로 무효화한 토큰이
--   서버를 다시 켠 뒤에도 계속 무효로 남도록 기준 시각을 저장합니다.
-- - tokens_revoked_before_ms 이하에 발급된(iat_ms) 토큰은 거절합니다.
-- - token_exempt_digest: 비밀번호를 바꾼 "현재 세션" 토큰의 SHA-256 요약값 (그 토큰만 계속 허용)
-- =============================================================================
ALTER TABLE users
    ADD COLUMN tokens_revoked_before_ms BIGINT,
    ADD COLUMN token_exempt_digest      VARCHAR(64);

COMMENT ON COLUMN users.tokens_revoked_before_ms IS '이 시각(epoch ms) 이하에 발급된 JWT는 무효 (비밀번호 변경·초기화·비활성화)';
COMMENT ON COLUMN users.token_exempt_digest IS '비밀번호를 바꾼 현재 세션 토큰 SHA-256 요약값 (무효화 예외)';
