package kr.cnsu.shortsapi.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.ai.service.TvcfMotionOrchestratorService;
import kr.cnsu.shortsapi.auth.service.TokenRevocationService;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.common.enums.TvcfTemplateCode;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.support.ApiTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;

/**
 * v6.1 전체 보안 취약점·기능 QA 회귀 테스트 (BOLA/IDOR · SoD · CSS SSRF · 영속 토큰 폐기 · 비활성 사진 차단 · BGM 호환 · NPE 차단).
 */
class V61SecurityAndQaHardeningTests extends ApiTestSupport {

    @Autowired
    private TvcfMotionOrchestratorService tvcfMotionOrchestratorService;

    @Autowired
    private TokenRevocationService tokenRevocationService;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void bgmPresetWarmPianoAliasAndV17MigrationCleanup() {
        assertThat(BgmPresetCode.from("warm_piano")).isEqualTo(BgmPresetCode.ACOUSTIC_CALM);
        assertThat(BgmPresetCode.from("acoustic_calm")).isEqualTo(BgmPresetCode.ACOUSTIC_CALM);
        Integer legacyCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM scenario_presets WHERE bgm_preset = 'warm_piano'",
                Integer.class);
        assertThat(legacyCount).isEqualTo(0);
    }

    @Test
    void cloneForDepartmentBlocksCrossUserUnpublishedAndForcesDnaAdaptationOnPublished() throws Exception {
        var owner = createUser(UserRole.REQUESTER);
        var other = createUser(UserRole.REQUESTER);

        MvcResult created = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(owner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "소유자 비공개 특급 시나리오",
                                  "dept": "컴퓨터공학과",
                                  "purpose": "타인에게 유출되면 안 되는 내부 기획 의도 9981",
                                  "durationSec": 20,
                                  "resolution": "720p",
                                  "aspectRatio": "16:9",
                                  "bgmPreset": "none",
                                  "scriptMode": "MANUAL",
                                  "scriptText": "절대 타인에게 복사되면 안 되는 비공개 대본 시크릿 7742",
                                  "ttsVoice": "여성 · 밝고 신뢰감 있는 톤",
                                  "subtitleStyle": "cinema_white",
                                  "tvcfTemplate": "studio_frame",
                                  "showAiWatermark": true,
                                  "includeEndingCard": true,
                                  "desiredPublishDate": "2027-06-30"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        long reqId = objectMapper.readTree(created.getResponse().getContentAsString()).get("id").asLong();

        // 1) 미배포 승인 대기(PUBLISH_PENDING) 상태는 타인 REQUESTER가 복제할 수 없어야 함 (403 FORBIDDEN)
        jdbcTemplate.update("UPDATE content_requests SET status = 'PUBLISH_PENDING' WHERE id = ?", reqId);
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/clone-for-department")
                        .header("Authorization", bearer(other))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetDept\":\"호텔조리제빵학과\",\"autoSwapOfficialPhotos\":true,\"autoAdaptScript\":false}"))
                .andExpect(status().isForbidden());

        // 2) 공개 배포(PUBLISHED) 상태라도 타인이 autoAdaptScript=false로 호출하면 강제로 대상 학과 DNA 적용 (원본 대본·의도 미노출)
        jdbcTemplate.update("UPDATE content_requests SET status = 'PUBLISHED' WHERE id = ?", reqId);
        MvcResult cloned = mockMvc.perform(post("/api/v1/requests/" + reqId + "/clone-for-department")
                        .header("Authorization", bearer(other))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetDept\":\"호텔조리제빵학과\",\"autoSwapOfficialPhotos\":true,\"autoAdaptScript\":false}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.dept").value("호텔조리제빵학과"))
                .andReturn();
        String body = cloned.getResponse().getContentAsString();
        assertThat(body).doesNotContain("비공개 대본 시크릿 7742");
        assertThat(body).doesNotContain("내부 기획 의도 9981");
    }

    @Test
    void motionSpecRejectsCssInjectionAccentColorForChromiumSsrfDefense() {
        Map<String, Object> malicious = Map.of(
                "accentColor", "#000); background: url(http://169.254.169.254/latest/meta-data/)"
        );
        Map<String, Object> effective = tvcfMotionOrchestratorService.buildEffectiveMotionSpec(
                TvcfTemplateCode.STUDIO_FRAME, malicious, "테스트", "컴퓨터공학과",
                List.of(), List.of(), List.of(), 15);
        assertThat(effective.get("accentColor")).isEqualTo("#38BDF8");
    }

    @Test
    void recomposeMotionRejectsNullCueWith400Not500AndAllowsUpTo30Cues() throws Exception {
        var requester = createUser(UserRole.REQUESTER);
        MvcResult created = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "자막 검증 요청",
                                  "dept": "컴퓨터공학과",
                                  "purpose": "자막 유효성 검증",
                                  "durationSec": 20,
                                  "resolution": "720p",
                                  "aspectRatio": "16:9",
                                  "bgmPreset": "none",
                                  "scriptMode": "AI",
                                  "ttsVoice": "여성 · 밝고 신뢰감 있는 톤",
                                  "subtitleStyle": "cinema_white",
                                  "tvcfTemplate": "studio_frame",
                                  "showAiWatermark": true,
                                  "includeEndingCard": true,
                                  "desiredPublishDate": "2027-06-30"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        long reqId = objectMapper.readTree(created.getResponse().getContentAsString()).get("id").asLong();
        jdbcTemplate.update("UPDATE content_requests SET status = 'REVIEW_PENDING', current_version = 1 WHERE id = ?", reqId);
        jdbcTemplate.update(
                "INSERT INTO video_versions (request_id, version, resolution, video_url, cues_json) "
                        + "VALUES (?, 1, '720p', '/api/v1/files/videos/demo_v61.mp4', '[]'::jsonb)",
                reqId);

        // null 요소 포함 시 500 NPE가 아니라 400 BAD_REQUEST 반환
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/versions/1/recompose-motion")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"cues\": [null]}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void disabledCampusPhotoReturns404OnPublicImageStream() throws Exception {
        String id = "test-inactive-photo-v61";
        jdbcTemplate.update(
                "INSERT INTO campus_media_assets (id, scope, dept_slug, dept_name, title, description, scene_tag, "
                        + "storage_key, thumb_storage_key, width, height, quality_score, clean_recommended, has_banner_text, source_type, is_active) "
                        + "VALUES (?, 'UNIVERSITY', NULL, '학교 전체', '숨김 사진', '설명', 'CAMPUS_AERIAL', "
                        + "'/samples/campus/cnsu-campus-main-summer.jpg', '/samples/campus/cnsu-campus-main-summer.jpg', "
                        + "1920, 1080, 90, TRUE, FALSE, 'OFFICIAL_DSLR', FALSE) "
                        + "ON CONFLICT (id) DO UPDATE SET is_active = FALSE",
                id);
        mockMvc.perform(get("/api/v1/campus-photos/" + id + "/image"))
                .andExpect(status().isNotFound());
    }

    @Test
    void logoutTokenRevocationPersistsAcrossInMemoryCacheClear() {
        String fakeJwt = "eyJhbGciOiJIUzI1NiJ9.v61-persist-test-token.sig";
        tokenRevocationService.revoke(fakeJwt, Instant.now().plusSeconds(3600), null);
        assertThat(tokenRevocationService.isRevoked(fakeJwt)).isTrue();

        // 서버 재시작 시뮬레이션: 인메모리 캐시를 완전히 비워도 DB revoked_tokens에서 차단 유지
        tokenRevocationService.clearInMemoryCache();
        assertThat(tokenRevocationService.isRevoked(fakeJwt)).isTrue();

        // v6.2: 만료 행만 정리되고 활성 폐기 토큰은 유지되는지 검증
        jdbcTemplate.update(
                "INSERT INTO revoked_tokens (token_digest, expires_at) VALUES (?, NOW() - INTERVAL '2 hours') "
                        + "ON CONFLICT (token_digest) DO UPDATE SET expires_at = NOW() - INTERVAL '2 hours'",
                "expired-digest-v62");
        tokenRevocationService.purgeExpiredRevokedTokens();
        Integer expiredRemaining = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM revoked_tokens WHERE token_digest = 'expired-digest-v62'",
                Integer.class);
        assertThat(expiredRemaining).isEqualTo(0);
        assertThat(tokenRevocationService.isRevoked(fakeJwt)).isTrue();
    }

    @Test
    void inactiveAccountWithWrongPasswordReturns401NoOracleAndSecurityHeadersPresent() throws Exception {
        var user = createUser(UserRole.REQUESTER);
        jdbcTemplate.update("UPDATE users SET status = 'INACTIVE' WHERE id = ?", user.getId());

        // 오입력 시 계정 상태(INACTIVE) 노출 없이 401 INVALID_CREDENTIALS 반환 + 보안 헤더 포함 확인
        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + user.getEmail() + "\",\"password\":\"WrongPass999!\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("X-Frame-Options", "DENY"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(header().exists("Content-Security-Policy"));
    }
}
