-- =============================================================================
-- V10: 영상 길이 5초 단위(10·15·20·25·30초) 확장 및 기본 프리셋 사진 자동 첨부 OFF (v2.32)
-- - 기존 V1~V9 파일은 수정하지 않고 증분 마이그레이션으로 제약 및 기본값만 갱신합니다.
-- - content_requests / auto_triggers / scenario_presets의 duration_sec 허용 범위를
--   (15, 20, 30) -> (10, 15, 20, 25, 30) 5단계로 확장합니다.
-- - 시나리오 프리셋은 스토리·기획·대본 템플릿 역할에 집중하도록 기본 7종 및
--   신규 프리셋의 auto_official_photos 기본값을 FALSE로 전환합니다.
-- =============================================================================

DO $$
DECLARE
    tbl TEXT;
    con_name TEXT;
BEGIN
    FOREACH tbl IN ARRAY ARRAY['content_requests', 'auto_triggers', 'scenario_presets'] LOOP
        FOR con_name IN
            SELECT c.conname
            FROM pg_constraint c
            JOIN pg_class r ON r.oid = c.conrelid
            JOIN pg_namespace n ON n.oid = r.relnamespace
            WHERE n.nspname = 'public'
              AND r.relname = tbl
              AND c.contype = 'c'
              AND pg_get_constraintdef(c.oid) ILIKE '%duration_sec%'
        LOOP
            EXECUTE format('ALTER TABLE public.%I DROP CONSTRAINT %I', tbl, con_name);
        END LOOP;

        EXECUTE format(
            'ALTER TABLE public.%I ADD CONSTRAINT %I CHECK (duration_sec IN (10, 15, 20, 25, 30))',
            tbl,
            'ck_' || tbl || '_duration_sec'
        );
    END LOOP;
END $$;

ALTER TABLE public.scenario_presets
    ALTER COLUMN auto_official_photos SET DEFAULT FALSE;

UPDATE public.scenario_presets
SET auto_official_photos = FALSE,
    updated_at = NOW()
WHERE code IN (
    'admission-early-scholarship',
    'dept-computer-engineering',
    'dept-public-police-admin',
    'dept-culinary-therapy-interview80',
    'story-campus-drama-30s',
    'story-twist-monologue-30s',
    'story-campus-tour-dialogue-30s'
);
