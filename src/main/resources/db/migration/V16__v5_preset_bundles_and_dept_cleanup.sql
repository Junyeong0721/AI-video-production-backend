-- =============================================================================
-- V16: v5.0 시나리오 프리셋 스튜디오 풀번들 확장 & '입학홍보처' 잔여 부서명 정리
-- - scenario_presets에 TVCF 템플릿·자막 스타일·화면비·AI BGM·시네마 색보정 컬럼 추가
-- - V15 공모전 대상형 4종 + 주요 학과 프리셋에 auto_official_photos = TRUE 및
--   검증된 방송국급 스타일 번들(20초 · studio_frame/cinema_trailer · cinema_gradient) 기본 적용
-- - users 테이블의 과거 '입학홍보처' 부서명을 공식 대학명 '충남도립대학교'로 정리
-- =============================================================================

ALTER TABLE public.scenario_presets
    ADD COLUMN IF NOT EXISTS tvcf_template VARCHAR(32) NOT NULL DEFAULT 'studio_frame',
    ADD COLUMN IF NOT EXISTS subtitle_style VARCHAR(32) NOT NULL DEFAULT 'cinema_gradient',
    ADD COLUMN IF NOT EXISTS aspect_ratio VARCHAR(16) NOT NULL DEFAULT '16:9',
    ADD COLUMN IF NOT EXISTS bgm_preset VARCHAR(32) NOT NULL DEFAULT 'none',
    ADD COLUMN IF NOT EXISTS color_look VARCHAR(32) NOT NULL DEFAULT 'auto';

-- V15 공모전 대상형 4종: 학과 공식 DSLR 자동 추천 + 수상작 검증 스튜디오 번들 장착
UPDATE public.scenario_presets
SET auto_official_photos = TRUE,
    tvcf_template = 'studio_frame',
    subtitle_style = 'cinema_gradient',
    aspect_ratio = '16:9',
    bgm_preset = 'trendy_beat',
    color_look = 'clean_campus',
    updated_at = NOW()
WHERE code = 'contest-comeng-allin-20s';

UPDATE public.scenario_presets
SET auto_official_photos = TRUE,
    tvcf_template = 'cinema_trailer',
    subtitle_style = 'cinema_gradient',
    aspect_ratio = '16:9',
    bgm_preset = 'warm_piano',
    color_look = 'warm_golden',
    updated_at = NOW()
WHERE code = 'contest-culinary-chef-20s';

UPDATE public.scenario_presets
SET auto_official_photos = TRUE,
    tvcf_template = 'studio_frame',
    subtitle_style = 'cinema_gradient',
    aspect_ratio = '16:9',
    bgm_preset = 'campus_bright',
    color_look = 'clean_campus',
    updated_at = NOW()
WHERE code = 'contest-public-service-20s';

UPDATE public.scenario_presets
SET auto_official_photos = TRUE,
    tvcf_template = 'studio_frame',
    subtitle_style = 'cinema_gradient',
    aspect_ratio = '9:16',
    bgm_preset = 'trendy_beat',
    color_look = 'cinema_2383',
    updated_at = NOW()
WHERE code = 'contest-fire-hero-20s';

-- 기존 기본 학과/입시 프리셋은 V10/V11 정책(auto_official_photos=FALSE + 명시적 preset_photos_json)을 유지하면서
-- 검증된 TVCF 스타일 번들(템플릿·자막·BGM·색보정)을 함께 적용합니다.
UPDATE public.scenario_presets
SET tvcf_template = 'neon_pop',
    subtitle_style = 'cinema_gradient',
    aspect_ratio = '16:9',
    bgm_preset = 'campus_bright',
    color_look = 'vibrant_pop',
    updated_at = NOW()
WHERE code IN ('admission-early-scholarship', 'dept-computer-engineering');

UPDATE public.scenario_presets
SET tvcf_template = 'studio_frame',
    subtitle_style = 'cinema_gradient',
    aspect_ratio = '16:9',
    bgm_preset = 'campus_bright',
    color_look = 'clean_campus',
    updated_at = NOW()
WHERE code IN ('dept-public-police-admin', 'dept-culinary-therapy-interview80');

-- 과거 '입학홍보처' 표기를 충남도립대학교 공식명으로 일괄 정리
UPDATE public.users
SET dept = '충남도립대학교'
WHERE dept = '입학홍보처';
