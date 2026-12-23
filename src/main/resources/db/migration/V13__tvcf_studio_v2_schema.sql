-- =============================================================================
-- V13: TVCF 스튜디오 v2.0 스키마 증분 마이그레이션
-- - 기존 V1~V12 파일은 체크섬 불변 원칙에 따라 일절 수정하지 않습니다.
-- - 1) 자막 스타일 9종 시네마/TVCF 프리셋 확장 (기존 clean_white/navy_bar 하위 호환)
-- - 2) TVCF 모션 템플릿(neon_pop/studio_frame/relay_game/cinema_trailer) 및
--      레이어 분리 0원 재합성용 motion_spec_json / matte_video_key 추가
-- - 3) 2인 대화 화자 구조화(proposal_scenes.speaker / speaker_label)
-- - 4) cnsu.ac.kr 전 학과·학교 전체 공식 사진함(campus_media_assets) 테이블 신설
-- - 5) 브랜드 통일(입학홍보처 -> 충남도립대학교) 및 publications 테이블 DEPRECATED 표기
-- =============================================================================

-- 1. content_requests.subtitle_style CHECK 제약 확장 + 기본값 cinema_white 전환
DO $$
DECLARE
    con_name TEXT;
BEGIN
    FOR con_name IN
        SELECT c.conname
        FROM pg_constraint c
        JOIN pg_class r ON r.oid = c.conrelid
        JOIN pg_namespace n ON n.oid = r.relnamespace
        WHERE n.nspname = 'public'
          AND r.relname = 'content_requests'
          AND c.contype = 'c'
          AND pg_get_constraintdef(c.oid) ILIKE '%subtitle_style%'
    LOOP
        EXECUTE format('ALTER TABLE public.content_requests DROP CONSTRAINT %I', con_name);
    END LOOP;

    ALTER TABLE public.content_requests
        ADD CONSTRAINT ck_content_requests_subtitle_style
        CHECK (subtitle_style IN (
            'clean_white', 'cinema_white', 'cinema_serif', 'cinema_gradient',
            'glass_pill', 'cnsu_badge', 'navy_bar', 'shorts_pop',
            'highlight_yellow', 'dual_speaker', 'none'
        ));
END $$;

ALTER TABLE public.content_requests
    ALTER COLUMN subtitle_style SET DEFAULT 'cinema_white';

-- 2. content_requests TVCF 템플릿 및 모션 타이포 명세(JSONB) 컬럼 추가
ALTER TABLE public.content_requests
    ADD COLUMN IF NOT EXISTS tvcf_template VARCHAR(40) NOT NULL DEFAULT 'none'
        CHECK (tvcf_template IN ('none', 'neon_pop', 'studio_frame', 'relay_game', 'cinema_trailer')),
    ADD COLUMN IF NOT EXISTS motion_spec_json JSONB NOT NULL DEFAULT '{}'::jsonb
        CHECK (jsonb_typeof(motion_spec_json) = 'object');

COMMENT ON COLUMN public.content_requests.tvcf_template IS
    'TVCF 모션 그래픽 템플릿(none, neon_pop, studio_frame, relay_game, cinema_trailer)';
COMMENT ON COLUMN public.content_requests.motion_spec_json IS
    'Remotion 키네틱 타이포그래피·프레임·효과음 명세(0원 재합성 가능)';

-- 3. proposal_scenes 2인 대화 화자 구조화 컬럼 추가
ALTER TABLE public.proposal_scenes
    ADD COLUMN IF NOT EXISTS speaker VARCHAR(32),
    ADD COLUMN IF NOT EXISTS speaker_label VARCHAR(40);

COMMENT ON COLUMN public.proposal_scenes.speaker IS
    '구조화 화자 코드(A, B, NARRATOR 등 — 문자열 추측 제거용)';
COMMENT ON COLUMN public.proposal_scenes.speaker_label IS
    '자막·검수실 표기용 한국어 화자 라벨(수험생, 선배, 교수님 등)';

