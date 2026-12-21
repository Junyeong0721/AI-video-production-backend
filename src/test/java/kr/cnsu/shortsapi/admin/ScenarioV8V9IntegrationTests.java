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
 * v2.31 시나리오 완전 연동 통합 테스트:
 * 1) V9 scenario_presets 기본 7종 시드(전체 공식 사진 자동 첨부) + 관리자 CRUD + RBAC + 비활성 필터링
 * 2) V8 video_versions.plan_snapshot_json 버전별 스냅샷 노출 및 2인 대화 화자(speaker) 자막 자동 부여·수정·정규화
 */
class ScenarioV8V9IntegrationTests extends ApiTestSupport {

    @Autowired
    private PipelineJobWorker pipelineJobWorker;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void v9ScenarioPresetsSeedAndAdminCrudWithRbac() throws Exception {
        User admin = createUser(UserRole.ADMIN);
        User requester = createUser(UserRole.REQUESTER);
        String adminAuth = bearer(admin);
        String reqAuth = bearer(requester);

        // 1) 기본 7종 시드 확인 (모든 기본 프리셋 autoOfficialPhotos = true)
        MvcResult listRes = mockMvc.perform(get("/api/v1/admin/scenario-presets")
                        .header("Authorization", reqAuth))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode initialPresets = objectMapper.readTree(listRes.getResponse().getContentAsString());
        assertThat(initialPresets.isArray()).isTrue();
        assertThat(initialPresets.size()).isGreaterThanOrEqualTo(7);
        for (JsonNode p : initialPresets) {
            if (p.path("code").asText().startsWith("admission-")
                    || p.path("code").asText().startsWith("dept-")
                    || p.path("code").asText().startsWith("story-")) {
                assertThat(p.path("autoOfficialPhotos").asBoolean()).isTrue();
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

        // 5) 잘못된 영상 길이(25초) -> 400
        Map<String, Object> badDur = new HashMap<>(createPayload);
        badDur.put("durationSec", 25);
        mockMvc.perform(post("/api/v1/admin/scenario-presets")
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(badDur)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_DURATION"));

        // 6) 관리자 삭제 -> 204
        mockMvc.perform(delete("/api/v1/admin/scenario-presets/" + presetId)
                        .header("Authorization", adminAuth))
                .andExpect(status().isNoContent());
    }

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
}
