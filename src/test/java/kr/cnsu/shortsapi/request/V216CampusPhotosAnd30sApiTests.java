package kr.cnsu.shortsapi.request;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.support.ApiTestSupport;
import kr.cnsu.shortsapi.user.entity.User;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * v2.16 통합 회귀 테스트:
 * - Flyway V5 request_assets(scene_tag, description) 저장·조회·복제 영속화
 * - Step 2 AI 프롬프트 코치에 사진 역할·설명 실시간 동기화 및 refinedPromptPreview 반영
 * - 30초(6컷) 3안 시안 생성 시 첨부된 충남도립대 공식 실사 4장 자동 photoId 매핑 검증
 */
class V216CampusPhotosAnd30sApiTests extends ApiTestSupport {

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void persistsPhotoSceneMetaSyncsInCoachAndAutoMapsAllSixCutsFor30sVideo() throws Exception {
        User requester = createUser(UserRole.REQUESTER);
        String auth = bearer(requester);

        List<Map<String, Object>> officialPhotos = List.of(
                Map.of(
                        "id", "ph-tmp-1",
                        "name", "충남도립대 본관·학생회관 (여름 항공).jpg",
                        "color", "#1B365D",
                        "imageUrl", "/samples/campus/cnsu-campus-summer.jpg",
                        "role", "I2V_REF",
                        "sceneTag", "CAMPUS_AERIAL",
                        "description", "담쟁이 덩굴 본관과 학생회관이 보이는 여름 캠퍼스 항공 전경"
                ),
                Map.of(
                        "id", "ph-tmp-2",
                        "name", "충남도립대 전체 캠퍼스 (봄 항공).jpg",
                        "color", "#224468",
                        "imageUrl", "/samples/campus/cnsu-campus-spring.jpg",
                        "role", "I2V_REF",
                        "sceneTag", "CAMPUS_AERIAL",
                        "description", "벚꽃 핀 교정과 운동장, 기숙사가 보이는 봄 전체 캠퍼스 항공 전경"
                ),
                Map.of(
                        "id", "ph-tmp-3",
                        "name", "컴퓨터·게임 3D 실습실.jpg",
                        "color", "#1E4337",
                        "imageUrl", "/samples/campus/cnsu-game-lab.jpg",
                        "role", "I2V_REF",
                        "sceneTag", "CLASSROOM_LAB",
                        "description", "대형 모니터로 게임 디자인·3D 모델링을 실습하는 컴퓨터 실습실"
                ),
                Map.of(
                        "id", "ph-tmp-4",
                        "name", "예지관 2211호 IoT·아두이노 실습실.jpg",
                        "color", "#1F3B4D",
                        "imageUrl", "/samples/campus/cnsu-iot-lab.jpg",
                        "role", "I2V_REF",
                        "sceneTag", "CLASSROOM_LAB",
                        "description", "예지관 2211호 IoT·아두이노 기초 실습 특강 현장"
                )
        );

        // 1) 30초 요청 생성 + V3 sceneTag/description 영속화 확인
        MvcResult createRes = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.ofEntries(
                                Map.entry("title", "2027 컴퓨터공학과 30초 실사 홍보영상"),
                                Map.entry("dept", "컴퓨터공학과"),
                                Map.entry("purpose", "실제 캠퍼스 항공샷과 게임·IoT 실습실을 담아 30초로 홍보"),
                                Map.entry("durationSec", 30),
                                Map.entry("resolution", "720p"),
                                Map.entry("aspectRatio", "16:9"),
                                Map.entry("bgmPreset", "campus_bright"),
                                Map.entry("scriptMode", "AI"),
                                Map.entry("scriptText", ""),
                                Map.entry("ttsVoice", "ko_female_bright"),
                                Map.entry("subtitleStyle", "clean_white"),
                                Map.entry("showAiWatermark", true),
                                Map.entry("desiredPublishDate", "2027-01-20"),
                                Map.entry("photos", officialPhotos),
                                Map.entry("status", "DRAFT")
                        ))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.durationSec").value(30))
                .andExpect(jsonPath("$.photos.length()").value(4))
                .andExpect(jsonPath("$.photos[0].sceneTag").value("CAMPUS_AERIAL"))
                .andExpect(jsonPath("$.photos[0].description").value("담쟁이 덩굴 본관과 학생회관이 보이는 여름 캠퍼스 항공 전경"))
                .andExpect(jsonPath("$.photos[2].sceneTag").value("CLASSROOM_LAB"))
                .andReturn();

