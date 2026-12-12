-- =============================================================================
-- v2.16 추가 마이그레이션: 참조 사진 장소/역할 태그 및 사용자 설명 컬럼 추가
-- - V1__init.sql(17개 테이블 · 릴레이션)은 일절 변경하지 않습니다.
-- - 사진마다 장소/역할(CAMPUS_AERIAL, CLASSROOM_LAB, FACILITY, CHARACTER, EVENT)과
--   한 줄 설명을 저장해 프롬프트 코치·30초 6컷 자동 매핑·Kling 다중 참조에 활용합니다.
-- =============================================================================

ALTER TABLE request_assets
    ADD COLUMN IF NOT EXISTS scene_tag   VARCHAR(40),
    ADD COLUMN IF NOT EXISTS description VARCHAR(300);
