-- =============================================================================
-- v2.14 추가 마이그레이션: 역할별 기능 권한 플래그 (system_policies 확장)
-- - V1__init.sql(17개 테이블 · 릴레이션)은 일절 변경하지 않습니다.
-- - 기본값: MP4 로컬 다운로드(downloadMp4)는 ADMIN 전용, 필요 시 관리자가 S08에서 선별 인가 가능
-- =============================================================================

ALTER TABLE system_policies
    ADD COLUMN IF NOT EXISTS role_permissions_json JSONB NOT NULL DEFAULT '{
      "REQUESTER": {
        "createRequest": true,
        "downloadMp4": false,
        "manageTriggers": false,
        "retryFailed": false,
        "reviewVideo": false,
        "publishVideo": false,
        "manageSettings": false
      },
      "REVIEWER": {
        "createRequest": false,
        "downloadMp4": false,
        "manageTriggers": false,
        "retryFailed": false,
        "reviewVideo": true,
        "publishVideo": false,
        "manageSettings": false
      },
      "ADMIN": {
        "createRequest": true,
        "downloadMp4": true,
        "manageTriggers": true,
        "retryFailed": true,
        "reviewVideo": true,
        "publishVideo": true,
        "manageSettings": true
      }
    }'::jsonb;
