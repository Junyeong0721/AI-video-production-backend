package kr.cnsu.shortsapi.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import kr.cnsu.shortsapi.ai.worker.PipelineJobWorker;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.publication.scheduler.PublicationScheduler;
import kr.cnsu.shortsapi.support.ApiTestSupport;
import kr.cnsu.shortsapi.trigger.scheduler.AutoTriggerScheduler;
import kr.cnsu.shortsapi.user.entity.User;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 전체 AI 영상 제작 라이프사이클(문서 실추출 → 10슬롯 코칭 → 3안 기획 → 시안 선택 → {@link PipelineJobWorker} 실행 →
 * 자막/컷 부분 재생성 → 취소/반려/재시도 상태머신 → 예약 배포 스케줄러 → 입시 D-n 자동 트리거)을
 * 실제 PostgreSQL과 MockMvc로 검증하는 핵심 종단 간(E2E) 통합 테스트 스위트.
 *
 * <p><b>검증 대상 계약</b>:
 * <ul>
 *   <li>Apache POI(DOCX)·PDFBox(PDF) 실파일 텍스트/팩트 추출 및 {@code /clarify} 자동 완성</li>
 *   <li>버전별 컷 재사용($0), 자막 교정 보존, 서명 URL(403/200) 접근 제어, 비용 상한 도달 시 $0 COMPOSE 무료 재시도</li>
 *   <li>반려({@code REJECTED})·부분 재생성·취소({@code /cancel})·재시도({@code /retry}) 복합 전이에서의 잡 유형·버전·상태 불변성</li>
 *   <li>{@link PublicationScheduler} 예약 배포 실행 및 {@link AutoTriggerScheduler} 일일 멱등성·권한 알림 격리</li>
 * </ul>
 * <p><b>유료 API 격리 ($0)</b>: {@link ApiTestSupport}의 테스트 프로필({@code app.ai.mode=stub}, {@code app.ai.llm.mode=stub},
 * 빈 Kling API 키) 위에서 실행되므로 모든 LLM·Kling·TTS 호출이 로컬 stub 어댑터로 처리되어 유료 API 과금은 0원입니다.
 */
class PipelineAndSchedulerApiTests extends ApiTestSupport {

    @Autowired
    private PipelineJobWorker pipelineJobWorker;

    @Autowired
    private AutoTriggerScheduler autoTriggerScheduler;

    @Autowired
    private PublicationScheduler publicationScheduler;

    // ==========================================================================
    // 1. 풀 E2E 제작·문서 추출·부분 재생성·예약 배포 흐름
    // ==========================================================================

