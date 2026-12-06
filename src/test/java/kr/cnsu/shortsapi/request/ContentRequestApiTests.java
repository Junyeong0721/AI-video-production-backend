package kr.cnsu.shortsapi.request;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.support.ApiTestSupport;
import kr.cnsu.shortsapi.user.entity.User;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MvcResult;

class ContentRequestApiTests extends ApiTestSupport {

    private static final byte[] MINIMAL_PNG = new byte[] {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D
    };

    @Test
    void createListGetUpdateDuplicateCancelAndBulkDeleteFlow() throws Exception {
        User requesterA = createUser(UserRole.REQUESTER);
        User requesterB = createUser(UserRole.REQUESTER);
        User reviewer = createUser(UserRole.REVIEWER);

        // 1) REVIEWER cannot create
        mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(reviewer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createRequestJson("검수자 불가", "DRAFT")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        // 2) REQUESTER A creates DRAFT with Idempotency-Key (enforceAiWatermark forces true)
        MvcResult createRes = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(requesterA))
                        .header("Idempotency-Key", "idem-key-001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createRequestJson("2027 수시 안내", "DRAFT")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.title").value("2027 수시 안내"))
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.showAiWatermark").value(true))
                .andExpect(jsonPath("$.steps.length()").value(5))
                .andReturn();
        Long reqId = ((Number) JsonPath.read(createRes.getResponse().getContentAsString(), "$.id")).longValue();