-- 4. video_versions 인물 알파 매트 캐시 & 버전별 모션 스냅샷 컬럼 추가
ALTER TABLE public.video_versions
    ADD COLUMN IF NOT EXISTS matte_video_key VARCHAR(255),
    ADD COLUMN IF NOT EXISTS motion_spec_json JSONB NOT NULL DEFAULT '{}'::jsonb
        CHECK (jsonb_typeof(motion_spec_json) = 'object');

COMMENT ON COLUMN public.video_versions.matte_video_key IS
    'RTX 4070 RobustVideoMatting이 생성한 인물 알파 매트 경로(0원 타이포 재합성 재사용)';
COMMENT ON COLUMN public.video_versions.motion_spec_json IS
    '해당 버전에 합성된 TVCF 모션 타이포그래피 스냅샷';

-- V8 시나리오 스냅샷 트리거에 speaker / speakerLabel 반영
CREATE OR REPLACE FUNCTION public.capture_video_version_plan()
RETURNS trigger
LANGUAGE plpgsql
SET search_path = pg_catalog, public
AS $fn$
BEGIN
    IF NEW.plan_snapshot_json = '{}'::jsonb THEN
        SELECT jsonb_build_object(
            'title', r.title, 'dept', r.dept, 'purpose', r.purpose,
            'durationSec', r.duration_sec, 'scriptMode', r.script_mode,
            'scriptText', r.script_text, 'tvcfTemplate', r.tvcf_template,
            'proposalId', p.id, 'proposalCode', p.code,
            'proposalName', p.name, 'tone', p.tone,
            'scenes', COALESCE((
                SELECT jsonb_agg(jsonb_build_object(
                    'sceneNo', s.scene_no, 'durationSec', s.duration_sec,
                    'timeRangeLabel', s.time_range_label, 'label', s.label,
                    'narrationKo', s.narration_ko, 'visualPromptEn', s.visual_prompt_en,
                    'photoId', s.photo_id, 'bg', s.bg,
                    'speaker', s.speaker, 'speakerLabel', s.speaker_label
                ) ORDER BY s.scene_no)
                FROM public.proposal_scenes AS s
                WHERE s.proposal_id = p.id
            ), '[]'::jsonb)
        )
        INTO NEW.plan_snapshot_json
        FROM public.content_requests AS r
        LEFT JOIN LATERAL (
            SELECT rp.id, rp.code, rp.name, rp.tone
            FROM public.request_proposals AS rp
            WHERE rp.request_id = r.id
              AND (NULLIF(btrim(r.selected_proposal_id), '') IS NULL OR rp.id = r.selected_proposal_id)
            ORDER BY rp.code
            LIMIT 1
        ) AS p ON true
        WHERE r.id = NEW.request_id;

        IF NOT FOUND THEN
            RAISE EXCEPTION '존재하지 않는 영상 요청입니다. request_id=%', NEW.request_id
                USING ERRCODE = '23503';
        END IF;
    END IF;
    RETURN NEW;
END;
$fn$;

