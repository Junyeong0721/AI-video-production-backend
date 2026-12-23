-- =============================================================================
-- V14: Post-Kling 자동 음성·발음·시각컷 품질 게이트(speech_qa_json) 스키마 확장 (v2.1)
-- - 기존 V1~V13 파일은 체크섬 불변 원칙에 따라 일절 수정하지 않습니다.
-- - video_versions.speech_qa_json (JSONB): RTX 4090 Whisper 발화 감지율, 교명 발음 여부,
--   FFmpeg scdet 실제 시각 컷 전환 타임스탬프, 무음/폭주 경고 및 문제 컷 목록 영속화
-- =============================================================================

ALTER TABLE public.video_versions
    ADD COLUMN IF NOT EXISTS speech_qa_json JSONB NOT NULL DEFAULT '{}'::jsonb
        CHECK (jsonb_typeof(speech_qa_json) = 'object');

COMMENT ON COLUMN public.video_versions.speech_qa_json IS
    'Post-Kling 자동 품질 진단 결과(severity, matchedCuts, totalCuts, coveragePct, schoolNameHeard, affectedCuts, visualCutBoundaries, warnings, transcript)';
