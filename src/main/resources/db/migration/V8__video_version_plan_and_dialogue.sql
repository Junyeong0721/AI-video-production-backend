-- 충남도립대학교 입시 홍보영상 포털 | 2026/12/17 | PostgreSQL 16+
-- 기존 main의 V1~V7 적용 후 Flyway가 한 번 실행한다.
-- 2026/12/12 기획 내용: 요청별 장면 조회는 request_scenes 뷰로 제공한다.
-- 현재 백엔드에서 사용하는 시안 테이블·선택 컬럼 및 V7 원본 추적 구조를 보존한다.
-- 2026/12/14 기획 내용: 버전별 시나리오와 화자별 대사 및 표시 시각을 보관한다.

-- 1. 선택한 시안 한 건의 장면만 표시한다. 미선택 시 백엔드와 같이 코드순 첫 시안을 쓴다.
-- 다른 요청의 시안 ID가 잘못 입력돼도 그 요청의 장면은 노출되지 않는다.
CREATE VIEW public.request_scenes AS
SELECT s.id, r.id AS request_id, p.id AS proposal_id, s.scene_no, s.duration_sec,
       s.time_range_label, s.label, s.bg, s.image_url, s.narration_ko,
       s.visual_prompt_en, s.photo_id
FROM public.content_requests AS r
JOIN LATERAL (
    SELECT rp.id
    FROM public.request_proposals AS rp
    WHERE rp.request_id = r.id
      AND (NULLIF(btrim(r.selected_proposal_id), '') IS NULL OR rp.id = r.selected_proposal_id)
    ORDER BY rp.code
    LIMIT 1
) AS p ON true
JOIN public.proposal_scenes AS s ON s.proposal_id = p.id;

COMMENT ON VIEW public.request_scenes IS '요청별 선택 시안의 장면 조회. 미선택 시 코드순 첫 시안.';

-- 2. 새 버전을 저장하는 시점의 시나리오를 보관한다.
-- 과거 버전은 당시의 원문을 확정할 수 없으므로 빈 객체를 유지한다.
ALTER TABLE public.video_versions
    ADD COLUMN plan_snapshot_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    ADD CONSTRAINT ck_video_versions_plan_object
        CHECK (jsonb_typeof(plan_snapshot_json) = 'object');

COMMENT ON COLUMN public.video_versions.plan_snapshot_json IS
    '영상 버전 저장 시점의 시나리오. 빈 객체는 기록된 시나리오가 없음을 뜻한다.';

-- 백엔드가 완성 시나리오를 직접 보내면 그 값을 우선한다.
-- 현재 백엔드처럼 시나리오를 생략하면 요청과 선택 시안에서 채운다.
-- 같은 버전의 자막 수정이나 재저장으로 기존 스냅샷을 덮어쓰지 않는다.
CREATE FUNCTION public.capture_video_version_plan()
RETURNS trigger
LANGUAGE plpgsql
SET search_path = pg_catalog, public
AS $fn$
BEGIN
    IF NEW.plan_snapshot_json = '{}'::jsonb THEN
        SELECT jsonb_build_object(
            'title', r.title, 'dept', r.dept, 'purpose', r.purpose,
            'durationSec', r.duration_sec, 'scriptMode', r.script_mode,
            'scriptText', r.script_text, 'proposalId', p.id,
            'proposalCode', p.code, 'proposalName', p.name, 'tone', p.tone,
            'scenes', COALESCE((
                SELECT jsonb_agg(jsonb_build_object(
                    'sceneNo', s.scene_no, 'durationSec', s.duration_sec,
                    'timeRangeLabel', s.time_range_label, 'label', s.label,
                    'narrationKo', s.narration_ko, 'visualPromptEn', s.visual_prompt_en,
                    'photoId', s.photo_id, 'bg', s.bg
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

CREATE TRIGGER trg_capture_video_version_plan
    BEFORE INSERT ON public.video_versions
    FOR EACH ROW EXECUTE FUNCTION public.capture_video_version_plan();

-- 3. 자막은 버전의 cues_json 배열에 저장한다. 시각은 영상 시작 기준 초 단위다.
-- [{"index":1,"sceneLabel":"정문","speaker":"주인공","text":"여기 맞아?","startSec":0.5,"endSec":1.9},
--  {"index":2,"sceneLabel":"정문","speaker":"친구","text":"맞아!","startSec":2.0,"endSec":2.8}]
-- 안내 자막은 speaker에 null을 넣을 수 있다. 기존 백엔드는 화자를 보내지 않으므로
-- index가 있는 기존 자막도 허용한다. DB는 화자 이름을 추측하지 않는다.
ALTER TABLE public.video_versions
    ADD CONSTRAINT ck_video_versions_cues CHECK (
        jsonb_typeof(cues_json) = 'array'
        AND cues_json = jsonb_path_query_array(cues_json, '$[*] ? (
            @.type() == "object"
            && ((@.speaker.type() == "string" && @.speaker like_regex "[^[:space:]]")
                || @.speaker.type() == "null"
                || (!exists(@.speaker) && @.index.type() == "number"))
            && @.text.type() == "string" && @.text like_regex "[^[:space:]]"
            && @.startSec.type() == "number" && @.endSec.type() == "number"
            && @.startSec >= 0 && @.endSec > @.startSec
        )')
    ) NOT VALID;

-- 이미 저장된 형식이 다른 자막은 임의 수정하지 않는다. 새로 쓸 때는 위 조건이 적용된다.
DO $validate$
BEGIN
    ALTER TABLE public.video_versions VALIDATE CONSTRAINT ck_video_versions_cues;
EXCEPTION WHEN check_violation THEN
    RAISE WARNING '기존 자막 중 확인이 필요한 행이 있습니다. ck_video_versions_cues 검증이 보류되었습니다.';
END;
$validate$;

COMMENT ON COLUMN public.video_versions.cues_json IS
    '화자(speaker), 대사(text), 시작·종료 시각(startSec, endSec). 기존 index 기반 자막도 허용한다.';
