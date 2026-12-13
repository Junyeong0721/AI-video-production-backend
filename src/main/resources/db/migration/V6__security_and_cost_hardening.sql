-- =============================================================================
-- V6: v2.16.1 보안·예산 무결성 강화 (QA Round 13)
-- 1. uploaded_media: 사진 Presign/Direct 업로드 소유자(owner_id) 기록 및 교차 사용자 하이재킹/무단 삭제 원천 차단
-- 2. ai_cost_ledger: 삭제(bulkDelete) 이후에도 월 예산 실발생 비용을 보존하는 Append-only 과금 원장
-- =============================================================================

CREATE TABLE IF NOT EXISTS uploaded_media (
    storage_key VARCHAR(512) PRIMARY KEY,
    owner_id    BIGINT       NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_uploaded_media_owner ON uploaded_media (owner_id);
CREATE INDEX IF NOT EXISTS idx_uploaded_media_created ON uploaded_media (created_at);

-- 기존 request_assets에 연결된 로컬 사진 키를 소유 요청 작성자 기준으로 멱등 백필
INSERT INTO uploaded_media (storage_key, owner_id, created_at)
SELECT ra.storage_key, r.requester_id, COALESCE(ra.created_at, NOW())
FROM request_assets ra
JOIN content_requests r ON r.id = ra.request_id
WHERE ra.storage_key IS NOT NULL
  AND ra.storage_key <> ''
ON CONFLICT (storage_key) DO NOTHING;

CREATE TABLE IF NOT EXISTS ai_cost_ledger (
    id          BIGSERIAL      PRIMARY KEY,
    request_id  BIGINT         NULL REFERENCES content_requests(id) ON DELETE SET NULL,
    source      VARCHAR(32)    NOT NULL,
    cost_usd    NUMERIC(10, 4) NOT NULL,
    billed_at   TIMESTAMPTZ    NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_ai_cost_ledger_billed_at ON ai_cost_ledger (billed_at);
CREATE INDEX IF NOT EXISTS idx_ai_cost_ledger_request_id ON ai_cost_ledger (request_id);

-- 기존 완료 컷 과금 및 요청 단위 잔여 과금(시안 생성 등)을 원장이 비어 있을 때만 1회 백필
INSERT INTO ai_cost_ledger (request_id, source, cost_usd, billed_at)
SELECT jct.request_id, 'CUT_BACKFILL', jct.cost_usd, COALESCE(jct.updated_at, jct.created_at, NOW())
FROM job_cut_tasks jct
WHERE jct.cost_usd > 0
  AND NOT EXISTS (SELECT 1 FROM ai_cost_ledger LIMIT 1);

INSERT INTO ai_cost_ledger (request_id, source, cost_usd, billed_at)
SELECT r.id,
       'REQUEST_BACKFILL',
       r.total_cost_usd - COALESCE((SELECT SUM(j.cost_usd) FROM job_cut_tasks j WHERE j.request_id = r.id), 0),
       COALESCE(r.created_at, NOW())
FROM content_requests r
WHERE r.total_cost_usd > COALESCE((SELECT SUM(j.cost_usd) FROM job_cut_tasks j WHERE j.request_id = r.id), 0)
  AND NOT EXISTS (SELECT 1 FROM ai_cost_ledger WHERE source = 'REQUEST_BACKFILL' AND request_id = r.id);
