package kr.cnsu.shortsapi.publication;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
 * 비인증 공개 영상 API 및 관리자 시스템 런타임 진단 API 통합 테스트.
 *
 * <p>대상 엔드포인트:
 * <ul>
 *   <li>공개 뷰어: {@code GET/HEAD /api/v1/public/publications}, {@code GET/HEAD /api/v1/public/publications/{id}},
 *       {@code GET/HEAD /api/v1/files/videos/{fileName}}</li>
 *   <li>관리자 진단: {@code GET /api/v1/admin/system-status}, {@code GET /api/v1/admin/system-status/kling-quota}</li>
 * </ul>
 *
 * <p>핵심 검증 규칙:
 * <ul>
 *   <li>미배포 영상({@code DRAFT}, {@code PUBLISH_PENDING})은 비인증 공개 API에서 404로 은닉</li>
 *   <li>배포 완료({@code PUBLISHED}) 영상만 공개 노출하며 내부 PII(이메일)·비용·프롬프트 제거 및 HMAC 서명 MP4 URL 적용</li>
 *   <li>시스템 진단 및 Kling 쿼터 API는 {@code ADMIN} 전용이며 API 키·시크릿을 응답에 절대 포함하지 않음</li>
 * </ul>
 */
class PublicAndSystemStatusApiTests extends ApiTestSupport {

    @Autowired
    private PipelineJobWorker pipelineJobWorker;

    @Autowired
    private ObjectMapper objectMapper;

    // ==========================================================================
    // 1. 비인증 공개 영상 뷰어 노출 범위 · PII 차단 · HMAC 서명 URL 검증
    // ==========================================================================

