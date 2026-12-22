package kr.cnsu.shortsapi.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.ai.worker.PipelineJobWorker;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.support.ApiTestSupport;
import kr.cnsu.shortsapi.user.entity.User;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 시나리오 프리셋(V9/V10)·버전별 기획 스냅샷(V8)·확장 영상 길이(10초/25초) 완전 연동 통합 테스트.
 *
 * <p>대상 엔드포인트:
 * {@code /api/v1/admin/scenario-presets}, {@code /api/v1/requests},
 * {@code /api/v1/requests/{id}/proposals}, {@code /api/v1/requests/{id}/versions/{v}/subtitles}
 *
 * <p>검증 항목:
 * <ol>
 *   <li>V9/V10 {@code scenario_presets} 기본 7종 시드({@code autoOfficialPhotos=false}) + 관리자 CRUD + RBAC + 비활성 숨김 필터링 + 5초 단위 영상 길이 검증</li>
 *   <li>V8 {@code video_versions.plan_snapshot_json} 버전별 기획 스냅샷 노출 및 2인 대화 화자({@code speaker}) 자막 자동 부여·수정·정규화·제어문자 차단</li>
 *   <li>V10 확장 영상 길이 10초(2컷)·25초(5컷) 요청 생성 및 시안 생성 종단간 정합성</li>
 * </ol>
 */
class ScenarioV8V9IntegrationTests extends ApiTestSupport {

    @Autowired
    private PipelineJobWorker pipelineJobWorker;

    @Autowired
    private ObjectMapper objectMapper;

    // ==========================================================================
    // 1. 시나리오 프리셋(V9/V10) 시드 · 관리자 CRUD · RBAC · 비활성 필터링 검증
    // ==========================================================================

    /**
     * 기본 7종 시나리오 프리셋 시드 상태({@code autoOfficialPhotos=false}), 비관리자 생성 403 차단,
     * 관리자의 등록·수정·비활성화(일반 요청자 숨김 / 관리자 노출)·삭제 및 5초 단위 영상 길이 검증을 확인한다.
     */
    @Test
    void v9ScenarioPresetsSeedAndAdminCrudWithRbac() throws Exception {
        User admin = createUser(UserRole.ADMIN);
        User requester = createUser(UserRole.REQUESTER);
        String adminAuth = bearer(admin);
        String reqAuth = bearer(requester);

        // 1) 기본 7종 시드 확인 (V10 이후 모든 기본 프리셋 autoOfficialPhotos = false: 글·시나리오만 채움)
        MvcResult listRes = mockMvc.perform(get("/api/v1/admin/scenario-presets")
                        .header("Authorization", reqAuth))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode initialPresets = objectMapper.readTree(listRes.getResponse().getContentAsString());
        assertThat(initialPresets.isArray()).isTrue();
        assertThat(initialPresets.size()).isGreaterThanOrEqualTo(7);
        for (JsonNode p : initialPresets) {
            String code = p.path("code").asText();
            if (code.startsWith("admission-")
                    || code.startsWith("dept-")
                    || code.startsWith("story-")) {
                assertThat(p.path("autoOfficialPhotos").asBoolean()).isFalse();
            }
            // V11: 비컴퓨터학과 프리셋에는 컴공 실습실 사진이 절대 섞여 있지 않아야 함
            if ("admission-early-scholarship".equals(code) || "dept-public-police-admin".equals(code)) {
                assertThat(p.path("photos").size()).isEqualTo(2);
                assertThat(p.path("photos").toString()).doesNotContain("cnsu-game-lab").doesNotContain("cnsu-iot-lab");
            }
            if ("dept-computer-engineering".equals(code)) {
                assertThat(p.path("photos").size()).isEqualTo(3);
                assertThat(p.path("photos").toString()).contains("cnsu-iot-lab");
            }
        }

        // 2) 일반 요청자는 등록 불가 (403)
        Map<String, Object> createPayload = Map.ofEntries(
                Map.entry("label", "소방안전관리학과 체험형"),
                Map.entry("category", "DEPT"),
                Map.entry("dept", "소방안전관리학과"),
                Map.entry("title", "소방공무원 경채 합격 비결 — 30초 체험"),
                Map.entry("purpose", "화재진압 실습장과 전액장학금 혜택을 수험생에게 소개"),
                Map.entry("durationSec", 30),
                Map.entry("scriptText", "소방공무원의 꿈, 충남도립대학교 소방안전관리학과에서 시작하세요."),
                Map.entry("voicePreset", "2인 대화 · 수험생 질문 ↔ 선배 친근한 안내 톤"),
                Map.entry("charPreset", "수험생+선배 2인 대화 · 캐주얼 사복/과잠"),
                Map.entry("autoOfficialPhotos", true),
                Map.entry("sortOrder", 85),
                Map.entry("active", true)
        );
        mockMvc.perform(post("/api/v1/admin/scenario-presets")
                        .header("Authorization", reqAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createPayload)))
                .andExpect(status().isForbidden());