    /**
     * DRAFT 생성부터 DOCX/PDF 실파일 업로드·팩트 추출, 10슬롯 코칭, 3안 생성·확정, v1 워커 실행,
     * 서명 URL 검증, 2번 컷 부분 재생성(v2, 1·3번 컷 $0 재사용), 검수 승인, 예약 배포 자동 게시 및
     * 요청자 알림 URL({@code /review}) 안내까지 전체 운영 시나리오를 한 번에 검증한다.
     */
    @Test
    void fullEndToEndWithDocxPdfExtractionClarifyProposalsWorkerPartialRegenAndScheduledPublish() throws Exception {
        User requester = createUser(UserRole.REQUESTER);
        User reviewer = createUser(UserRole.REVIEWER);
        User admin = createUser(UserRole.ADMIN);

        // 1) DRAFT 생성 (15초, 9:16 세로형)
        MvcResult created = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "컴퓨터공학과 2027 수시 홍보",
                                  "dept": "컴퓨터공학과",
                                  "purpose": "전액장학금과 AI 실습실 안내",
                                  "durationSec": 15,
                                  "resolution": "720p",
                                  "aspectRatio": "9:16",
                                  "bgmPreset": "trendy_beat",
                                  "scriptMode": "AI",
                                  "scriptText": "",
                                  "ttsVoice": "ko_male_trust",
                                  "subtitleStyle": "clean_white",
                                  "showAiWatermark": true,
                                  "desiredPublishDate": "2026-12-25",
                                  "status": "DRAFT"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        Long reqId = ((Number) JsonPath.read(created.getResponse().getContentAsString(), "$.id")).longValue();

        // 2) 실제 DOCX 업로드 → Apache POI 본문 텍스트·팩트 추출 확인
        MockMultipartFile docxFile = new MockMultipartFile(
                "file",
                "컴공_모집요강.docx",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                buildSampleDocx("2027 수시 1차 전액장학금 전원 지원", "AI 소프트웨어 실습실 GPU 장비 구축")
        );
        mockMvc.perform(multipart("/api/v1/requests/" + reqId + "/documents")
                        .file(docxFile)
                        .header("Authorization", bearer(requester)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.facts[0]").value("2027 수시 1차 전액장학금 전원 지원"));

        // 3) 실제 PDF 업로드 → PDFBox 본문 텍스트·팩트 추출 확인
        MockMultipartFile pdfFile = new MockMultipartFile(
                "file",
                "admission_guide.pdf",
                "application/pdf",
                buildSamplePdf("CNSU 2027 Full Scholarship Admission Guide")
        );
        mockMvc.perform(multipart("/api/v1/requests/" + reqId + "/documents")
                        .file(pdfFile)
                        .header("Authorization", bearer(requester)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.facts[0]").value("CNSU 2027 Full Scholarship Admission Guide"));

        // 4) POST /clarify → v2.13 10개 항목 다중 턴 프롬프트 코치 + DOCX/PDF 추출 팩트 + 자동 완성 검증
        MvcResult clarifyRes = mockMvc.perform(post("/api/v1/requests/" + reqId + "/clarify")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"title":"컴퓨터공학과 2027 수시 홍보","dept":"컴퓨터공학과","purpose":"전액장학금","durationSec":15,"documentIds":[]}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.slots.length()").value(10))
                .andExpect(jsonPath("$.turn").value(1))
                .andExpect(jsonPath("$.refinedPromptPreview").isNotEmpty())
                .andReturn();
        java.util.List<String> extractedFacts = JsonPath.read(
                clarifyRes.getResponse().getContentAsString(), "$.extractedFacts");
        assertThat(extractedFacts).contains(
                "2027 수시 1차 전액장학금 전원 지원",
                "CNSU 2027 Full Scholarship Admission Guide"
        );
        // 2턴 자동 완성(autoFillRemaining=true) -> 100% 완성 & readyForGeneration=true
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/clarify")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"title":"컴퓨터공학과 2027 수시 홍보","dept":"컴퓨터공학과","purpose":"전액장학금","durationSec":15,"documentIds":[],"autoFillRemaining":true}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.completionScore").value(100))
                .andExpect(jsonPath("$.readyForGeneration").value(true))
                .andExpect(jsonPath("$.questions.length()").value(0));

        // 5) POST /proposals → 3안(A/B/C) 생성 + 남학생 동적 화자(He) + 1번 드론 컷 레퍼런스 제외 + 9:16 반영 확인
        MvcResult propRes = mockMvc.perform(post("/api/v1/requests/" + reqId + "/proposals")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "컴퓨터공학과 2027 수시 홍보",
                                  "dept": "컴퓨터공학과",
                                  "purpose": "전액장학금과 AI 실습실 안내",
                                  "durationSec": 15,
                                  "resolution": "720p",
                                  "aspectRatio": "9:16",
                                  "bgmPreset": "trendy_beat",
                                  "scriptMode": "AI",
                                  "scriptText": "",
                                  "selectedFacts": ["2027 수시 1차 전액장학금 전원 지원"],
                                  "clarifyAnswers": {
                                    "q1": ["등록금 0원 (전액장학금)", "최신 실습실·기숙사"],
                                    "q4": ["예 · 주인공이 직접 말하는 영상"],
                                    "q5": ["대학생(남)"]
                                  }
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PROPOSAL_READY"))
                .andExpect(jsonPath("$.proposals.length()").value(3))
                .andReturn();
        String propBody = propRes.getResponse().getContentAsString();
        String propId = JsonPath.read(propBody, "$.proposals[0].id");
        String scene1Prompt = JsonPath.read(propBody, "$.proposals[0].scenes[0].visualPromptEn");
        String scene2Prompt = JsonPath.read(propBody, "$.proposals[0].scenes[1].visualPromptEn");
        assertThat(scene1Prompt).contains("vertical 9:16").doesNotContain("same character as the reference image");
        assertThat(scene2Prompt).contains("same character as the reference image").contains("He (Korean university student (male)) says in Korean");

        // 6) 시안 확정 → QUEUED + pipeline_jobs 큐 등록
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/proposals/" + propId + "/select")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"resolution\":\"720p\",\"aspectRatio\":\"9:16\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("QUEUED"));

        // 7) PipelineJobWorker 1회 실행 → 5단계 DONE · job_cut_tasks 3건 · v1 MP4 생성 · REVIEW_PENDING 전환
        assertThat(pipelineJobWorker.processNextQueuedJob()).isTrue();

        MvcResult afterV1 = mockMvc.perform(get("/api/v1/requests/" + reqId)
                        .header("Authorization", bearer(reviewer)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REVIEW_PENDING"))
                .andExpect(jsonPath("$.currentVersion").value(1))
                .andExpect(jsonPath("$.versions.length()").value(1))
                .andExpect(jsonPath("$.versions[0].cues.length()").value(3))
                .andReturn();
        String v1VideoUrl = JsonPath.read(afterV1.getResponse().getContentAsString(), "$.versions[0].videoUrl");
        assertThat(v1VideoUrl).startsWith("/api/v1/files/videos/").contains("?exp=").contains("&sig=");

        // 실제 생성된 v1 MP4 서명 URL 200 OK · 미서명 URL 403 차단 검증
        mockMvc.perform(get(v1VideoUrl))
                .andExpect(status().isOk());
        mockMvc.perform(get(v1VideoUrl.substring(0, v1VideoUrl.indexOf('?'))))
                .andExpect(status().isForbidden());

        String v1Cut1Interaction = jdbcTemplate.queryForObject(
                "SELECT interaction_id FROM job_cut_tasks WHERE request_id = ? AND version = 1 AND scene_no = 1",
                String.class, reqId);
        String v1Cut2Interaction = jdbcTemplate.queryForObject(
                "SELECT interaction_id FROM job_cut_tasks WHERE request_id = ? AND version = 1 AND scene_no = 2",
                String.class, reqId);

        // 8) POST /regenerate (2번 컷만 부분 재생성) → QUEUED · v2 · PARTIAL_REGEN 검수이력
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/regenerate")
                        .header("Authorization", bearer(reviewer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"target":"CLIPS","sceneNos":[2],"resolution":"720p","comment":"2번 컷 실습실 구도 개선 요청"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("QUEUED"))
                .andExpect(jsonPath("$.currentVersion").value(2))
                .andExpect(jsonPath("$.reviews[0].decision").value("PARTIAL_REGEN"));

        // 9) 워커 실행 → 2번 컷만 신규 생성(비용 청구), 1·3번 컷은 v1 재사용($0) 검증
        assertThat(pipelineJobWorker.processNextQueuedJob()).isTrue();

        Map<String, Object> v2Cut1 = jdbcTemplate.queryForMap(
                "SELECT interaction_id, cost_usd FROM job_cut_tasks WHERE request_id = ? AND version = 2 AND scene_no = 1",
                reqId);
        Map<String, Object> v2Cut2 = jdbcTemplate.queryForMap(
                "SELECT interaction_id, cost_usd FROM job_cut_tasks WHERE request_id = ? AND version = 2 AND scene_no = 2",
                reqId);
        assertThat(v2Cut1.get("interaction_id")).isEqualTo(v1Cut1Interaction);
        assertThat((BigDecimal) v2Cut1.get("cost_usd")).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(v2Cut2.get("interaction_id")).isNotEqualTo(v1Cut2Interaction);
        assertThat((BigDecimal) v2Cut2.get("cost_usd")).isGreaterThan(BigDecimal.ZERO);

        // 10) 검수 승인 → 예약 배포 생성 → 예약 시각 도래 시 PublicationScheduler 자동 게시 검증
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/review")
                        .header("Authorization", bearer(reviewer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"APPROVED\",\"comment\":\"v2 컷 개선 완료, 승인합니다.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PUBLISH_PENDING"));

        MvcResult pubRes = mockMvc.perform(post("/api/v1/publications")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"requestId":%d,"mode":"SCHEDULED","scheduledAt":"2029-01-10T10:00"}
                                """.formatted(reqId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("SCHEDULED"))
                .andReturn();
        Long pubId = ((Number) JsonPath.read(pubRes.getResponse().getContentAsString(), "$.id")).longValue();

        // 예약 시각을 과거로 당긴 뒤 스케줄러 실행 → 자동 PUBLISHED + externalUrl 발급
        jdbcTemplate.update("UPDATE publications SET scheduled_at = NOW() - INTERVAL '1 minute' WHERE id = ?", pubId);
        int publishedCount = publicationScheduler.publishDueScheduled(Instant.now());
        assertThat(publishedCount).isEqualTo(1);

        String pubStatus = jdbcTemplate.queryForObject("SELECT status FROM publications WHERE id = ?", String.class, pubId);
        String reqStatus = jdbcTemplate.queryForObject("SELECT status FROM content_requests WHERE id = ?", String.class, reqId);
        assertThat(pubStatus).isEqualTo("PUBLISHED");
        assertThat(reqStatus).isEqualTo("PUBLISHED");

        // 예약 배포 완료 시 요청자 알림은 관리자 전용 /publications가 아닌 검수실(/review)로 안내되어야 함
        String requesterNotifUrl = jdbcTemplate.queryForObject(
                "SELECT target_url FROM notifications WHERE target_user_id = ? AND message LIKE '예약하신 %' ORDER BY id DESC LIMIT 1",
                String.class, requester.getId());
        assertThat(requesterNotifUrl).isEqualTo("/requests/" + reqId + "/review");
    }

    // ==========================================================================
    // 2. 입시 일정 D-n 자동 초안 트리거 스케줄러
    // ==========================================================================

    /**
     * 기준일 D-7 조건이 도래한 입시 일정에 대해 {@link AutoTriggerScheduler}가 자동 초안을 정확히 1건 생성하고,
     * 같은 날 재실행 시 중복 생성하지 않는 멱등성과 관리자 소유 초안 알림이 일반 {@code REQUESTER}에게
     * 잘못 발송되지 않는 권한 격리를 검증한다.
     */
    @Test
    void autoTriggerSchedulerCreatesDraftOncePerDayWhenDue() {
        createUser(UserRole.ADMIN);
        User requester = createUser(UserRole.REQUESTER);
        LocalDate todayKst = LocalDate.now(ZoneId.of("Asia/Seoul"));
        LocalDate baseDate = todayKst.plusDays(7);

        Long scheduleId = jdbcTemplate.queryForObject(
                "INSERT INTO admission_schedules (name, base_date) VALUES (?, ?) RETURNING id",
                Long.class, "테스트 입시 일정", java.sql.Date.valueOf(baseDate));
        jdbcTemplate.update(
                "INSERT INTO auto_triggers (name, schedule_id, offset_days, duration_sec, tts_voice, active) "
                        + "VALUES ('수시 D-7 자동 홍보', ?, 7, 20, 'ko_female_bright', TRUE)",
                scheduleId);

        int firstRun = autoTriggerScheduler.triggerDueRules(todayKst);
        assertThat(firstRun).isGreaterThanOrEqualTo(1);

        Integer createdCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM content_requests WHERE title LIKE '[자동생성] 수시 D-7 자동 홍보%'",
                Integer.class);
        assertThat(createdCount).isEqualTo(1);

        // 관리자 소유 자동 초안 알림은 타 REQUESTER에게 발송되지 않아야 함 (403 막다른 길 차단)
        Integer requesterNotifCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM notifications WHERE (target_user_id = ? OR audience_roles_json::text LIKE '%REQUESTER%') AND message LIKE '%[자동생성]%'",
                Integer.class, requester.getId());
        assertThat(requesterNotifCount).isZero();

        // 같은 날 재실행 시 중복 생성 차단(멱등성)
        int secondRun = autoTriggerScheduler.triggerDueRules(todayKst);
        assertThat(secondRun).isZero();
    }

    // ==========================================================================
    // 3. 연속 버전 상태머신 · 자막 보존 · 취소/반려/재시도 회귀
    // ==========================================================================

    /**
     * v1 → v2(SUBTITLE_ONLY) → v3 취소/재실행 → 반려 후 v4 재제출/취소 → COMPOSE 실패 재시도까지
     * 복잡한 다중 버전 전이에서의 회귀 불변 조건을 검증한다.
     *
     * <p>불변 조건: 자막 수정 내용 보존, 경량 자막 재합성 이후에도 v1 컷 $0 재사용, 취소 시 누적 비용 보존 및
     * 직전 상태(REVIEW_PENDING 또는 REJECTED) 정확한 복귀, 비용 상한 도달 상태에서도 COMPOSE 실패는 $0 무료 재시도 허용.
     */
    @Test
    void subtitlePreservationV3CutReuseCancelRestoreAndRejectedVNextFlow() throws Exception {
        User requester = createUser(UserRole.REQUESTER);
        User reviewer = createUser(UserRole.REVIEWER);

        // 1) 15초 요청 생성 + 시안 생성 + 확정 + v1 워커 완주
        MvcResult created = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "상태머신 연속 버전 회귀 테스트",
                                  "dept": "컴퓨터공학과",
                                  "purpose": "버전 이력 보존 검증",
                                  "durationSec": 15,
                                  "resolution": "720p",
                                  "aspectRatio": "16:9",
                                  "bgmPreset": "campus_bright",
                                  "scriptMode": "AI",
                                  "scriptText": "",
                                  "ttsVoice": "ko_female_bright",
                                  "subtitleStyle": "clean_white",
                                  "showAiWatermark": true,
                                  "desiredPublishDate": "2026-12-25",
                                  "status": "DRAFT"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        Long reqId = ((Number) JsonPath.read(created.getResponse().getContentAsString(), "$.id")).longValue();

        MvcResult propRes = mockMvc.perform(post("/api/v1/requests/" + reqId + "/proposals")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "상태머신 연속 버전 회귀 테스트",
                                  "dept": "컴퓨터공학과",
                                  "purpose": "버전 이력 보존 검증",
                                  "durationSec": 15,
                                  "resolution": "720p",
                                  "aspectRatio": "16:9",
                                  "bgmPreset": "campus_bright",
                                  "scriptMode": "AI",
                                  "scriptText": "",
                                  "selectedFacts": [],
                                  "clarifyAnswers": {}
                                }
                                """))
                .andExpect(status().isOk())
                .andReturn();
        String propId = JsonPath.read(propRes.getResponse().getContentAsString(), "$.proposals[0].id");

        mockMvc.perform(post("/api/v1/requests/" + reqId + "/proposals/" + propId + "/select")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"resolution\":\"720p\"}"))
                .andExpect(status().isOk());
        assertThat(pipelineJobWorker.processNextQueuedJob()).isTrue();

        String v1Cut1Id = jdbcTemplate.queryForObject(
                "SELECT interaction_id FROM job_cut_tasks WHERE request_id = ? AND version = 1 AND scene_no = 1",
                String.class, reqId);
        BigDecimal costAfterV1 = jdbcTemplate.queryForObject(
                "SELECT total_cost_usd FROM content_requests WHERE id = ?", BigDecimal.class, reqId);
        assertThat(costAfterV1).isGreaterThan(BigDecimal.ZERO);

        // 2) v1 자막 $0 수정 → SUBTITLE_ONLY v2 실행 → v2 자막 보존 검증
        mockMvc.perform(patch("/api/v1/requests/" + reqId + "/versions/1/subtitles")
                        .header("Authorization", bearer(reviewer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "cues": [
                                    {"index":1,"startSec":0,"endSec":5,"sceneLabel":"1컷","text":"교정된 자막 보존 확인"},
                                    {"index":2,"startSec":5,"endSec":10,"sceneLabel":"2컷","text":"두 번째 컷 자막"},
                                    {"index":3,"startSec":10,"endSec":15,"sceneLabel":"3컷","text":"세 번째 컷 자막"}
                                  ]
                                }
                                """))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/requests/" + reqId + "/regenerate")
                        .header("Authorization", bearer(reviewer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"target\":\"SUBTITLE\",\"comment\":\"자막 경량 재합성\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentVersion").value(2));
        assertThat(pipelineJobWorker.processNextQueuedJob()).isTrue();

        // 3) v3 부분 재생성 큐 등록 후 취소 → 누적 비용 보존 + 직전 완료 버전(v2) REVIEW_PENDING 복귀 확인
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/regenerate")
                        .header("Authorization", bearer(reviewer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"target\":\"CLIPS\",\"sceneNos\":[2],\"resolution\":\"720p\",\"comment\":\"취소 테스트\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentVersion").value(3));

        mockMvc.perform(post("/api/v1/requests/" + reqId + "/cancel")
                        .header("Authorization", bearer(requester)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REVIEW_PENDING"))
                .andExpect(jsonPath("$.currentVersion").value(2));
        BigDecimal costAfterCancel = jdbcTemplate.queryForObject(
                "SELECT total_cost_usd FROM content_requests WHERE id = ?", BigDecimal.class, reqId);
        assertThat(costAfterCancel).isEqualByComparingTo(costAfterV1);

        // 4) 다시 v3 2번 컷 부분 재생성 실행 → SUBTITLE_ONLY v2 이후에도 v1 1번 컷 $0 재사용 + 교정 자막 보존 검증
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/regenerate")
                        .header("Authorization", bearer(reviewer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"target\":\"CLIPS\",\"sceneNos\":[2],\"resolution\":\"720p\",\"comment\":\"2컷 개선\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentVersion").value(3));
        assertThat(pipelineJobWorker.processNextQueuedJob()).isTrue();

        String v3Cut1Id = jdbcTemplate.queryForObject(
                "SELECT interaction_id FROM job_cut_tasks WHERE request_id = ? AND version = 3 AND scene_no = 1",
                String.class, reqId);
        assertThat(v3Cut1Id).isEqualTo(v1Cut1Id);

        mockMvc.perform(get("/api/v1/requests/" + reqId).header("Authorization", bearer(reviewer)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.versions[2].cues[0].text").value("교정된 자막 보존 확인"));

        // 5) 반려(REJECTED) 후 수정 재제출 시 v3을 덮어쓰지 않고 v4로 분기 생성 검증
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/review")
                        .header("Authorization", bearer(reviewer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"REJECTED\",\"reasonCode\":\"SCRIPT_ERROR\",\"comment\":\"엔딩 멘트 보완 요청\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));

        mockMvc.perform(put("/api/v1/requests/" + reqId)
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "상태머신 연속 버전 회귀 테스트",
                                  "dept": "컴퓨터공학과",
                                  "purpose": "반려 반영 재제출",
                                  "durationSec": 15,
                                  "resolution": "720p",
                                  "aspectRatio": "16:9",
                                  "bgmPreset": "campus_bright",
                                  "scriptMode": "AI",
                                  "scriptText": "",
                                  "ttsVoice": "ko_female_bright",
                                  "subtitleStyle": "clean_white",
                                  "showAiWatermark": true,
                                  "desiredPublishDate": "2026-12-25",
                                  "status": "GENERATING"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("QUEUED"))
                .andExpect(jsonPath("$.currentVersion").value(4));

        // 6) 반려(REJECTED)된 v3의 재제출(v4 QUEUED)을 취소하면 REVIEW_PENDING이 아닌 REJECTED v3으로 복귀해야 함
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/cancel")
                        .header("Authorization", bearer(requester)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.currentVersion").value(3));

        // 7) COMPOSE 실패 시 요청당 비용 상한에 도달했더라도 $0 무료 재시도 허용 + 현재 버전 컷 보존 검증
        User admin = createUser(UserRole.ADMIN);
        jdbcTemplate.update(
                "UPDATE content_requests SET status = 'FAILED', total_cost_usd = (SELECT cost_limit_usd FROM system_policies WHERE id = 1) WHERE id = ?",
                reqId);
        jdbcTemplate.update(
                "UPDATE job_steps SET status = 'DONE', error_message = NULL WHERE request_id = ? AND step IN ('SCRIPT','TTS','CLIPS','SUBTITLE')",
                reqId);
        jdbcTemplate.update(
                "UPDATE job_steps SET status = 'FAILED', error_message = 'FFmpeg 일시 오류' WHERE request_id = ? AND step = 'COMPOSE'",
                reqId);
        jdbcTemplate.update("UPDATE pipeline_jobs SET status = 'FAILED' WHERE request_id = ? AND status IN ('QUEUED','RUNNING')", reqId);

        mockMvc.perform(post("/api/v1/requests/" + reqId + "/retry")
                        .header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("QUEUED"));

        assertThat(pipelineJobWorker.processNextQueuedJob()).isTrue();
        mockMvc.perform(get("/api/v1/requests/" + reqId).header("Authorization", bearer(reviewer)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REVIEW_PENDING"))
                .andExpect(jsonPath("$.currentVersion").value(3));
        String v3Cut1AfterRetry = jdbcTemplate.queryForObject(
                "SELECT interaction_id FROM job_cut_tasks WHERE request_id = ? AND version = 3 AND scene_no = 1",
                String.class, reqId);
        assertThat(v3Cut1AfterRetry).isEqualTo(v1Cut1Id);
    }

    /**
     * QA9 정밀 상태머신 회귀 시나리오 3가지를 검증한다.
     *
     * <p>불변 조건:
     * <ol>
     *   <li>{@code REJECTED} 이후 부분 재생성을 취소하면 중간 {@code PARTIAL_REGEN} 이력에 가리지 않고 {@code REJECTED}(v1)로 복귀</li>
     *   <li>{@code FULL} 재제출이 TTS 단계에서 실패 후 재시도해도 {@code job_type=FULL}이 유지되어 전 컷을 새로 생성</li>
     *   <li>2·3번 컷 부분 재생성이 2번 완료·3번 실패 후 재시도할 때 기완료된 2번 컷을 재사용하고 3번 컷 1개분($0.7850)만 추가 과금</li>
     * </ol>
     */
    @Test
    void retryPreservesOriginalJobSemanticsSkipsDoneCutsAndCancelRestoresRejectedAfterPartialRegen() throws Exception {
        User requester = createUser(UserRole.REQUESTER);
        User reviewer = createUser(UserRole.REVIEWER);
        User admin = createUser(UserRole.ADMIN);

        // 1) 15초 요청 생성 → 시안 생성 → 확정 → v1 완료
        MvcResult created = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "재시도·반려복귀 정밀 회귀 테스트",
                                  "dept": "컴퓨터공학과",
                                  "purpose": "QA9 백엔드 상태머신 검증",
                                  "durationSec": 15,
                                  "resolution": "720p",
                                  "aspectRatio": "16:9",
                                  "bgmPreset": "campus_bright",
                                  "scriptMode": "AI",
                                  "scriptText": "",
                                  "ttsVoice": "ko_female_bright",
                                  "subtitleStyle": "clean_white",
                                  "showAiWatermark": true,
                                  "desiredPublishDate": "2026-12-25",
                                  "status": "DRAFT"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        Long reqId = ((Number) JsonPath.read(created.getResponse().getContentAsString(), "$.id")).longValue();

        MvcResult propRes = mockMvc.perform(post("/api/v1/requests/" + reqId + "/proposals")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "재시도·반려복귀 정밀 회귀 테스트",
                                  "dept": "컴퓨터공학과",
                                  "purpose": "QA9 백엔드 상태머신 검증",
                                  "durationSec": 15,
                                  "resolution": "720p",
                                  "aspectRatio": "16:9",
                                  "bgmPreset": "campus_bright",
                                  "scriptMode": "AI",
                                  "scriptText": "",
                                  "selectedFacts": [],
                                  "clarifyAnswers": {}
                                }
                                """))
                .andExpect(status().isOk())
                .andReturn();
        String propId = JsonPath.read(propRes.getResponse().getContentAsString(), "$.proposals[0].id");

        mockMvc.perform(post("/api/v1/requests/" + reqId + "/proposals/" + propId + "/select")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"resolution\":\"720p\"}"))
                .andExpect(status().isOk());
        assertThat(pipelineJobWorker.processNextQueuedJob()).isTrue();
        String v1Cut1Id = jdbcTemplate.queryForObject(
                "SELECT interaction_id FROM job_cut_tasks WHERE request_id = ? AND version = 1 AND scene_no = 1",
                String.class, reqId);

        // 2) REJECTED -> PARTIAL_REGEN(v2) -> cancel() 시 PARTIAL_REGEN 이력에 가리지 않고 REJECTED(v1) 복귀 검증
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/review")
                        .header("Authorization", bearer(reviewer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"REJECTED\",\"reasonCode\":\"SCRIPT_ERROR\",\"comment\":\"2컷 구도 보완 요청\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));

        mockMvc.perform(post("/api/v1/requests/" + reqId + "/regenerate")
                        .header("Authorization", bearer(reviewer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"target\":\"CLIPS\",\"sceneNos\":[2],\"resolution\":\"720p\",\"comment\":\"부분 재생성 테스트\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("QUEUED"))
                .andExpect(jsonPath("$.currentVersion").value(2));

        mockMvc.perform(post("/api/v1/requests/" + reqId + "/cancel")
                        .header("Authorization", bearer(requester)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.currentVersion").value(1));

        // 3) FULL 재제출(v2)이 TTS 단계에서 실패 후 retryFailed() 시 FULL 잡 유형을 유지해 v2 전 컷을 새로 생성하는지 검증
        mockMvc.perform(put("/api/v1/requests/" + reqId)
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "재시도·반려복귀 정밀 회귀 테스트",
                                  "dept": "컴퓨터공학과",
                                  "purpose": "v2 FULL 재제출",
                                  "durationSec": 15,
                                  "resolution": "720p",
                                  "aspectRatio": "16:9",
                                  "bgmPreset": "campus_bright",
                                  "scriptMode": "AI",
                                  "scriptText": "",
                                  "ttsVoice": "ko_female_bright",
                                  "subtitleStyle": "clean_white",
                                  "showAiWatermark": true,
                                  "desiredPublishDate": "2026-12-25",
                                  "status": "GENERATING"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("QUEUED"))
                .andExpect(jsonPath("$.currentVersion").value(2));

        jdbcTemplate.update("UPDATE pipeline_jobs SET status = 'FAILED' WHERE request_id = ? AND status = 'QUEUED'", reqId);
        jdbcTemplate.update("UPDATE content_requests SET status = 'FAILED' WHERE id = ?", reqId);
        jdbcTemplate.update("UPDATE job_steps SET status = 'DONE' WHERE request_id = ? AND step = 'SCRIPT'", reqId);
        jdbcTemplate.update("UPDATE job_steps SET status = 'FAILED', error_message = 'TTS 일시 오류' WHERE request_id = ? AND step = 'TTS'", reqId);

        mockMvc.perform(post("/api/v1/requests/" + reqId + "/retry")
                        .header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("QUEUED"));

        String retriedV2JobType = jdbcTemplate.queryForObject(
                "SELECT job_type FROM pipeline_jobs WHERE request_id = ? AND status = 'QUEUED' ORDER BY id DESC LIMIT 1",
                String.class, reqId);
        assertThat(retriedV2JobType).isEqualTo("FULL");

        assertThat(pipelineJobWorker.processNextQueuedJob()).isTrue();
        String v2Cut1Id = jdbcTemplate.queryForObject(
                "SELECT interaction_id FROM job_cut_tasks WHERE request_id = ? AND version = 2 AND scene_no = 1",
                String.class, reqId);
        BigDecimal v2Cut1Cost = jdbcTemplate.queryForObject(
                "SELECT cost_usd FROM job_cut_tasks WHERE request_id = ? AND version = 2 AND scene_no = 1",
                BigDecimal.class, reqId);
        assertThat(v2Cut1Id).isNotEqualTo(v1Cut1Id);
        assertThat(v2Cut1Cost).isGreaterThan(BigDecimal.ZERO);

        // 4) PARTIAL_REGEN(CLIPS [2, 3]) v3가 2번 컷 완료 후 3번 컷에서 실패 → retry 시 2번 컷 이중 생성·과금 없이 3번 컷만 생성
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/regenerate")
                        .header("Authorization", bearer(reviewer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"target\":\"CLIPS\",\"sceneNos\":[2,3],\"resolution\":\"720p\",\"comment\":\"2·3컷 개선\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentVersion").value(3));

        Long v3OrigJobId = jdbcTemplate.queryForObject(
                "SELECT id FROM pipeline_jobs WHERE request_id = ? AND target_version = 3 AND status = 'QUEUED' ORDER BY id DESC LIMIT 1",
                Long.class, reqId);
        jdbcTemplate.update(
                "INSERT INTO job_cut_tasks (request_id, job_id, version, scene_no, interaction_id, prompt_en, duration_str, resolution, aspect_ratio, status, attempts, clip_s3_key, clip_public_url, cost_usd) "
                        + "VALUES (?, ?, 3, 2, 'v3-cut2-already-done', 'prompt', '5s', '720p', '16:9', 'DONE', 1, NULL, NULL, 0.4200)",
                reqId, v3OrigJobId);
        jdbcTemplate.update("UPDATE content_requests SET status = 'FAILED', total_cost_usd = total_cost_usd + 0.4200 WHERE id = ?", reqId);
        jdbcTemplate.update("UPDATE pipeline_jobs SET status = 'FAILED' WHERE id = ?", v3OrigJobId);
        jdbcTemplate.update("UPDATE job_steps SET status = 'DONE' WHERE request_id = ? AND step IN ('SCRIPT','TTS')", reqId);
        jdbcTemplate.update("UPDATE job_steps SET status = 'FAILED', error_message = '3컷 타임아웃' WHERE request_id = ? AND step = 'CLIPS'", reqId);
        BigDecimal costBeforeRetry = jdbcTemplate.queryForObject(
                "SELECT total_cost_usd FROM content_requests WHERE id = ?", BigDecimal.class, reqId);

        mockMvc.perform(post("/api/v1/requests/" + reqId + "/retry")
                        .header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("QUEUED"));
        assertThat(pipelineJobWorker.processNextQueuedJob()).isTrue();

        String v3Cut1Id = jdbcTemplate.queryForObject(
                "SELECT interaction_id FROM job_cut_tasks WHERE request_id = ? AND version = 3 AND scene_no = 1",
                String.class, reqId);
        String v3Cut2Id = jdbcTemplate.queryForObject(
                "SELECT interaction_id FROM job_cut_tasks WHERE request_id = ? AND version = 3 AND scene_no = 2",
                String.class, reqId);
        BigDecimal costAfterRetry = jdbcTemplate.queryForObject(
                "SELECT total_cost_usd FROM content_requests WHERE id = ?", BigDecimal.class, reqId);
        assertThat(v3Cut1Id).isEqualTo(v2Cut1Id);
        assertThat(v3Cut2Id).isEqualTo("v3-cut2-already-done");
        // 3번 컷 1개분(Kling 4.0 720p 5초 = $0.7850)만 추가 과금되었는지 확인
        assertThat(costAfterRetry.subtract(costBeforeRetry)).isEqualByComparingTo(new BigDecimal("0.7850"));
    }

    // ==========================================================================
    // 4. 테스트용 바이너리 문서(DOCX / PDF) 픽스처 빌더
    // ==========================================================================

    /** Apache POI로 메모리 상에서 유효한 Word(.docx) 바이트 배열을 동적 생성하는 픽스처 헬퍼 */
    private static byte[] buildSampleDocx(String... lines) throws Exception {
        try (XWPFDocument doc = new XWPFDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (String line : lines) {
                XWPFParagraph p = doc.createParagraph();
                p.createRun().setText(line);
            }
            doc.write(out);
            return out.toByteArray();
        }
    }

    /** Apache PDFBox로 메모리 상에서 텍스트 레이어가 포함된 유효한 PDF 바이트 배열을 동적 생성하는 픽스처 헬퍼 */
    private static byte[] buildSamplePdf(String line) throws Exception {
        try (PDDocument pdf = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            pdf.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(pdf, page)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                cs.newLineAtOffset(50, 700);
                cs.showText(line);
                cs.endText();
            }
            pdf.save(out);
            return out.toByteArray();
        }
    }
}
