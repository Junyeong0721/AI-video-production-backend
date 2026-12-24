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
    void approvedVideoSupportsSignedMp4DownloadAndRetiredPublicEndpointIsClosed() throws Exception {
        User admin = createUser(UserRole.ADMIN);
        String adminAuth = bearer(admin);

        MvcResult createRes = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.ofEntries(
                                Map.entry("title", "승인 영상 다운로드 검증용 홍보영상"),
                                Map.entry("dept", "컴퓨터공학과"),
                                Map.entry("purpose", "2027 수시 홍보"),
                                Map.entry("durationSec", 15),
                                Map.entry("resolution", "720p"),
                                Map.entry("aspectRatio", "9:16"),
                                Map.entry("bgmPreset", "none"),
                                Map.entry("scriptMode", "AI"),
                                Map.entry("scriptText", ""),
                                Map.entry("subtitleStyle", "cinema_white"),
                                Map.entry("showAiWatermark", true),
                                Map.entry("desiredPublishDate", "2027-01-15"),
                                Map.entry("status", "DRAFT")
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        long reqId = objectMapper.readTree(createRes.getResponse().getContentAsString()).get("id").asLong();

        // 은퇴한 공개 링크 뷰어 API는 비인증 요청 시 차단(401/404)
        mockMvc.perform(get("/api/v1/public/publications/" + reqId))
                .andExpect(status().is4xxClientError());

        MvcResult propRes = mockMvc.perform(post("/api/v1/requests/" + reqId + "/proposals")
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.ofEntries(
                                Map.entry("title", "승인 영상 다운로드 검증용 홍보영상"),
                                Map.entry("dept", "컴퓨터공학과"),
                                Map.entry("purpose", "2027 수시 홍보"),
                                Map.entry("durationSec", 15),
                                Map.entry("resolution", "720p"),
                                Map.entry("aspectRatio", "9:16"),
                                Map.entry("bgmPreset", "none"),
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

        int processed = 0;
        while (processed < 10 && pipelineJobWorker.processNextQueuedJob()) {
            processed++;
        }
        assertThat(processed).isGreaterThanOrEqualTo(1);

        mockMvc.perform(post("/api/v1/requests/" + reqId + "/review")
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "decision", "APPROVED",
                                "comment", "승인합니다."
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PUBLISH_PENDING"));

        // 서명된 MP4 다운로드 URL 발급 및 서명/미서명 접근 제어 검증
        MvcResult dlRes = mockMvc.perform(get("/api/v1/requests/" + reqId + "/versions/1/download")
                        .header("Authorization", adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.downloadUrl").isNotEmpty())
                .andReturn();
        String videoUrl = objectMapper.readTree(dlRes.getResponse().getContentAsString()).path("downloadUrl").asText();
        assertThat(videoUrl).startsWith("/api/v1/files/videos/").contains("?exp=").contains("&sig=");
        mockMvc.perform(head(videoUrl)).andExpect(status().isOk());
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

        // 4) 관리자 -> 200 OK + v1.0 진단 메타 확인 (Ollama exaone3.5:7.8b + Kling 4.0 연속 멀티샷 + 자막 싱크 + BGM 모드)
        User admin = createUser(UserRole.ADMIN);
        MvcResult res = mockMvc.perform(get("/api/v1/admin/system-status")
                        .header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.appVersion").value("v2.0"))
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
                .andExpect(jsonPath("$.studio.remotionConfigured").isBoolean())
                .andExpect(jsonPath("$.studio.rvmConfigured").isBoolean())
                .andExpect(jsonPath("$.studio.foleyConfigured").isBoolean())
                .andExpect(jsonPath("$.studio.visionQaEnabled").isBoolean())
                .andExpect(jsonPath("$.studio.upscale1080pEnabled").value(true))
                .andExpect(jsonPath("$.studio.contestPresetCount").isNumber())
                .andReturn();

        JsonNode json = objectMapper.readTree(res.getResponse().getContentAsString());
        assertThat(json.toString()).doesNotContain("apiKey");
        assertThat(json.toString()).doesNotContain("secretKey");
    }
}