        // 3) 관리자 등록 -> 201 Created
        MvcResult createdRes = mockMvc.perform(post("/api/v1/admin/scenario-presets")
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createPayload)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.label").value("소방안전관리학과 체험형"))
                .andExpect(jsonPath("$.autoOfficialPhotos").value(true))
                .andExpect(jsonPath("$.active").value(true))
                .andReturn();
        long presetId = objectMapper.readTree(createdRes.getResponse().getContentAsString()).path("id").asLong();

        // 4) 관리자 수정 (비활성화) -> 관리자에게는 보이지만 일반 요청자 목록에서는 숨김
        Map<String, Object> updatePayload = new HashMap<>(createPayload);
        updatePayload.put("label", "소방안전관리학과 체험형 (수정)");
        updatePayload.put("active", false);
        mockMvc.perform(put("/api/v1/admin/scenario-presets/" + presetId)
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(updatePayload)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.label").value("소방안전관리학과 체험형 (수정)"))
                .andExpect(jsonPath("$.active").value(false));

        JsonNode reqAfterHide = objectMapper.readTree(mockMvc.perform(get("/api/v1/admin/scenario-presets")
                        .header("Authorization", reqAuth))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        List<Long> reqIds = new ArrayList<>();
        reqAfterHide.forEach(n -> reqIds.add(n.path("id").asLong()));
        assertThat(reqIds).doesNotContain(presetId);

        JsonNode adminAfterHide = objectMapper.readTree(mockMvc.perform(get("/api/v1/admin/scenario-presets")
                        .header("Authorization", adminAuth))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        List<Long> adminIds = new ArrayList<>();
        adminAfterHide.forEach(n -> adminIds.add(n.path("id").asLong()));
        assertThat(adminIds).contains(presetId);

        // 5) V10: 10초·25초 허용, 5초 단위가 아닌 잘못된 영상 길이(22초) -> 400
        Map<String, Object> badDur = new HashMap<>(createPayload);
        badDur.put("durationSec", 22);
        mockMvc.perform(post("/api/v1/admin/scenario-presets")
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(badDur)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_DURATION"));

        Map<String, Object> valid25 = new HashMap<>(createPayload);
        valid25.put("label", "25초 5컷 테스트 프리셋");
        valid25.put("durationSec", 25);
        valid25.put("autoOfficialPhotos", false);
        valid25.put("photos", List.of(Map.of(
                "name", "충남도립대 본관 (여름 항공).jpg",
                "imageUrl", "/samples/campus/cnsu-campus-summer.jpg",
                "sceneTag", "CAMPUS_AERIAL",
                "description", "여름 본관 항공 전경",
                "color", "#1B365D"
        )));
        MvcResult created25 = mockMvc.perform(post("/api/v1/admin/scenario-presets")
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(valid25)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.durationSec").value(25))
                .andExpect(jsonPath("$.autoOfficialPhotos").value(false))
                .andExpect(jsonPath("$.photos.length()").value(1))
                .andExpect(jsonPath("$.photos[0].imageUrl").value("/samples/campus/cnsu-campus-summer.jpg"))
                .andReturn();
        long preset25Id = objectMapper.readTree(created25.getResponse().getContentAsString()).path("id").asLong();

        // V11 보안 검증: 외부 URL·경로 순회는 프리셋 사진으로 등록 차단 (400 INVALID_PRESET_PHOTO_URL)
        Map<String, Object> badPhotoPreset = new HashMap<>(createPayload);
        badPhotoPreset.put("photos", List.of(Map.of(
                "name", "evil.jpg",
                "imageUrl", "https://evil.example.com/p.jpg",
                "sceneTag", "CAMPUS_AERIAL"
        )));
        mockMvc.perform(post("/api/v1/admin/scenario-presets")
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(badPhotoPreset)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PRESET_PHOTO_URL"));

        mockMvc.perform(delete("/api/v1/admin/scenario-presets/" + preset25Id)
                        .header("Authorization", adminAuth))
                .andExpect(status().isNoContent());

        // 6) 관리자 삭제 -> 204
        mockMvc.perform(delete("/api/v1/admin/scenario-presets/" + presetId)
                        .header("Authorization", adminAuth))
                .andExpect(status().isNoContent());
    }

    // ==========================================================================
    // 2. 버전별 기획 스냅샷(V8) 및 2인 대화 화자(speaker) 자막 편집·정규화 검증
    // ==========================================================================

    /**
     * 2인 대화형 30초 요청을 생성하고 워커로 v1 영상을 완성한 뒤,
     * 상세 응답에 {@code planSnapshot}(6컷)과 화자({@code 수험생/선배}) 자막이 자동 포함되는지 확인한다.
     * 이어서 자막 수정 시 공백 화자 {@code null} 정규화 및 제어문자({@code BEL, 0x07}) 포함 화자 400 차단을 검증한다.
     */
    @Test
    void v8PlanSnapshotAndDialogueSpeakerCuesWorkEndToEnd() throws Exception {
        User admin = createUser(UserRole.ADMIN);
        String adminAuth = bearer(admin);

        // 1) 2인 대화형 30초 시나리오 요청 생성
        MvcResult createRes = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.ofEntries(
                                Map.entry("title", "선배, 여기 진짜 전액장학금이에요? — 30초 캠퍼스 체험 (2인 대화)"),
                                Map.entry("dept", "컴퓨터공학과"),
                                Map.entry("purpose", "수험생과 선배의 2인 대화형 30초 캠퍼스 투어 시나리오"),
                                Map.entry("durationSec", 30),
                                Map.entry("resolution", "720p"),
                                Map.entry("aspectRatio", "16:9"),
                                Map.entry("bgmPreset", "campus_bright"),
                                Map.entry("scriptMode", "AI"),
                                Map.entry("scriptText", ""),
                                Map.entry("ttsVoice", "ko_female_bright"),
                                Map.entry("subtitleStyle", "clean_white"),
                                Map.entry("showAiWatermark", true),
                                Map.entry("desiredPublishDate", "2027-02-15"),
                                Map.entry("clarifyAnswers", Map.of(
                                        "voiceAndDialogueStyle", List.of("2인 대화 · 수험생 질문 ↔ 선배 친근한 안내 톤"),
                                        "charactersAndOutfit", List.of("수험생+선배 2인 대화 · 캐주얼 사복/과잠")
                                )),
                                Map.entry("status", "DRAFT")
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        long reqId = objectMapper.readTree(createRes.getResponse().getContentAsString()).path("id").asLong();

        // 2) 시안 생성 -> A안 선택 제출 -> 워커 완료
        MvcResult propRes = mockMvc.perform(post("/api/v1/requests/" + reqId + "/proposals")
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", "선배, 여기 진짜 전액장학금이에요? — 30초 캠퍼스 체험 (2인 대화)",
                                "dept", "컴퓨터공학과",
                                "purpose", "수험생과 선배의 2인 대화형 30초 캠퍼스 투어 시나리오",
                                "durationSec", 30,
                                "scriptMode", "AI",
                                "scriptText", "",
                                "selectedFacts", List.of("등록금 0원 (전액장학금)"),
                                "clarifyAnswers", Map.of(
                                        "voiceAndDialogueStyle", List.of("2인 대화 · 수험생 질문 ↔ 선배 친근한 안내 톤"),
                                        "charactersAndOutfit", List.of("수험생+선배 2인 대화 · 캐주얼 사복/과잠")
                                )
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        String proposalId = objectMapper.readTree(propRes.getResponse().getContentAsString())
                .path("proposals").get(0).path("id").asText();

        mockMvc.perform(post("/api/v1/requests/" + reqId + "/proposals/" + proposalId + "/select")
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk());

        assertThat(pipelineJobWorker.processNextQueuedJob()).isTrue();

        // 3) GET 상세 응답에 V8 planSnapshot 및 2인 대화 화자(speaker) 포함 확인
        MvcResult detailRes = mockMvc.perform(get("/api/v1/requests/" + reqId)
                        .header("Authorization", adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.versions[0].version").value(1))
                .andExpect(jsonPath("$.versions[0].planSnapshot.title").value("선배, 여기 진짜 전액장학금이에요? — 30초 캠퍼스 체험 (2인 대화)"))
                .andExpect(jsonPath("$.versions[0].planSnapshot.proposalCode").value("A"))
                .andExpect(jsonPath("$.versions[0].planSnapshot.scenes.length()").value(6))
                .andReturn();
        JsonNode v1 = objectMapper.readTree(detailRes.getResponse().getContentAsString()).path("versions").get(0);
        JsonNode cues = v1.path("cues");
        assertThat(cues.size()).isEqualTo(6);
        // 2컷 이후 2인 대화 화자(수험생/선배) 자동 부여 확인
        boolean hasSpeaker = false;
        for (JsonNode c : cues) {
            String sp = c.path("speaker").asText("");
            if ("수험생".equals(sp) || "선배".equals(sp)) {
                hasSpeaker = true;
            }
        }
        assertThat(hasSpeaker).isTrue();

        // 4) 자막 수정 시 화자 편집 + 공백 화자("   ")의 null 정규화가 V8 ck_video_versions_cues 제약을 통과하고 저장됨
        List<Map<String, Object>> editedCues = new ArrayList<>();
        for (int i = 0; i < cues.size(); i++) {
            JsonNode c = cues.get(i);
            Map<String, Object> item = new HashMap<>();
            item.put("index", i + 1);
            item.put("startSec", c.path("startSec").asDouble());
            item.put("endSec", c.path("endSec").asDouble());
            item.put("sceneLabel", c.path("sceneLabel").asText());
            item.put("text", c.path("text").asText());
            if (i == 0) {
                item.put("speaker", "   "); // 공백 -> null 정규화 검증
            } else if (i == 1) {
                item.put("speaker", "신입생");
            } else {
                item.put("speaker", "재학생 선배");
            }
            editedCues.add(item);
        }

        mockMvc.perform(patch("/api/v1/requests/" + reqId + "/versions/1/subtitles")
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("cues", editedCues))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.versions[0].cues[0].speaker").doesNotExist())
                .andExpect(jsonPath("$.versions[0].cues[1].speaker").value("신입생"))
                .andExpect(jsonPath("$.versions[0].cues[2].speaker").value("재학생 선배"))
                .andExpect(jsonPath("$.versions[0].planSnapshot.scenes.length()").value(6));

        // 5) 제어문자가 섞인 speaker -> 400 INVALID_SUBTITLE_TEXT
        editedCues.get(1).put("speaker", "선배\u0007");
        mockMvc.perform(patch("/api/v1/requests/" + reqId + "/versions/1/subtitles")
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("cues", editedCues))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_SUBTITLE_TEXT"));
    }

    // ==========================================================================
    // 3. 확장 영상 길이(10초·25초, V10) 요청 및 시안 생성 종단간 검증
    // ==========================================================================

    /**
     * V10에서 확장된 영상 길이 10초(5초×2컷) 및 25초(5초×5컷)가
     * 요청 생성({@code POST /api/v1/requests})과 3안 시안 생성({@code POST /proposals})에서
     * 정확한 컷 수로 처리되는지 종단간 검증한다.
     */
    @Test
    void v10Duration10And25SecWorkEndToEnd() throws Exception {
        User admin = createUser(UserRole.ADMIN);
        String adminAuth = bearer(admin);

        // 1) 10초 (2컷) 요청 생성 + 3안 시안 생성 검증
        MvcResult create10 = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.ofEntries(
                                Map.entry("title", "10초 티저 안내"),
                                Map.entry("dept", "입학홍보처"),
                                Map.entry("purpose", "수시 1차 마감 임박 10초 티저"),
                                Map.entry("durationSec", 10),
                                Map.entry("resolution", "720p"),
                                Map.entry("aspectRatio", "9:16"),
                                Map.entry("bgmPreset", "trendy_beat"),
                                Map.entry("scriptMode", "AI"),
                                Map.entry("ttsVoice", "ko_female_bright"),
                                Map.entry("subtitleStyle", "clean_white"),
                                Map.entry("showAiWatermark", true),
                                Map.entry("desiredPublishDate", "2027-09-01"),
                                Map.entry("status", "DRAFT")
                        ))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.durationSec").value(10))
                .andReturn();
        long req10Id = objectMapper.readTree(create10.getResponse().getContentAsString()).path("id").asLong();

        mockMvc.perform(post("/api/v1/requests/" + req10Id + "/proposals")
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", "10초 티저 안내",
                                "dept", "입학홍보처",
                                "purpose", "수시 1차 마감 임박 10초 티저",
                                "durationSec", 10,
                                "scriptMode", "AI"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.proposals[0].scenes.length()").value(2));

        // 2) 25초 (5컷) 요청 생성 + 3안 시안 생성 검증
        MvcResult create25 = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.ofEntries(
                                Map.entry("title", "25초 학과 소개"),
                                Map.entry("dept", "자치행정학과"),
                                Map.entry("purpose", "공직 진출과 전액장학금 25초 소개"),
                                Map.entry("durationSec", 25),
                                Map.entry("resolution", "1080p"),
                                Map.entry("aspectRatio", "16:9"),
                                Map.entry("bgmPreset", "campus_bright"),
                                Map.entry("scriptMode", "AI"),
                                Map.entry("ttsVoice", "ko_male_trust"),
                                Map.entry("subtitleStyle", "navy_bar"),
                                Map.entry("showAiWatermark", true),
                                Map.entry("desiredPublishDate", "2027-09-01"),
                                Map.entry("status", "DRAFT")
                        ))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.durationSec").value(25))
                .andReturn();
        long req25Id = objectMapper.readTree(create25.getResponse().getContentAsString()).path("id").asLong();

        mockMvc.perform(post("/api/v1/requests/" + req25Id + "/proposals")
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", "25초 학과 소개",
                                "dept", "자치행정학과",
                                "purpose", "공직 진출과 전액장학금 25초 소개",
                                "durationSec", 25,
                                "scriptMode", "AI"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.proposals[0].scenes.length()").value(5));
    }
}