        // Duplicate Idempotency-Key returns same request ID without inserting duplicate
        mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(requesterA))
                        .header("Idempotency-Key", "idem-key-001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createRequestJson("2027 수시 안내", "DRAFT")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(reqId));

        // 3) REQUESTER B cannot view REQUESTER A's request, REVIEWER can
        mockMvc.perform(get("/api/v1/requests/" + reqId)
                        .header("Authorization", bearer(requesterB)))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/requests/" + reqId)
                        .header("Authorization", bearer(reviewer)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(reqId));

        // 4) Update DRAFT -> QUEUED, then cancel QUEUED -> CANCELED
        mockMvc.perform(put("/api/v1/requests/" + reqId)
                        .header("Authorization", bearer(requesterA))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createRequestJson("2027 수시 안내 수정본", "GENERATING")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("2027 수시 안내 수정본"))
                .andExpect(jsonPath("$.status").value("QUEUED"));

        mockMvc.perform(post("/api/v1/requests/" + reqId + "/cancel")
                        .header("Authorization", bearer(requesterA)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELED"));

        // 5) Duplicate and bulk delete
        MvcResult dupRes = mockMvc.perform(post("/api/v1/requests/" + reqId + "/duplicate")
                        .header("Authorization", bearer(requesterA)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andReturn();
        Long dupId = ((Number) JsonPath.read(dupRes.getResponse().getContentAsString(), "$.id")).longValue();

        mockMvc.perform(delete("/api/v1/requests/bulk")
                        .header("Authorization", bearer(requesterA))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ids\":[" + reqId + "," + dupId + "]}"))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/api/v1/requests/" + dupId)
                        .header("Authorization", bearer(requesterA)))
                .andExpect(status().isNotFound());
    }

    @Test
    void documentUploadDeleteAndPhotoPresignFlow() throws Exception {
        User requester = createUser(UserRole.REQUESTER);
        Long reqId = createDraft(requester, "문서·사진 테스트");

        // Upload TXT document -> facts extracted
        MockMultipartFile txtFile = new MockMultipartFile(
                "file",
                "입시요강.txt",
                "text/plain",
                "2027 수시 1차 전액장학금 지원\n9월 8일 원서접수 시작".getBytes(StandardCharsets.UTF_8)
        );
        MvcResult docRes = mockMvc.perform(multipart("/api/v1/requests/" + reqId + "/documents")
                        .file(txtFile)
                        .header("Authorization", bearer(requester)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("입시요강.txt"))
                .andExpect(jsonPath("$.facts[0]").value("2027 수시 1차 전액장학금 지원"))
                .andReturn();
        String docId = JsonPath.read(docRes.getResponse().getContentAsString(), "$.id");

        mockMvc.perform(delete("/api/v1/requests/" + reqId + "/documents/" + docId)
                        .header("Authorization", bearer(requester)))
                .andExpect(status().isNoContent());

        // Presign PNG upload -> PUT direct -> GET /api/v1/files/...
        MvcResult presignRes = mockMvc.perform(post("/api/v1/uploads/presign")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fileName":"campus.png","contentType":"image/png","sizeBytes":12}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.uploadUrl").isString())
                .andExpect(jsonPath("$.publicUrl").isString())
                .andReturn();
        String uploadUrl = JsonPath.read(presignRes.getResponse().getContentAsString(), "$.uploadUrl");
        String publicUrl = JsonPath.read(presignRes.getResponse().getContentAsString(), "$.publicUrl");
        String directPath = uploadUrl.substring(uploadUrl.indexOf("/api/v1/uploads/direct/"));

        mockMvc.perform(put(directPath)
                        .contentType(MediaType.IMAGE_PNG)
                        .content(MINIMAL_PNG))
                .andExpect(status().isOk());

        mockMvc.perform(get(publicUrl))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Content-Type-Options", "nosniff"));

        // Attach uploaded PNG to request -> verify storage_key / mime_type / size_bytes populated in request_assets
        String updateWithPhoto = """
                {
                  "title": "문서·사진 테스트",
                  "dept": "입학홍보처",
                  "purpose": "사진 메타데이터 정합화 확인",
                  "durationSec": 20,
                  "resolution": "720p",
                  "aspectRatio": "16:9",
                  "bgmPreset": "campus_bright",
                  "scriptMode": "AI",
                  "scriptText": "",
                  "ttsVoice": "ko_female_bright",
                  "subtitleStyle": "clean_white",
                  "showAiWatermark": true,
                  "desiredPublishDate": "2026-12-20",
                  "photos": [
                    {"id": "client-p1", "name": "campus.png", "color": "#1B365D", "imageUrl": "%s", "role": "I2V_REF"}
                  ],
                  "status": "DRAFT"
                }
                """.formatted(publicUrl);
        mockMvc.perform(put("/api/v1/requests/" + reqId)
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateWithPhoto))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.photos[0].imageUrl").value(publicUrl));

        var assetMeta = jdbcTemplate.queryForMap(
                "SELECT storage_key, mime_type, size_bytes FROM request_assets WHERE request_id = ?", reqId);
        assertThat((String) assetMeta.get("storage_key")).startsWith("photos/");
        assertThat(assetMeta.get("mime_type")).isEqualTo("image/png");
        assertThat(((Number) assetMeta.get("size_bytes")).longValue()).isEqualTo(12L);

        // Verify storage_key-only row (image_url IS NULL) resolves to /api/v1/files/{storage_key}
        jdbcTemplate.update(
                "INSERT INTO request_assets (id, request_id, name, color, storage_key, image_url, mime_type, size_bytes, role, sort_order) "
                        + "VALUES ('ph-null-url', ?, 'manual.jpg', '#1B365D', 'photos/manual.jpg', NULL, 'image/jpeg', 2048, 'I2V_REF', 1)",
                reqId);
        mockMvc.perform(get("/api/v1/requests/" + reqId).header("Authorization", bearer(requester)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.photos[1].imageUrl").value("/api/v1/files/photos/manual.jpg"));
    }

    @Test
    void proposalEditSelectProgressRetryReviewSubtitlesDownloadAndDashboard() throws Exception {
        User requester = createUser(UserRole.REQUESTER);
        User reviewer = createUser(UserRole.REVIEWER);
        User admin = createUser(UserRole.ADMIN);

        // Create request with embedded proposal A
        String body = """
                {
                  "title": "컴퓨터공학과 홍보영상",
                  "dept": "컴퓨터공학과",
                  "purpose": "실무 프로젝트 안내",
                  "durationSec": 15,
                  "resolution": "720p",
                  "aspectRatio": "9:16",
                  "bgmPreset": "campus_bright",
                  "scriptMode": "AI",
                  "scriptText": "",
                  "ttsVoice": "ko_female_bright",
                  "subtitleStyle": "clean_white",
                  "showAiWatermark": true,
                  "desiredPublishDate": "2026-12-20",
                  "proposals": [
                    {
                      "id": "prop-a",
                      "code": "A",
                      "name": "공식형",
                      "tone": "차분한 안내",
                      "scenes": [
                        {"sceneNo": 1, "durationSec": 5, "timeRangeLabel": "00:00~00:05", "label": "오프닝", "bg": "#1B365D", "narrationKo": "초기 대본입니다.", "visualPromptEn": "campus"}
                      ]
                    }
                  ],
                  "status": "PROPOSAL_READY"
                }
                """;
        MvcResult created = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn();
        Long reqId = ((Number) JsonPath.read(created.getResponse().getContentAsString(), "$.id")).longValue();
        String proposalId = JsonPath.read(created.getResponse().getContentAsString(), "$.proposals[0].id");

        // PATCH proposal scene
        mockMvc.perform(patch("/api/v1/requests/" + reqId + "/proposals/" + proposalId)
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"scenes":[{"sceneNo":1,"narrationKo":"수정된 컷 대본입니다.","visualPromptEn":"updated prompt","photoId":null}]}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scenes[0].narrationKo").value("수정된 컷 대본입니다."));

        // POST select proposal -> QUEUED + pipeline_jobs created
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/proposals/" + proposalId + "/select")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"resolution\":\"720p\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("QUEUED"))
                .andExpect(jsonPath("$.selectedProposalId").value(proposalId));

        // GET progress
        mockMvc.perform(get("/api/v1/requests/" + reqId + "/progress")
                        .header("Authorization", bearer(requester)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("QUEUED"))
                .andExpect(jsonPath("$.steps.length()").value(5));

        // Simulate FAILED -> ADMIN retry
        jdbcTemplate.update("UPDATE content_requests SET status = 'FAILED' WHERE id = ?", reqId);
        jdbcTemplate.update("UPDATE job_steps SET status = 'FAILED', error_message = '일시 지연' WHERE request_id = ? AND step = 'CLIPS'", reqId);
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/retry")
                        .header("Authorization", bearer(requester)))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/retry")
                        .header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("QUEUED"));

        // Simulate REVIEW_PENDING + video_version v1
        jdbcTemplate.update("UPDATE content_requests SET status = 'REVIEW_PENDING', current_version = 1 WHERE id = ?", reqId);
        jdbcTemplate.update(
                "INSERT INTO video_versions (request_id, version, resolution, video_url, cues_json) "
                        + "VALUES (?, 1, '720p', '/api/v1/files/videos/demo.mp4', '[{\"index\":1,\"startSec\":0,\"endSec\":5,\"sceneLabel\":\"1컷\",\"text\":\"원본 자막\"}]'::jsonb)",
                reqId);

        // PATCH subtitles ($0)
        mockMvc.perform(patch("/api/v1/requests/" + reqId + "/versions/1/subtitles")
                        .header("Authorization", bearer(reviewer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"cues":[{"index":1,"startSec":0,"endSec":5,"sceneLabel":"1컷","text":"교정된 자막입니다."}]}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.versions[0].cues[0].text").value("교정된 자막입니다."));

        // GET download URL
        mockMvc.perform(get("/api/v1/requests/" + reqId + "/versions/1/download")
                        .header("Authorization", bearer(requester)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.downloadUrl").value("/api/v1/files/videos/demo.mp4"));

        // POST review APPROVED -> PUBLISH_PENDING + notification sent
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/review")
                        .header("Authorization", bearer(reviewer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"APPROVED\",\"comment\":\"완성도 좋습니다.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PUBLISH_PENDING"))
                .andExpect(jsonPath("$.reviews[0].decision").value("APPROVED"));

        // GET dashboard summary reflects publishPending >= 1
        MvcResult dashRes = mockMvc.perform(get("/api/v1/dashboard/summary")
                        .header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.monthlyBudgetUsd").isNumber())
                .andReturn();
        Number publishPending = JsonPath.read(dashRes.getResponse().getContentAsString(), "$.publishPending");
        assertThat(publishPending.longValue()).isGreaterThanOrEqualTo(1L);
    }

    @Test
    void clarifyFactsPersistencePromptSafetyAndScriptLimitEnforcement() throws Exception {
        User requester = createUser(UserRole.REQUESTER);

        String payload = """
                {
                  "title": "세로형 프롬프트 안전 테스트",
                  "dept": "컴퓨터공학과",
                  "purpose": "실무 프로젝트 안내",
                  "durationSec": 15,
                  "resolution": "720p",
                  "aspectRatio": "9:16",
                  "bgmPreset": "trendy_beat",
                  "scriptMode": "AI",
                  "scriptText": "",
                  "ttsVoice": "ko_male_trust",
                  "subtitleStyle": "clean_white",
                  "showAiWatermark": true,
                  "desiredPublishDate": "2026-12-20",
                  "clarifyAnswers": {
                    "q1": ["등록금 0원 (전액장학금)", "최신 실습실·기숙사", "면접 중심 선발"],
                    "q4": ["예 · 주인공이 직접 말하는 영상"],
                    "q5": ["대학생(남)"]
                  },
                  "selectedFacts": ["2027 수시 1차 9월 8일 개시", "등록금 전액장학금"],
                  "proposals": [
                    {
                      "id": "prop-a",
                      "code": "A",
                      "name": "공식형",
                      "tone": "차분한 안내",
                      "scenes": [
                        {
                          "sceneNo": 1,
                          "durationSec": 5,
                          "timeRangeLabel": "00:00~00:05",
                          "label": "오프닝",
                          "bg": "#1B365D",
                          "narrationKo": "충남 공립대 컴퓨터공학과입니다.",
                          "visualPromptEn": "Aerial drone over campus, widescreen 16:9 cinematic shot"
                        }
                      ]
                    }
                  ],
                  "status": "PROPOSAL_READY"
                }
                """;

        MvcResult created = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.clarifyAnswers.q1.length()").value(3))
                .andExpect(jsonPath("$.clarifyAnswers.q5[0]").value("대학생(남)"))
                .andExpect(jsonPath("$.selectedFacts[0]").value("2027 수시 1차 9월 8일 개시"))
                .andReturn();

        String body = created.getResponse().getContentAsString();
        Long reqId = ((Number) JsonPath.read(body, "$.id")).longValue();
        String propId = JsonPath.read(body, "$.proposals[0].id");
        String normalizedPrompt = JsonPath.read(body, "$.proposals[0].scenes[0].visualPromptEn");
        assertThat(normalizedPrompt).contains("vertical 9:16");
        assertThat(normalizedPrompt).doesNotContain("16:9");
        assertThat(normalizedPrompt).contains("no high school uniforms");
        assertThat(normalizedPrompt).contains("no text on screen");
        assertThat(normalizedPrompt).contains("no watermark");

        // Duplicate preserves clarifyAnswers and selectedFacts
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/duplicate")
                        .header("Authorization", bearer(requester)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.clarifyAnswers.q5[0]").value("대학생(남)"))
                .andExpect(jsonPath("$.selectedFacts.length()").value(2));

        // PATCH proposal scene also normalizes conflicting 16:9 & missing guards
        MvcResult patched = mockMvc.perform(patch("/api/v1/requests/" + reqId + "/proposals/" + propId)
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"scenes":[{"sceneNo":1,"narrationKo":"수정된 컷 대본","visualPromptEn":"Campus lab 16:9 shot","photoId":null}]}
                                """))
                .andExpect(status().isOk())
                .andReturn();
        String patchedPrompt = JsonPath.read(patched.getResponse().getContentAsString(), "$.scenes[0].visualPromptEn");
        assertThat(patchedPrompt).contains("9:16");
        assertThat(patchedPrompt).doesNotContain("16:9");
        assertThat(patchedPrompt).contains("no high school uniforms");

        // MANUAL script exceeding 15s hard limit (72 non-whitespace chars) is rejected with SCRIPT_TOO_LONG
        String over72 = "가".repeat(73);
        String overLimitPayload = """
                {
                  "title": "글자수 초과 테스트",
                  "dept": "입학홍보처",
                  "purpose": "테스트",
                  "durationSec": 15,
                  "resolution": "720p",
                  "aspectRatio": "16:9",
                  "bgmPreset": "campus_bright",
                  "scriptMode": "MANUAL",
                  "scriptText": "%s",
                  "ttsVoice": "ko_female_bright",
                  "subtitleStyle": "clean_white",
                  "showAiWatermark": true,
                  "desiredPublishDate": "2026-12-20",
                  "status": "DRAFT"
                }
                """.formatted(over72);
        mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(overLimitPayload))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SCRIPT_TOO_LONG"));
    }

    private Long createDraft(User actor, String title) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(actor))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createRequestJson(title, "DRAFT")))
                .andExpect(status().isCreated())
                .andReturn();
        return ((Number) JsonPath.read(res.getResponse().getContentAsString(), "$.id")).longValue();
    }

    private static String createRequestJson(String title, String status) {
        return """
                {
                  "title": "%s",
                  "dept": "입학홍보처",
                  "purpose": "2027 수시 전액장학금 홍보",
                  "durationSec": 20,
                  "resolution": "720p",
                  "aspectRatio": "16:9",
                  "bgmPreset": "campus_bright",
                  "scriptMode": "AI",
                  "scriptText": "",
                  "ttsVoice": "ko_female_bright",
                  "subtitleStyle": "clean_white",
                  "showAiWatermark": false,
                  "desiredPublishDate": "2026-12-20",
                  "status": "%s"
                }
                """.formatted(title, status);
    }
}