-- 5. 충남도립대학교 공식 사진함 테이블(www.cnsu.ac.kr 화이트리스트 동기화 자산)
CREATE TABLE IF NOT EXISTS public.campus_media_assets (
    id                VARCHAR(120) PRIMARY KEY,
    scope             VARCHAR(20)  NOT NULL DEFAULT 'UNIVERSITY'
                      CHECK (scope IN ('UNIVERSITY', 'DEPARTMENT')),
    dept_slug         VARCHAR(80),
    dept_name         VARCHAR(80)  NOT NULL DEFAULT '학교 전체',
    title             VARCHAR(255) NOT NULL,
    description       VARCHAR(500) NOT NULL DEFAULT '',
    scene_tag         VARCHAR(40)  NOT NULL DEFAULT 'CAMPUS_AERIAL'
                      CHECK (scene_tag IN ('CAMPUS_AERIAL', 'CLASSROOM_LAB', 'FACILITY', 'CHARACTER', 'EVENT')),
    storage_key       VARCHAR(255) NOT NULL,
    thumb_storage_key VARCHAR(255),
    source_page_url   TEXT,
    source_image_url  TEXT,
    width             INTEGER      NOT NULL DEFAULT 0,
    height            INTEGER      NOT NULL DEFAULT 0,
    file_size_bytes   BIGINT       NOT NULL DEFAULT 0,
    quality_score     INTEGER      NOT NULL DEFAULT 85 CHECK (quality_score >= 0 AND quality_score <= 100),
    clean_recommended BOOLEAN      NOT NULL DEFAULT TRUE,
    has_banner_text   BOOLEAN      NOT NULL DEFAULT FALSE,
    source_type       VARCHAR(40)  NOT NULL DEFAULT 'OFFICIAL_DSLR'
                      CHECK (source_type IN ('OFFICIAL_DSLR', 'CAMPUS_MAP', 'DORM', 'DEPT_ALBUM', 'BUILTIN_OFFICIAL', 'ADMIN_UPLOAD')),
    is_active         BOOLEAN      NOT NULL DEFAULT TRUE,
    sha256            VARCHAR(64),
    synced_at         TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

COMMENT ON TABLE public.campus_media_assets IS
    'www.cnsu.ac.kr 공식 화보·캠퍼스맵·생활관·14개 학과앨범 검증 실사 사진 라이브러리';
CREATE INDEX IF NOT EXISTS idx_campus_media_scope_dept_active
    ON public.campus_media_assets (scope, dept_slug, is_active, clean_recommended DESC, quality_score DESC);
CREATE INDEX IF NOT EXISTS idx_campus_media_scene_tag
    ON public.campus_media_assets (scene_tag, is_active);

-- 내장 검증 공식 드론 전경 2장 기본 시드 (초기 구동 및 테스트 시 즉시 사용 가능)
INSERT INTO public.campus_media_assets (
    id, scope, dept_slug, dept_name, title, description, scene_tag,
    storage_key, thumb_storage_key, source_page_url, source_image_url,
    width, height, file_size_bytes, quality_score, clean_recommended,
    has_banner_text, source_type, is_active
) VALUES
(
    'builtin-cnsu-summer', 'UNIVERSITY', NULL, '학교 전체',
    '충남도립대학교 본관·학생회관 (여름 항공 전경)',
    '담쟁이 덩굴이 덮인 붉은 벽돌 본관, 학생회관, 푸른 칠갑산 자락이 담긴 충남도립대학교 공식 여름 항공 전경',
    'CAMPUS_AERIAL',
    '/samples/campus/cnsu-campus-summer.jpg', '/samples/campus/cnsu-campus-summer.jpg',
    'https://www.cnsu.ac.kr/univ/promotion/photo-gallery.do', '/samples/campus/cnsu-campus-summer.jpg',
    1024, 576, 0, 96, TRUE, FALSE, 'BUILTIN_OFFICIAL', TRUE
),
(
    'builtin-cnsu-spring', 'UNIVERSITY', NULL, '학교 전체',
    '충남도립대학교 전체 캠퍼스 (봄 벚꽃 항공 전경)',
    '벚꽃 핀 교정, 넓은 운동장, 기숙사, 해오름관, 칠갑산 자락이 한눈에 담긴 충남도립대학교 공식 봄 전체 항공 전경',
    'CAMPUS_AERIAL',
    '/samples/campus/cnsu-campus-spring.jpg', '/samples/campus/cnsu-campus-spring.jpg',
    'https://www.cnsu.ac.kr/univ/promotion/photo-gallery.do', '/samples/campus/cnsu-campus-spring.jpg',
    1024, 587, 0, 96, TRUE, FALSE, 'BUILTIN_OFFICIAL', TRUE
)
ON CONFLICT (id) DO NOTHING;

-- 6. 브랜드 통일 (입학홍보처 -> 충남도립대학교) 및 링크 공개 레거시 정리
ALTER TABLE public.scenario_presets
    ALTER COLUMN dept SET DEFAULT '충남도립대학교';

UPDATE public.scenario_presets
SET dept = '충남도립대학교',
    updated_at = NOW()
WHERE dept = '입학홍보처';

UPDATE public.content_requests
SET status = 'PUBLISH_PENDING',
    updated_at = NOW()
WHERE status = 'PUBLISH_SCHEDULED';

COMMENT ON TABLE public.publications IS
    '[DEPRECATED] 내부 MP4 다운로드 전용 포털 전환으로 외부 링크 공개 기능 폐기 (감사 이력 보존용 읽기 전용)';
