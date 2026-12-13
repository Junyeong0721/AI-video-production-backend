-- =============================================================================
-- V7: Kling 4.0 연속 멀티샷 원본 영상 추적 컬럼 추가 (v2.17)
-- - V1__init.sql 17개 도메인 테이블 원형 및 체크섬 100% 보존
-- - 5초 단위 끊김 해소를 위해 15~30초 연속 원본 영상 생성 작업 ID·경로·길이를
--   pipeline_jobs에 영속화하고, FFmpeg 5초 분할 슬라이스로 S06 구간별 부분 재생성($0 재사용)과 연동
-- =============================================================================

ALTER TABLE pipeline_jobs
    ADD COLUMN IF NOT EXISTS source_task_id VARCHAR(256);

ALTER TABLE pipeline_jobs
    ADD COLUMN IF NOT EXISTS source_video_key VARCHAR(512);

ALTER TABLE pipeline_jobs
    ADD COLUMN IF NOT EXISTS source_duration_sec SMALLINT;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM pg_constraint
        WHERE conname = 'ck_pipeline_jobs_source_video'
    ) THEN
        ALTER TABLE pipeline_jobs
            ADD CONSTRAINT ck_pipeline_jobs_source_video
            CHECK (
                (
                    source_task_id IS NULL
                    AND source_video_key IS NULL
                    AND source_duration_sec IS NULL
                )
                OR (
                    job_type = 'FULL'
                    AND source_task_id IS NOT NULL
                    AND LENGTH(TRIM(source_task_id)) > 0
                    AND source_duration_sec IS NOT NULL
                    AND source_duration_sec BETWEEN 5 AND 30
                    AND (
                        source_video_key IS NULL
                        OR LENGTH(TRIM(source_video_key)) > 0
                    )
                )
            );
    END IF;
END $$;

CREATE UNIQUE INDEX IF NOT EXISTS uq_pipeline_jobs_source_per_version
    ON pipeline_jobs (request_id, target_version)
    WHERE source_video_key IS NOT NULL AND status IN ('RUNNING', 'DONE');
