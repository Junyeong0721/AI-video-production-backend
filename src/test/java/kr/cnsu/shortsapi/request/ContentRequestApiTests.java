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
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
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
                                {"fileName":"campus.png","contentType":"image/png","sizeBytes":12,"portraitConsentConfirmed":true}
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

        // 서명 쿼리가 빠진 /api/v1/files/... 직접 접근은 403 차단 (v2.13 HMAC 서명 URL)
        String unsignedPublicUrl = publicUrl.substring(0, publicUrl.indexOf('?'));
        mockMvc.perform(get(unsignedPublicUrl))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MEDIA_URL_INVALID_OR_EXPIRED"));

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
        MvcResult updatedPhotoRes = mockMvc.perform(put("/api/v1/requests/" + reqId)
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateWithPhoto))
                .andExpect(status().isOk())
                .andReturn();
        String hydratedPhotoUrl = JsonPath.read(updatedPhotoRes.getResponse().getContentAsString(), "$.photos[0].imageUrl");
        assertThat(hydratedPhotoUrl).startsWith(unsignedPublicUrl + "?exp=").contains("&sig=");

        var assetMeta = jdbcTemplate.queryForMap(
                "SELECT storage_key, mime_type, size_bytes, image_url FROM request_assets WHERE request_id = ?", reqId);
        assertThat((String) assetMeta.get("storage_key")).startsWith("photos/");
        assertThat((String) assetMeta.get("image_url")).isEqualTo(unsignedPublicUrl);
        assertThat(assetMeta.get("mime_type")).isEqualTo("image/png");
        assertThat(((Number) assetMeta.get("size_bytes")).longValue()).isEqualTo(12L);

        // Verify storage_key-only row (image_url IS NULL) resolves to signed /api/v1/files/{storage_key}?exp=...&sig=...
        jdbcTemplate.update(
                "INSERT INTO request_assets (id, request_id, name, color, storage_key, image_url, mime_type, size_bytes, role, sort_order) "
                        + "VALUES ('ph-null-url', ?, 'manual.jpg', '#1B365D', 'photos/manual.jpg', NULL, 'image/jpeg', 2048, 'I2V_REF', 1)",
                reqId);
        MvcResult afterManual = mockMvc.perform(get("/api/v1/requests/" + reqId).header("Authorization", bearer(requester)))
                .andExpect(status().isOk())
                .andReturn();
        String manualUrl = JsonPath.read(afterManual.getResponse().getContentAsString(), "$.photos[1].imageUrl");
        assertThat(manualUrl).startsWith("/api/v1/files/photos/manual.jpg?exp=").contains("&sig=");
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
                        {"sceneNo": 1, "durationSec": 5, "timeRangeLabel": "00:00~00:05", "label": "오프닝", "bg": "#1B365D", "narrationKo": "초기 대본입니다.", "visualPromptEn": "campus"},
                        {"sceneNo": 2, "durationSec": 5, "timeRangeLabel": "00:05~00:10", "label": "전개", "bg": "#1E3A5F", "narrationKo": "실무 프로젝트를 함께 배웁니다.", "visualPromptEn": "lab"},
                        {"sceneNo": 3, "durationSec": 5, "timeRangeLabel": "00:10~00:15", "label": "마무리", "bg": "#0F3D75", "narrationKo": "충남도립대 컴퓨터공학과에서 시작하세요.", "visualPromptEn": "ending"}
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

        // GET download URL (v2.14: 기본값 ADMIN 전용 보안 통제 — 요청자/검수자 403, 관리자 200 HMAC 서명 URL 발급)
        mockMvc.perform(get("/api/v1/requests/" + reqId + "/versions/1/download")
                        .header("Authorization", bearer(requester)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MP4_DOWNLOAD_FORBIDDEN"));
        mockMvc.perform(get("/api/v1/requests/" + reqId + "/versions/1/download")
                        .header("Authorization", bearer(reviewer)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MP4_DOWNLOAD_FORBIDDEN"));

        MvcResult dlRes = mockMvc.perform(get("/api/v1/requests/" + reqId + "/versions/1/download")
                        .header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andReturn();
        String dlUrl = JsonPath.read(dlRes.getResponse().getContentAsString(), "$.downloadUrl");
        assertThat(dlUrl).startsWith("/api/v1/files/videos/demo.mp4?exp=").contains("&sig=");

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

    @Test
    void securityGuardsBlockPublicDocsSpoofedMagicIdorSubtitleOverlapsAndPersistCopiedDocs() throws Exception {
        User requesterA = createUser(UserRole.REQUESTER);
        User requesterB = createUser(UserRole.REQUESTER);
        User reviewer = createUser(UserRole.REVIEWER);

        // 1) 비인증 docs/ 및 .srt 파일 직접 접근 404 차단
        mockMvc.perform(get("/api/v1/files/docs/any.pdf"))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/files/videos/req-1-v1.srt"))
                .andExpect(status().isNotFound());

        // 2) 복제 문서 메타데이터(documents) 포함 생성 시 영속화 확인 (/requests/new?duplicate= 대응)
        MvcResult dupCreate = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(requesterA))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "복제 문서 보존 테스트",
                                  "dept": "입학홍보처",
                                  "purpose": "복제 문서 테스트",
                                  "durationSec": 15,
                                  "resolution": "720p",
                                  "aspectRatio": "16:9",
                                  "bgmPreset": "campus_bright",
                                  "scriptMode": "AI",
                                  "scriptText": "",
                                  "ttsVoice": "ko_female_bright",
                                  "subtitleStyle": "clean_white",
                                  "showAiWatermark": true,
                                  "desiredPublishDate": "2026-12-20",
                                  "documents": [
                                    {"id": "old-doc-1", "name": "2027_모집요강.pdf", "sizeLabel": "1.2 MB", "facts": ["전액장학금 지원"]}
                                  ],
                                  "proposals": [
                                    {
                                      "id": "prop-a",
                                      "code": "A",
                                      "name": "공식형",
                                      "tone": "차분함",
                                      "scenes": [
                                        {"sceneNo": 1, "durationSec": 5, "timeRangeLabel": "00:00~00:05", "label": "1컷", "bg": "#1B365D", "narrationKo": "비공개 시안", "visualPromptEn": "campus"}
                                      ]
                                    }
                                  ],
                                  "status": "PROPOSAL_READY"
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.documents.length()").value(1))
                .andExpect(jsonPath("$.documents[0].name").value("2027_모집요강.pdf"))
                .andReturn();
        Long reqAId = ((Number) JsonPath.read(dupCreate.getResponse().getContentAsString(), "$.id")).longValue();
        String propAId = JsonPath.read(dupCreate.getResponse().getContentAsString(), "$.proposals[0].id");

        // 3) 위조된 PDF 매직바이트 차단
        MockMultipartFile spoofedPdf = new MockMultipartFile(
                "file", "fake.pdf", "application/pdf",
                "NOT_A_REAL_PDF_HEADER".getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(multipart("/api/v1/requests/" + reqAId + "/documents")
                        .file(spoofedPdf)
                        .header("Authorization", bearer(requesterA)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_DOCUMENT_CONTENT"));

        // 4) 타 요청의 selectedProposalId 주입 IDOR 차단
        Long reqBId = createDraft(requesterB, "타인 시안 탈취 시도");
        String idorPayload = """
                {
                  "title": "타인 시안 탈취 시도",
                  "dept": "입학홍보처",
                  "purpose": "IDOR 검증",
                  "durationSec": 15,
                  "resolution": "720p",
                  "aspectRatio": "16:9",
                  "bgmPreset": "campus_bright",
                  "scriptMode": "AI",
                  "scriptText": "",
                  "ttsVoice": "ko_female_bright",
                  "subtitleStyle": "clean_white",
                  "showAiWatermark": true,
                  "desiredPublishDate": "2026-12-20",
                  "selectedProposalId": "%s",
                  "status": "DRAFT"
                }
                """.formatted(propAId);
        mockMvc.perform(put("/api/v1/requests/" + reqBId)
                        .header("Authorization", bearer(requesterB))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(idorPayload))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PROPOSAL_NOT_FOUND"));

        // 5) REVIEW_PENDING 요청에 대한 REQUESTER 삭제 차단 + 겹치는/길이 초과 자막 타임코드 차단
        jdbcTemplate.update("UPDATE content_requests SET status = 'REVIEW_PENDING', current_version = 1 WHERE id = ?", reqAId);
        jdbcTemplate.update(
                "INSERT INTO video_versions (request_id, version, resolution, video_url, cues_json) "
                        + "VALUES (?, 1, '720p', '/api/v1/files/videos/demo.mp4', '[]'::jsonb)",
                reqAId);

        mockMvc.perform(delete("/api/v1/requests/bulk")
                        .header("Authorization", bearer(requesterA))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ids\":[" + reqAId + "]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REQUEST_NOT_DELETABLE"));

        mockMvc.perform(patch("/api/v1/requests/" + reqAId + "/versions/1/subtitles")
                        .header("Authorization", bearer(reviewer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "cues": [
                                    {"index":1,"startSec":0,"endSec":6,"sceneLabel":"1컷","text":"첫 컷"},
                                    {"index":2,"startSec":5,"endSec":10,"sceneLabel":"2컷","text":"겹치는 컷"}
                                  ]
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_SUBTITLE_TIMECODE"));

        mockMvc.perform(patch("/api/v1/requests/" + reqAId + "/versions/1/subtitles")
                        .header("Authorization", bearer(reviewer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "cues": [
                                    {"index":1,"startSec":0,"endSec":20,"sceneLabel":"1컷","text":"15초 영상 길이 초과"}
                                  ]
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_SUBTITLE_TIMECODE"));
    }

    @Test
    void validationGuardsNullElementsUnsupportedMediaTypesAndPrunesExcessScenesOnDurationShorten() throws Exception {
        User requester = createUser(UserRole.REQUESTER);

        // 1) DTO List 내 null 원소는 500이 아닌 400 VALIDATION_FAILED
        mockMvc.perform(delete("/api/v1/requests/bulk")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ids\":[null]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        // 2) 미지원 Content-Type은 500이 아닌 415 UNSUPPORTED_MEDIA_TYPE
        mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("plain text"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value("UNSUPPORTED_MEDIA_TYPE"));

        // 3) 30초(6컷) 시안 저장 후 proposals=null로 15초(3컷) 단축 시 초과 scene_no > 3 자동 정리
        MvcResult created = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "30초에서 15초 단축 테스트",
                                  "dept": "입학홍보처",
                                  "purpose": "컷 정리 검증",
                                  "durationSec": 30,
                                  "resolution": "720p",
                                  "aspectRatio": "16:9",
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
                                      "tone": "차분함",
                                      "scenes": [
                                        {"sceneNo": 1, "durationSec": 5, "timeRangeLabel": "00:00~00:05", "label": "1컷", "bg": "#1B365D", "narrationKo": "1컷 대본", "visualPromptEn": "c1"},
                                        {"sceneNo": 2, "durationSec": 5, "timeRangeLabel": "00:05~00:10", "label": "2컷", "bg": "#1B365D", "narrationKo": "2컷 대본", "visualPromptEn": "c2"},
                                        {"sceneNo": 3, "durationSec": 5, "timeRangeLabel": "00:10~00:15", "label": "3컷", "bg": "#1B365D", "narrationKo": "3컷 대본", "visualPromptEn": "c3"},
                                        {"sceneNo": 4, "durationSec": 5, "timeRangeLabel": "00:15~00:20", "label": "4컷", "bg": "#1B365D", "narrationKo": "4컷 대본", "visualPromptEn": "c4"},
                                        {"sceneNo": 5, "durationSec": 5, "timeRangeLabel": "00:20~00:25", "label": "5컷", "bg": "#1B365D", "narrationKo": "5컷 대본", "visualPromptEn": "c5"},
                                        {"sceneNo": 6, "durationSec": 5, "timeRangeLabel": "00:25~00:30", "label": "6컷", "bg": "#1B365D", "narrationKo": "6컷 대본", "visualPromptEn": "c6"}
                                      ]
                                    }
                                  ],
                                  "status": "PROPOSAL_READY"
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.proposals[0].scenes.length()").value(6))
                .andReturn();
        Long reqId = ((Number) JsonPath.read(created.getResponse().getContentAsString(), "$.id")).longValue();

        // 파일 파트 누락 멀티파트 요청도 500이 아닌 400 BAD_REQUEST
        mockMvc.perform(multipart("/api/v1/requests/" + reqId + "/documents")
                        .header("Authorization", bearer(requester)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));

        mockMvc.perform(put("/api/v1/requests/" + reqId)
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "30초에서 15초 단축 테스트",
                                  "dept": "입학홍보처",
                                  "purpose": "컷 정리 검증",
                                  "durationSec": 15,
                                  "resolution": "720p",
                                  "aspectRatio": "16:9",
                                  "bgmPreset": "campus_bright",
                                  "scriptMode": "AI",
                                  "scriptText": "",
                                  "ttsVoice": "ko_female_bright",
                                  "subtitleStyle": "clean_white",
                                  "showAiWatermark": true,
                                  "desiredPublishDate": "2026-12-20",
                                  "status": "DRAFT"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.durationSec").value(15))
                .andExpect(jsonPath("$.proposals[0].scenes.length()").value(3));
    }

    @Test
    void fileRangeStreamingHwpxExtractionAndNulByteGuards() throws Exception {
        User requester = createUser(UserRole.REQUESTER);
        Long reqId = createDraft(requester, "Range·HWPX·NUL 검증");

        // 1) Presign PNG 업로드 → HTTP Range 206 Partial Content 및 416 검증
        MvcResult presignRes = mockMvc.perform(post("/api/v1/uploads/presign")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fileName":"range-test.png","contentType":"image/png","sizeBytes":12,"portraitConsentConfirmed":true}
                                """))
                .andExpect(status().isOk())
                .andReturn();
        String uploadUrl = JsonPath.read(presignRes.getResponse().getContentAsString(), "$.uploadUrl");
        String publicUrl = JsonPath.read(presignRes.getResponse().getContentAsString(), "$.publicUrl");
        String directPath = uploadUrl.substring(uploadUrl.indexOf("/api/v1/uploads/direct/"));

        mockMvc.perform(put(directPath)
                        .contentType(MediaType.IMAGE_PNG)
                        .content(MINIMAL_PNG))
                .andExpect(status().isOk());

        MvcResult rangeRes = mockMvc.perform(get(publicUrl)
                        .header("Range", "bytes=0-7"))
                .andExpect(status().isPartialContent())
                .andExpect(header().string("Accept-Ranges", "bytes"))
                .andExpect(header().string("Content-Range", "bytes 0-7/12"))
                .andExpect(header().string("Content-Length", "8"))
                .andReturn();
        assertThat(rangeRes.getResponse().getContentAsByteArray()).hasSize(8);

        mockMvc.perform(get(publicUrl)
                        .header("Range", "bytes=999-1000"))
                .andExpect(status().isRequestedRangeNotSatisfiable())
                .andExpect(header().string("Content-Range", "bytes */12"));

        // 2) HWPX(ZIP XML) 본문 텍스트·팩트 추출 검증
        byte[] hwpxBytes = buildSampleHwpx(
                "2027 충남도립대 수시 1차 전액장학금",
                "9월 8일부터 원서접수 시작 및 신축 기숙사 지원");
        MockMultipartFile hwpxFile = new MockMultipartFile(
                "file", "모집요강.hwpx", "application/hwp+zip", hwpxBytes);
        mockMvc.perform(multipart("/api/v1/requests/" + reqId + "/documents")
                        .file(hwpxFile)
                        .header("Authorization", bearer(requester)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.facts[0]").value("2027 충남도립대 수시 1차 전액장학금"));

        // 3) 4KB 이후(offset 5000)에 NUL 바이트가 숨겨진 위장 TXT는 400 INVALID_DOCUMENT_CONTENT 차단
        byte[] poisonedTxt = new byte[5200];
        java.util.Arrays.fill(poisonedTxt, (byte) 'A');
        poisonedTxt[5000] = 0x00;
        MockMultipartFile badTxt = new MockMultipartFile("file", "poisoned.txt", "text/plain", poisonedTxt);
        mockMvc.perform(multipart("/api/v1/requests/" + reqId + "/documents")
                        .file(badTxt)
                        .header("Authorization", bearer(requester)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_DOCUMENT_CONTENT"));
    }

    @Test
    void v214RolePermissionToggleGuardrailsAndCutPromptRevisionWorkEndToEnd() throws Exception {
        User requester = createUser(UserRole.REQUESTER);
        User reviewer = createUser(UserRole.REVIEWER);
        User admin = createUser(UserRole.ADMIN);

        // 1) 요청 생성 + 3컷 시안 생성 + 선택 + REVIEW_PENDING 모의 상태
        String reqBody = """
                {
                  "title": "v2.14 권한 및 컷 수정 검증",
                  "dept": "컴퓨터공학과",
                  "purpose": "2027 수시 홍보",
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
                      "id": "prop-v214",
                      "code": "A",
                      "name": "표준형",
                      "tone": "밝은 안내",
                      "scenes": [
                        {"sceneNo": 1, "durationSec": 5, "timeRangeLabel": "00:00~00:05", "label": "오프닝", "bg": "#1B365D", "narrationKo": "충남도립대입니다.", "visualPromptEn": "Campus entrance vertical 9:16"},
                        {"sceneNo": 2, "durationSec": 5, "timeRangeLabel": "00:05~00:10", "label": "실습실", "bg": "#1B365D", "narrationKo": "실습 중심 교육입니다.", "visualPromptEn": "Computer lab students coding vertical 9:16"},
                        {"sceneNo": 3, "durationSec": 5, "timeRangeLabel": "00:10~00:15", "label": "마무리", "bg": "#1B365D", "narrationKo": "지금 지원하세요.", "visualPromptEn": "Campus lawn smile vertical 9:16"}
                      ]
                    }
                  ],
                  "status": "PROPOSAL_READY"
                }
                """;
        MvcResult created = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(reqBody))
                .andExpect(status().isCreated())
                .andReturn();
        Long reqId = ((Number) JsonPath.read(created.getResponse().getContentAsString(), "$.id")).longValue();
        String propId = JsonPath.read(created.getResponse().getContentAsString(), "$.proposals[0].id");

        mockMvc.perform(post("/api/v1/requests/" + reqId + "/proposals/" + propId + "/select")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"resolution\":\"720p\"}"))
                .andExpect(status().isOk());

        // 완료 상태로 전환
        jdbcTemplate.update("UPDATE pipeline_jobs SET status = 'DONE' WHERE request_id = ?", reqId);
        jdbcTemplate.update("UPDATE content_requests SET status = 'REVIEW_PENDING', current_version = 1 WHERE id = ?", reqId);
        jdbcTemplate.update(
                "INSERT INTO video_versions (request_id, version, resolution, video_url, cues_json) "
                        + "VALUES (?, 1, '720p', '/api/v1/files/videos/20261209180000_0123456789abcdef.mp4', '[]'::jsonb)",
                reqId);

        // 2) 기본 보안 정책: REVIEWER는 MP4 다운로드 403 차단
        mockMvc.perform(get("/api/v1/requests/" + reqId + "/versions/1/download")
                        .header("Authorization", bearer(reviewer)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MP4_DOWNLOAD_FORBIDDEN"));

        // 3) 관리자가 REVIEWER에게 MP4 다운로드 인가 + 비관리자 권한 상승 시도(manageSettings=true) 자동 차단 검증
        String grantPolicyBody = """
                {
                  "costLimitUsd": 10.0,
                  "monthlyBudgetUsd": 150.0,
                  "aiWatermarkEnabled": true,
                  "enforceAiWatermark": true,
                  "aiWatermarkText": "본 영상은 AI 기술을 활용하여 제작되었습니다",
                  "rolePermissions": {
                    "REQUESTER": {"createRequest": true, "downloadMp4": false, "manageTriggers": true, "retryFailed": false, "reviewVideo": false, "publishVideo": true, "manageSettings": true},
                    "REVIEWER": {"createRequest": false, "downloadMp4": true, "manageTriggers": false, "retryFailed": false, "reviewVideo": true, "publishVideo": false, "manageSettings": false},
                    "ADMIN": {"createRequest": false, "downloadMp4": false, "manageTriggers": false, "retryFailed": false, "reviewVideo": false, "publishVideo": false, "manageSettings": false}
                  }
                }
                """;
        mockMvc.perform(put("/api/v1/admin/policy")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(grantPolicyBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rolePermissions.REVIEWER.downloadMp4").value(true))
                .andExpect(jsonPath("$.rolePermissions.REQUESTER.manageSettings").value(false))
                .andExpect(jsonPath("$.rolePermissions.REQUESTER.publishVideo").value(false))
                .andExpect(jsonPath("$.rolePermissions.REQUESTER.manageTriggers").value(false))
                .andExpect(jsonPath("$.rolePermissions.ADMIN.downloadMp4").value(true))
                .andExpect(jsonPath("$.rolePermissions.ADMIN.manageSettings").value(true));

        // 인가된 REVIEWER는 다운로드 200 OK
        mockMvc.perform(get("/api/v1/requests/" + reqId + "/versions/1/download")
                        .header("Authorization", bearer(reviewer)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.filename").value("v2.14_권한_및_컷_수정_검증_v1.mp4"));

        // 4) S06 플레이어 연동 5초 컷별 수정 프롬프트(cutPrompts) 전달 시 선택 컷(2컷)만 안전 정규화 갱신
        String regenPayload = """
                {
                  "target": "CLIPS",
                  "sceneNos": [2],
                  "comment": "[00:05] 2컷 화면 밝기 개선 요청",
                  "cutPrompts": {
                    "2": "Bright sunlit campus computer lab widescreen 16:9 smiling college students"
                  }
                }
                """;
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/regenerate")
                        .header("Authorization", bearer(reviewer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(regenPayload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("QUEUED"))
                .andExpect(jsonPath("$.currentVersion").value(2));

        String updatedScene2 = jdbcTemplate.queryForObject(
                "SELECT visual_prompt_en FROM proposal_scenes WHERE proposal_id = ? AND scene_no = 2",
                String.class, propId);
        String untouchedScene1 = jdbcTemplate.queryForObject(
                "SELECT visual_prompt_en FROM proposal_scenes WHERE proposal_id = ? AND scene_no = 1",
                String.class, propId);
        assertThat(updatedScene2).contains("[Revision directive: Bright sunlit campus computer lab vertical 9:16");
        assertThat(updatedScene2).doesNotContain("16:9");
        assertThat(updatedScene2).contains("no high school uniforms");
        assertThat(updatedScene2).contains("no watermark");
        assertThat(untouchedScene1).doesNotContain("Revision directive");

        // 5) 같은 컷을 다시 고칠 때 지시에 대괄호가 있어도 지난 지시는 지워지고 꼬리표는 하나만 남음
        jdbcTemplate.update("UPDATE pipeline_jobs SET status = 'DONE' WHERE request_id = ?", reqId);
        jdbcTemplate.update("UPDATE content_requests SET status = 'REVIEW_PENDING', current_version = 2 WHERE id = ?", reqId);
        jdbcTemplate.update(
                "INSERT INTO video_versions (request_id, version, resolution, video_url, cues_json) "
                        + "VALUES (?, 2, '720p', '/api/v1/files/videos/20261209190000_0123456789abcdef.mp4', '[]'::jsonb)",
                reqId);
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/regenerate")
                        .header("Authorization", bearer(reviewer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "target": "CLIPS",
                                  "sceneNos": [2],
                                  "comment": "2컷 재수정",
                                  "cutPrompts": { "2": "Warm sunset light [keep] same students] calm mood" }
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentVersion").value(3));
        String revisedAgain = jdbcTemplate.queryForObject(
                "SELECT visual_prompt_en FROM proposal_scenes WHERE proposal_id = ? AND scene_no = 2",
                String.class, propId);
        assertThat(revisedAgain.split("\\[Revision directive:", -1)).hasSize(2);
        assertThat(revisedAgain).contains("Warm sunset light (keep) same students) calm mood");
        assertThat(revisedAgain).doesNotContain("Bright sunlit campus computer lab");
    }

    private static byte[] buildSampleHwpx(String... paragraphs) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(out)) {
            zos.putNextEntry(new ZipEntry("Contents/section0.xml"));
            StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><hs:sec>");
            for (String p : paragraphs) {
                xml.append("<hp:p><hp:t>").append(p).append("</hp:t></hp:p>");
            }
            xml.append("</hs:sec>");
            zos.write(xml.toString().getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return out.toByteArray();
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