    /**
     * 요청 생성부터 파이프라인 완료·승인·즉시 배포까지의 전체 흐름을 거쳐,
     * 배포 완료({@code PUBLISHED}) 상태에서만 비인증 공개 API(단건/목록/HEAD/publicationId 폴백)가 열리고
     * 내부 민감 필드(이메일·비용·영문 프롬프트) 제외 및 미서명 MP4 접근 403 차단이 동작하는지 검증한다.
     */
    @Test
    void publicPublicationEndpointOnlyExposesPublishedVideosWithoutInternalPii() throws Exception {
        User admin = createUser(UserRole.ADMIN);
        String adminAuth = bearer(admin);

        // 1) 요청 생성 -> 시안 생성 -> 제출 -> 워커 완료 -> 검수 승인 (아직 PUBLISH_PENDING)
        MvcResult createRes = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.ofEntries(
                                Map.entry("title", "공개 뷰어 검증용 홍보영상"),
                                Map.entry("dept", "컴퓨터공학과"),
                                Map.entry("purpose", "2027 수시 홍보"),
                                Map.entry("durationSec", 15),
                                Map.entry("resolution", "720p"),
                                Map.entry("aspectRatio", "9:16"),
                                Map.entry("bgmPreset", "campus_bright"),
                                Map.entry("scriptMode", "AI"),
                                Map.entry("scriptText", ""),
                                Map.entry("ttsVoice", "ko_female_bright"),
                                Map.entry("subtitleStyle", "navy_bar"),
                                Map.entry("showAiWatermark", true),
                                Map.entry("desiredPublishDate", "2027-01-15"),
                                Map.entry("status", "DRAFT")
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        long reqId = objectMapper.readTree(createRes.getResponse().getContentAsString()).get("id").asLong();

        // 미배포(DRAFT) 상태에서 비인증 공개 API는 404 반환 (만료된 토큰이 붙어도 401이 아니라 404)
        mockMvc.perform(get("/api/v1/public/publications/" + reqId)
                        .header("Authorization", "Bearer invalid.expired.jwt"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PUBLICATION_NOT_FOUND"));

        MvcResult propRes = mockMvc.perform(post("/api/v1/requests/" + reqId + "/proposals")
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.ofEntries(
                                Map.entry("title", "공개 뷰어 검증용 홍보영상"),
                                Map.entry("dept", "컴퓨터공학과"),
                                Map.entry("purpose", "2027 수시 홍보"),
                                Map.entry("durationSec", 15),
                                Map.entry("resolution", "720p"),
                                Map.entry("aspectRatio", "9:16"),
                                Map.entry("bgmPreset", "campus_bright"),
                                Map.entry("scriptMode", "AI"),
                                Map.entry("scriptText", ""),
                                Map.entry("selectedFacts", List.of("전액장학금")),
                                Map.entry("clarifyAnswers", Map.of("q1", List.of("등록금 0원")))
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        String proposalId = objectMapper.readTree(propRes.getResponse().getContentAsString())
                .path("proposals").path(0).path("id").asText();

        mockMvc.perform(post("/api/v1/requests/" + reqId + "/proposals/" + proposalId + "/select")
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk());

        // 워커 실행으로 REVIEW_PENDING 도달 (이전 테스트 잔여 큐 포함 드레인)
        int processed = 0;
        while (processed < 10 && pipelineJobWorker.processNextQueuedJob()) {
            processed++;
        }
        assertThat(processed).isGreaterThanOrEqualTo(1);

        // 승인 (PUBLISH_PENDING)
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/review")
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "decision", "APPROVED",
                                "comment", "승인합니다."
                        ))))
                .andExpect(status().isOk());

        // 승인만 되고 아직 미배포 상태에서는 여전히 404
        mockMvc.perform(get("/api/v1/public/publications/" + reqId))
                .andExpect(status().isNotFound());

        // 즉시 배포 실행 (PUBLISHED)
        mockMvc.perform(post("/api/v1/publications")
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "requestId", reqId,
                                "mode", "IMMEDIATE"
                        ))))
                .andExpect(status().isCreated());

        // 배포 완료 후 비인증 공개 API 200 OK + 내부 민감 정보(이메일·비용·프롬프트) 미포함 검증
        MvcResult pubRes = mockMvc.perform(get("/api/v1/public/publications/" + reqId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.requestId").value(reqId))
                .andExpect(jsonPath("$.title").value("공개 뷰어 검증용 홍보영상"))
                .andExpect(jsonPath("$.dept").value("컴퓨터공학과"))
                .andExpect(jsonPath("$.aspectRatio").value("9:16"))
                .andExpect(jsonPath("$.subtitleStyle").value("navy_bar"))
                .andExpect(jsonPath("$.showAiWatermark").value(true))
                .andExpect(jsonPath("$.videoUrl").isNotEmpty())
                .andExpect(jsonPath("$.cues").isArray())
                .andReturn();

        String body = pubRes.getResponse().getContentAsString();
        assertThat(body).doesNotContain(admin.getEmail());
        assertThat(body).doesNotContain("totalCostUsd");
        assertThat(body).doesNotContain("visualPromptEn");

        // v2.20: publicationId(p.id) 폴백 조회 및 공개 목록 API(GET /api/v1/public/publications) 검증
        long pubId = objectMapper.readTree(body).path("publicationId").asLong();
        mockMvc.perform(get("/api/v1/public/publications/" + pubId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.requestId").value(reqId))
                .andExpect(jsonPath("$.publicationId").value(pubId));

        MvcResult listRes = mockMvc.perform(get("/api/v1/public/publications"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andReturn();
        String listBody = listRes.getResponse().getContentAsString();
        assertThat(listBody).contains("공개 뷰어 검증용 홍보영상");
        assertThat(listBody).doesNotContain(admin.getEmail());
        assertThat(listBody).doesNotContain("totalCostUsd");

        // HEAD /api/v1/public/publications/{id} 및 서명된 MP4 200 OK · 미서명 MP4 403 차단 검증
        mockMvc.perform(head("/api/v1/public/publications/" + reqId))
                .andExpect(status().isOk());
        String videoUrl = objectMapper.readTree(body).path("videoUrl").asText();
        assertThat(videoUrl).startsWith("/api/v1/files/videos/").contains("?exp=").contains("&sig=");
        mockMvc.perform(head(videoUrl))
                .andExpect(status().isOk());
        String unsignedVideoUrl = videoUrl.substring(0, videoUrl.indexOf('?'));
        mockMvc.perform(get(unsignedVideoUrl))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MEDIA_URL_INVALID_OR_EXPIRED"));
    }

    // ==========================================================================
    // 2. 관리자 전용 런타임 진단 및 Kling 쿼터 조회 API 검증
    // ==========================================================================

    /**
     * Kling 잔여 쿼터 진단 API가 비관리자({@code REQUESTER})에게는 403으로 차단되고,
     * API 키가 미설정된 테스트 환경에서는 관리자에게 {@code NOT_CONFIGURED}(잔여 0.0)를 응답하는지 검증한다.
     */
    @Test
    void klingQuotaIsAdminOnlyAndReportsNotConfiguredWithoutKey() throws Exception {
        User requester = createUser(UserRole.REQUESTER);
        mockMvc.perform(get("/api/v1/admin/system-status/kling-quota")
                        .header("Authorization", bearer(requester)))
                .andExpect(status().isForbidden());

        User admin = createUser(UserRole.ADMIN);
        mockMvc.perform(get("/api/v1/admin/system-status/kling-quota")
                        .header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("NOT_CONFIGURED"))
                .andExpect(jsonPath("$.remainingUnits").value(0.0));
    }

    /**
     * 시스템 런타임 상태 진단 API가 미인증(401)·요청자(403)·검수자(403)를 모두 차단하고,
     * 관리자에게만 v2.33 AI/FFmpeg/스토리지/스케줄러 메타 정보를 반환하며 비밀 키가 누출되지 않는지 검증한다.
     */
    @Test
    void systemStatusRequiresAdminAndNeverLeaksSecrets() throws Exception {
        // 1) 미인증 -> 401
        mockMvc.perform(get("/api/v1/admin/system-status"))
                .andExpect(status().isUnauthorized());

        // 2) 요청자 -> 403
        User requester = createUser(UserRole.REQUESTER);
        mockMvc.perform(get("/api/v1/admin/system-status")
                        .header("Authorization", bearer(requester)))
                .andExpect(status().isForbidden());

        // 3) 검수자 -> 403
        User reviewer = createUser(UserRole.REVIEWER);
        mockMvc.perform(get("/api/v1/admin/system-status")
                        .header("Authorization", bearer(reviewer)))
                .andExpect(status().isForbidden());

        // 4) 관리자 -> 200 OK + v2.36 진단 메타 확인 (Ollama exaone3.5:7.8b + Kling 4.0 연속 멀티샷 + 자막 싱크 + BGM 모드)
        User admin = createUser(UserRole.ADMIN);
        MvcResult res = mockMvc.perform(get("/api/v1/admin/system-status")
                        .header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.appVersion").value("v2.36"))
                .andExpect(jsonPath("$.aiMode").value("stub"))
                .andExpect(jsonPath("$.providers.llmProvider").value("ollama"))
                .andExpect(jsonPath("$.providers.llmModel").value("exaone3.5:7.8b"))
                .andExpect(jsonPath("$.providers.llmMode").value("stub"))
                .andExpect(jsonPath("$.providers.llmConfigured").isBoolean())
                .andExpect(jsonPath("$.providers.klingConfigured").isBoolean())
                .andExpect(jsonPath("$.providers.klingModel").value("kling-4.0"))
                .andExpect(jsonPath("$.providers.nativeAudioMode").value("kling-native"))
                .andExpect(jsonPath("$.providers.klingContinuousMode").value(true))
                .andExpect(jsonPath("$.providers.klingMaxSingleClipSec").value(30))
                .andExpect(jsonPath("$.ffmpeg.subtitleAlignMode").isString())
                .andExpect(jsonPath("$.storage.backend").value("local"))
                .andExpect(jsonPath("$.storage.bgmReadyCount").value(3))
                .andExpect(jsonPath("$.storage.bgmGenerationMode").isString())
                .andExpect(jsonPath("$.storage.bgmAiReady").isBoolean())
                .andExpect(jsonPath("$.scheduler.enabled").isBoolean())
                .andReturn();

        JsonNode json = objectMapper.readTree(res.getResponse().getContentAsString());
        assertThat(json.toString()).doesNotContain("apiKey");
        assertThat(json.toString()).doesNotContain("secretKey");
    }
}