        JsonNode created = objectMapper.readTree(createRes.getResponse().getContentAsString());
        long reqId = created.get("id").asLong();

        // 2) 복제(duplicate) 시에도 sceneTag와 description이 그대로 복사되는지 확인
        MvcResult dupRes = mockMvc.perform(post("/api/v1/requests/" + reqId + "/duplicate")
                        .header("Authorization", auth))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.photos.length()").value(4))
                .andExpect(jsonPath("$.photos[3].sceneTag").value("CLASSROOM_LAB"))
                .andExpect(jsonPath("$.photos[3].description").value("예지관 2211호 IoT·아두이노 기초 실습 특강 현장"))
                .andReturn();
        assertThat(objectMapper.readTree(dupRes.getResponse().getContentAsString()).get("id").asLong())
                .isNotEqualTo(reqId);

        // 3) Step 2 AI 프롬프트 코치 호출 시 사진 목록·수정 설명이 동기화되어 refinedPromptPreview에 반영됨
        MvcResult clarifyRes = mockMvc.perform(post("/api/v1/requests/" + reqId + "/clarify")
                        .header("Authorization", auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.ofEntries(
                                Map.entry("title", "2027 컴퓨터공학과 30초 실사 홍보영상"),
                                Map.entry("dept", "컴퓨터공학과"),
                                Map.entry("purpose", "실제 캠퍼스 항공샷과 게임·IoT 실습실을 담아 30초로 홍보"),
                                Map.entry("durationSec", 30),
                                Map.entry("documentIds", List.of()),
                                Map.entry("autoFillRemaining", true),
                                Map.entry("photos", officialPhotos)
                        ))))
                .andExpect(status().isOk())
                .andReturn();

        String preview = objectMapper.readTree(clarifyRes.getResponse().getContentAsString())
                .path("refinedPromptPreview").asText();
        assertThat(preview)
                .contains("충남도립대 본관·학생회관")
                .contains("예지관 2211호 IoT·아두이노 실습실")
                .contains("30초(5초×6컷)");

        // 4) Step 3 30초(6컷) 3안 시안 생성 시 모든 6컷에 유효한 정규 DB photoId가 자동 매핑됨
        MvcResult propRes = mockMvc.perform(post("/api/v1/requests/" + reqId + "/proposals")
                        .header("Authorization", auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.ofEntries(
                                Map.entry("title", "2027 컴퓨터공학과 30초 실사 홍보영상"),
                                Map.entry("dept", "컴퓨터공학과"),
                                Map.entry("purpose", "실제 캠퍼스 항공샷과 게임·IoT 실습실을 담아 30초로 홍보"),
                                Map.entry("durationSec", 30),
                                Map.entry("resolution", "720p"),
                                Map.entry("aspectRatio", "16:9"),
                                Map.entry("bgmPreset", "campus_bright"),
                                Map.entry("scriptMode", "AI"),
                                Map.entry("scriptText", ""),
                                Map.entry("selectedFacts", List.of("등록금 0원")),
                                Map.entry("clarifyAnswers", Map.of("keyStrengths", List.of("등록금 0원 (전액장학금)"))),
                                Map.entry("photos", officialPhotos)
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.proposals.length()").value(3))
                .andExpect(jsonPath("$.proposals[0].scenes.length()").value(6))
                .andReturn();

        // 정규 DB 사진 ID 조회 후 6컷 자동 배치 정합성 검증
        JsonNode refreshed = objectMapper.readTree(mockMvc.perform(get("/api/v1/requests/" + reqId)
                        .header("Authorization", auth))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());

        List<String> dbPhotoIds = new java.util.ArrayList<>();
        for (JsonNode p : refreshed.path("photos")) {
            dbPhotoIds.add(p.path("id").asText());
        }
        assertThat(dbPhotoIds).hasSize(4);

        JsonNode scenes = objectMapper.readTree(propRes.getResponse().getContentAsString())
                .path("proposals").path(0).path("scenes");
        assertThat(scenes).hasSize(6);
        for (int i = 0; i < 6; i++) {
            String assignedPhotoId = scenes.get(i).path("photoId").asText();
            assertThat(dbPhotoIds).contains(assignedPhotoId);
        }
        // Cut 1은 첫 번째 항공샷, Cut 6은 두 번째 항공샷으로 자동 매핑
        assertThat(scenes.get(0).path("photoId").asText()).isEqualTo(dbPhotoIds.get(0));
        assertThat(scenes.get(5).path("photoId").asText()).isEqualTo(dbPhotoIds.get(1));
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void clarifySyncsUpdatedPhotosOutsideOuterTransactionWithoutReadOnlyError() throws Exception {
        User requester = createUser(UserRole.REQUESTER);
        String auth = bearer(requester);
        Long reqId = null;
        try {
            MvcResult createRes = mockMvc.perform(post("/api/v1/requests")
                            .header("Authorization", auth)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.ofEntries(
                                    Map.entry("title", "비-트랜잭션 코치 사진 동기화 회귀 검증"),
                                    Map.entry("dept", "컴퓨터공학과"),
                                    Map.entry("purpose", "코치 단계에서 사진 추가·설명 수정"),
                                    Map.entry("durationSec", 30),
                                    Map.entry("resolution", "720p"),
                                    Map.entry("aspectRatio", "16:9"),
                                    Map.entry("bgmPreset", "campus_bright"),
                                    Map.entry("scriptMode", "AI"),
                                    Map.entry("scriptText", ""),
                                    Map.entry("ttsVoice", "ko_female_bright"),
                                    Map.entry("subtitleStyle", "clean_white"),
                                    Map.entry("showAiWatermark", true),
                                    Map.entry("desiredPublishDate", "2027-01-20"),
                                    Map.entry("status", "DRAFT")
                            ))))
                    .andExpect(status().isCreated())
                    .andReturn();
            reqId = objectMapper.readTree(createRes.getResponse().getContentAsString()).get("id").asLong();

            // 실제 운영(외부 @Transactional 없음)과 동일하게 clarify 호출 시 새 사진 INSERT + 설명 UPDATE가 readOnly 오류 없이 성공해야 함
            mockMvc.perform(post("/api/v1/requests/" + reqId + "/clarify")
                            .header("Authorization", auth)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.ofEntries(
                                    Map.entry("title", "비-트랜잭션 코치 사진 동기화 회귀 검증"),
                                    Map.entry("dept", "컴퓨터공학과"),
                                    Map.entry("purpose", "코치 단계에서 사진 추가·설명 수정"),
                                    Map.entry("durationSec", 30),
                                    Map.entry("documentIds", List.of()),
                                    Map.entry("photos", List.of(Map.of(
                                            "id", "ph-step2-1",
                                            "name", "충남도립대 본관·학생회관 (여름 항공).jpg",
                                            "color", "#1B365D",
                                            "imageUrl", "/samples/campus/cnsu-campus-summer.jpg",
                                            "role", "I2V_REF",
                                            "sceneTag", "CAMPUS_AERIAL",
                                            "description", "2단계 코치에서 추가한 여름 본관 항공샷"
                                    )))
                            ))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.refinedPromptPreview").value(org.hamcrest.Matchers.containsString("2단계 코치에서 추가한 여름 본관 항공샷")));
        } finally {
            if (reqId != null) {
                jdbcTemplate.update("DELETE FROM ai_cost_ledger WHERE request_id = ?", reqId);
                jdbcTemplate.update("DELETE FROM content_requests WHERE id = ?", reqId);
            }
            jdbcTemplate.update("DELETE FROM audit_logs WHERE actor_id = ?", requester.getId());
            jdbcTemplate.update("DELETE FROM users WHERE id = ?", requester.getId());
        }
    }
}
