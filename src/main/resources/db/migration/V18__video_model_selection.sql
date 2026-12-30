-- =============================================================================
-- V18: 요청별 영상 AI 모델 선택(video_model) 컬럼 추가 (v1.1.0)
-- 허용 코드: kling-4.0 (기본) | kling-4.0-flash | kling-4.5-preview | kling-4.5-preview-draft
-- =============================================================================
ALTER TABLE content_requests
    ADD COLUMN IF NOT EXISTS video_model VARCHAR(40) NOT NULL DEFAULT 'kling-4.0';
