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
 * v2.16 캠퍼스 공식 실사 사진 메타데이터 및 30초(6컷) 자동 매핑 통합 회귀 테스트.
 *
 * <p>대상 엔드포인트:
 * {@code POST/GET /api/v1/requests}, {@code POST /api/v1/requests/{id}/duplicate},
 * {@code POST /api/v1/requests/{id}/clarify}, {@code POST /api/v1/requests/{id}/proposals}
 *
 * <p>검증 항목:
 * <ul>
 *   <li>Flyway V5 {@code request_assets(scene_tag, description)} 저장·조회·복제 영속화</li>
 *   <li>Step 2 AI 프롬프트 코치({@code /clarify}) 호출 시 사진 역할·설명 실시간 동기화 및 {@code refinedPromptPreview} 반영</li>
 *   <li>30초(6컷) 3안 시안 생성 시 첨부된 충남도립대 공식 실사 4장의 정규 DB {@code photoId} 자동 매핑 정합성</li>
 *   <li>실제 운영과 동일한 비-트랜잭션 경계({@code Propagation.NOT_SUPPORTED})에서 코치 사진 동기화 시 {@code readOnly} 오류 미발생 회귀 검증</li>
 * </ul>
 */
class V216CampusPhotosAnd30sApiTests extends ApiTestSupport {

    @Autowired
    private ObjectMapper objectMapper;

    // ==========================================================================
    // 1. 공식 실사 사진 메타데이터 영속화 · 코치 동기화 · 30초(6컷) 자동 매핑 검증
    // ==========================================================================

    /**
     * 캠퍼스 공식 실사 4장을 첨부한 30초 요청에서 {@code sceneTag}/{@code description}의 저장·복제 보존,
     * Step 2 프롬프트 코치 미리보기 반영, 그리고 Step 3 6컷 시안의 정규 DB {@code photoId} 자동 배치
     * (1컷·6컷 항공샷 배치 포함)가 모두 일관되게 동작하는지 검증한다.
     */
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

    // ==========================================================================
    // 2. 비-트랜잭션 환경(운영 동일) 코치 사진 동기화 readOnly 회귀 검증
    // ==========================================================================

    /**
     * 테스트 클래스의 기본 롤백 트랜잭션을 끈({@code Propagation.NOT_SUPPORTED}) 상태에서
     * {@code POST /clarify}가 새 사진 INSERT 및 설명 UPDATE를 수행할 때 읽기 전용 트랜잭션 충돌 없이 성공하는지 검증한다.
     *
     * <p>트랜잭션 자동 롤백이 꺼져 있으므로 테스트 종료 시 {@code finally} 블록에서 생성 레코드를 직접 정리한다.
     */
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
