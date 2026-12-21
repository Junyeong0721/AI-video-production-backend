package kr.cnsu.shortsapi.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.ai.service.KlingAccountService;
import kr.cnsu.shortsapi.ai.worker.PipelineJobWorker;
import kr.cnsu.shortsapi.auth.service.TokenRevocationService;
import kr.cnsu.shortsapi.common.config.ApiRateLimitFilter;
import kr.cnsu.shortsapi.common.config.RequestPathNormalizer;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.storage.service.ImageMetadataStripper;
import kr.cnsu.shortsapi.storage.service.LocalFileStorageService;
import kr.cnsu.shortsapi.support.ApiTestSupport;
import kr.cnsu.shortsapi.user.entity.User;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;

/**
 * QA Round 13 (v2.16.1) 및 Round 14 보안 · 동시성 · 예산 무결성 · 이미지 파서 회귀 검증 통합 테스트.
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>파일/미디어 보안: {@code /api/v1/uploads/presign}, {@code /api/v1/uploads/direct/**}, {@code ImageMetadataStripper}, {@code LocalFileStorageService}</li>
 *   <li>인증·세션·속도 제한: {@code TokenRevocationService}, {@code ApiRateLimitFilter}, {@code RequestPathNormalizer}, {@code /api/v1/auth/**}</li>
 *   <li>요청·부분 재생성·예산 원장: {@code /api/v1/requests/**}, {@code /api/v1/dashboard/summary}, {@code ai_cost_ledger}, {@code system_policies}</li>
 *   <li>외부 AI 계정 캐시: {@code KlingAccountService}</li>
 * </ul>
 *
 * <p>핵심 방어 시나리오: 타인 사진 하이재킹/HMAC 오라클, 퍼센트 인코딩 Rate Limit 우회,
 * 반려 후 컷 확장 시 해상도/예산/누락컷 우회, JWT 폐기 서버 재시작 영속성, 삭제 후 월예산 보존,
 * WebP 정수 오버플로 및 손상 이미지 Fail-Closed, 미배포 구버전 다운로드 격리, BCrypt 72바이트 초과 안전 처리.
 */
class QaRound13SecurityAndConcurrencyTests extends ApiTestSupport {

    /** PNG 8바이트 시그니처와 최소 헤더만 포함한 테스트용 정상 최소 PNG 바이트 시퀀스 */
    private static final byte[] VALID_MINIMAL_PNG = new byte[] {
            (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x00
    };

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private LocalFileStorageService storageService;

    @Autowired
    private PipelineJobWorker pipelineJobWorker;

    @Autowired
    private TokenRevocationService tokenRevocationService;

    @Autowired
    private JwtDecoder jwtDecoder;

    // ==========================================================================
    // 1. P0-1: 교차 테넌트 사진 하이재킹 · HMAC 오라클 · 디스크 삭제 방지
    // ==========================================================================

    /**
     * 방어 대상 공격: 피해자가 업로드한 사진의 {@code storage_key} 경로(또는 서명 URL)를 공격자가
     * 자신의 신규 요청이나 {@code clarify} 요청에 첨부해 타인 사진에 대한 서명을 얻거나 소유권을 탈취·삭제하려는 IDOR 공격.
     * {@code uploaded_media.owner_id} 검증으로 403 {@code PHOTO_ACCESS_DENIED} 차단 및 원본 파일 보존을 확인한다.
     */
    @Test
    void p0_1_blocksCrossTenantPhotoHijackingHmacOracleAndDiskDeletion() throws Exception {
        User victim = createUser(UserRole.REQUESTER);
        User attacker = createUser(UserRole.REQUESTER);

        // 1) 피해자가 정상 Presign + Direct Upload로 사진 업로드 (uploaded_media에 owner_id 기록)
        MvcResult presignRes = mockMvc.perform(post("/api/v1/uploads/presign")
                        .header("Authorization", bearer(victim))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileName\":\"victim.png\",\"contentType\":\"image/png\",\"sizeBytes\":12,\"portraitConsentConfirmed\":true}"))
                .andExpect(status().isOk())
                .andReturn();
        String uploadUrl = JsonPath.read(presignRes.getResponse().getContentAsString(), "$.uploadUrl");
        String publicUrl = JsonPath.read(presignRes.getResponse().getContentAsString(), "$.publicUrl");
        String fileKey = JsonPath.read(presignRes.getResponse().getContentAsString(), "$.fileKey");
        String directPath = uploadUrl.substring(uploadUrl.indexOf("/api/v1/uploads/direct/"));

        mockMvc.perform(put(directPath)
                        .contentType(MediaType.IMAGE_PNG)
                        .content(VALID_MINIMAL_PNG))
                .andExpect(status().isOk());

        Path storedFile = storageService.resolveManagedPath(fileKey);
        assertThat(Files.exists(storedFile)).isTrue();
        String unsignedPhotoUrl = "/api/v1/files/" + fileKey;

        // 2) 공격자가 피해자의 storage_key URL을 자신의 신규 요청에 첨부 시도 -> 403 PHOTO_ACCESS_DENIED 차단
        Map<String, Object> hijackBody = Map.ofEntries(
                Map.entry("title", "타인 사진 하이재킹 시도"),
                Map.entry("dept", "컴퓨터공학과"),
                Map.entry("purpose", "보안 검증"),
                Map.entry("durationSec", 15),
                Map.entry("resolution", "720p"),
                Map.entry("aspectRatio", "16:9"),
                Map.entry("bgmPreset", "campus_bright"),
                Map.entry("scriptMode", "AI"),
                Map.entry("scriptText", ""),
                Map.entry("ttsVoice", "ko_female_bright"),
                Map.entry("subtitleStyle", "clean_white"),
                Map.entry("showAiWatermark", true),
                Map.entry("desiredPublishDate", "2027-01-15"),
                Map.entry("status", "DRAFT"),
                Map.entry("photos", List.of(
                        Map.of("id", "hijack-1", "name", "stolen.png", "imageUrl", unsignedPhotoUrl, "role", "I2V_REF")
                ))
        );
        mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(attacker))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(hijackBody)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("PHOTO_ACCESS_DENIED"));

        // 3) 공격자 자신의 DRAFT에 clarify/update로 피해자 사진 첨부 시도 -> 403 차단 및 물리 파일 보존 확인
        Long attackerReqId = createDraft(attacker, "공격자 본인 초안", 15);
        mockMvc.perform(post("/api/v1/requests/" + attackerReqId + "/clarify")
                        .header("Authorization", bearer(attacker))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", "공격자 본인 초안",
                                "dept", "컴퓨터공학과",
                                "purpose", "보안 검증",
                                "durationSec", 15,
                                "photos", List.of(
                                        Map.of("id", "h2", "name", "stolen.png", "imageUrl", publicUrl, "role", "I2V_REF")
                                )
                        ))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("PHOTO_ACCESS_DENIED"));

        assertThat(Files.exists(storedFile)).isTrue();
    }

    // ==========================================================================
    // 2. P1-2: 퍼센트 인코딩 경로 정규화 및 Presign Rate Limit 검증
    // ==========================================================================

    /**
     * 방어 대상 공격: {@code /api/v1/auth/log%69n}이나 세미콜론 파라미터({@code ;jsessionid=1}) 같은
     * URL 인코딩 변형으로 {@code ApiRateLimitFilter}의 경로 매칭을 회피하려는 시도와
     * {@code /api/v1/uploads/presign} 무제한 호출을 통한 스토리지 고갈 공격을 차단하는지 검증한다.
     */
    @Test
    void p1_2_percentEncodedPathsCannotBypassRateLimitAndPresignIsRateLimited() throws Exception {
        assertThat(RequestPathNormalizer.normalize("/api/v1/auth/log%69n")).isEqualTo("/api/v1/auth/login");
        assertThat(RequestPathNormalizer.normalize("/api/v1/requests/7/cl%61rify;jsessionid=1/"))
                .isEqualTo("/api/v1/requests/7/clarify");

        ApiRateLimitFilter filter = new ApiRateLimitFilter(true, 2, 2, 2, 2, 2, 5, objectMapper);

        // 퍼센트 인코딩(/auth/log%69n)과 일반(/auth/login)이 동일 버킷으로 합산되어 3회째 429 차단
        for (String uri : List.of("/api/v1/auth/login", "/api/v1/auth/log%69n")) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", uri);
            req.setRemoteAddr("198.51.100.10");
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, new MockFilterChain());
            assertThat(res.getStatus()).isEqualTo(200);
        }
        MockHttpServletRequest blockedLogin = new MockHttpServletRequest("POST", "/api/v1/auth/log%69n");
        blockedLogin.setRemoteAddr("198.51.100.10");
        MockHttpServletResponse blockedLoginRes = new MockHttpServletResponse();
        filter.doFilter(blockedLogin, blockedLoginRes, new MockFilterChain());
        assertThat(blockedLoginRes.getStatus()).isEqualTo(429);

        // /uploads/presign 속도 제한 확인
        for (int i = 0; i < 2; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/uploads/pres%69gn");
            req.setRemoteAddr("198.51.100.11");
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, new MockFilterChain());
            assertThat(res.getStatus()).isEqualTo(200);
        }
        MockHttpServletRequest blockedUpload = new MockHttpServletRequest("POST", "/api/v1/uploads/presign");
        blockedUpload.setRemoteAddr("198.51.100.11");
        MockHttpServletResponse blockedUploadRes = new MockHttpServletResponse();
        filter.doFilter(blockedUpload, blockedUploadRes, new MockFilterChain());
        assertThat(blockedUploadRes.getStatus()).isEqualTo(429);
    }

    // ==========================================================================
    // 3. P1-3: 반려 후 영상 길이 확장 시 누락 컷 예산·해상도 우회 차단
    // ==========================================================================

    /**
     * 방어 대상 공격: 15초(3컷) 720p로 생성·반려된 요청을 30초(6컷) 시안으로 확장한 뒤,
     * 부분 재생성({@code TTS})을 호출해 (1) 기존 클립과 다른 1080p 해상도로 우회 상향하거나
     * (2) 새로 추가된 4~6컷 생성 비용이 누락되어 요청당 예산 상한을 우회하는 취약점을 차단한다.
     */
    @Test
    void p1_3_rejectedDurationExpansionPartialRegenEnforcesMissingCutBudgetAndResolution() throws Exception {
        User admin = createUser(UserRole.ADMIN);
        Long reqId = createQueuedAndRunToReviewPending(admin, "길이 확장 예산 우회 검증", 15);

        // 반려(REJECTED) 후 15초(3컷) -> 30초(6컷)으로 확장
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/review")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"REJECTED\",\"reasonCode\":\"SCRIPT_ERROR\",\"comment\":\"30초로 늘려주세요\"}"))
                .andExpect(status().isOk());

        List<Map<String, Object>> sixScenes = List.of(
                Map.of("sceneNo", 1, "durationSec", 5, "timeRangeLabel", "00:00~00:05", "label", "1컷", "bg", "#1B365D", "narrationKo", "충남도립대 캠퍼스", "visualPromptEn", "Campus aerial"),
                Map.of("sceneNo", 2, "durationSec", 5, "timeRangeLabel", "00:05~00:10", "label", "2컷", "bg", "#1B365D", "narrationKo", "실습실 소개", "visualPromptEn", "Lab shot"),
                Map.of("sceneNo", 3, "durationSec", 5, "timeRangeLabel", "00:10~00:15", "label", "3컷", "bg", "#1B365D", "narrationKo", "전액장학금 혜택", "visualPromptEn", "Student shot"),
                Map.of("sceneNo", 4, "durationSec", 5, "timeRangeLabel", "00:15~00:20", "label", "4컷", "bg", "#1B365D", "narrationKo", "추가 4컷", "visualPromptEn", "Extra scene 4"),
                Map.of("sceneNo", 5, "durationSec", 5, "timeRangeLabel", "00:20~00:25", "label", "5컷", "bg", "#1B365D", "narrationKo", "추가 5컷", "visualPromptEn", "Extra scene 5"),
                Map.of("sceneNo", 6, "durationSec", 5, "timeRangeLabel", "00:25~00:30", "label", "6컷", "bg", "#1B365D", "narrationKo", "추가 6컷", "visualPromptEn", "Extra scene 6")
        );

        // status를 생략해 REJECTED 상태를 유지한 채 15초(3컷) -> 30초(6컷) 시안으로 확장 (BE-P1-3 실공격 벡터)
        mockMvc.perform(put("/api/v1/requests/" + reqId)
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.ofEntries(
                                Map.entry("title", "길이 확장 예산 우회 검증"),
                                Map.entry("dept", "컴퓨터공학과"),
                                Map.entry("purpose", "30초로 확장"),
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
                                Map.entry("proposals", List.of(Map.of(
                                        "id", "exp-a",
                                        "code", "A",
                                        "name", "확장 6컷 안",
                                        "tone", "밝은 톤",
                                        "scenes", sixScenes
                                ))),
                                Map.entry("selectedProposalId", "exp-a")
                        ))))
                .andExpect(status().isOk());

        // 1) 기존 1~3컷을 재사용하는 TTS 재생성에서 1080p 해상도 상향 시도 -> 400 RESOLUTION_MISMATCH 차단
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/regenerate")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"target\":\"TTS\",\"resolution\":\"1080p\",\"comment\":\"해상도 우회 시도\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("RESOLUTION_MISMATCH"));

        // 2) 요청당 비용 상한을 기존 누적액 + $0.05로 낮춘 뒤 누락된 4~6컷(15초) TTS 재생성 시도 -> 400 REQUEST_COST_LIMIT_EXCEEDED 차단
        BigDecimal currentCost = jdbcTemplate.queryForObject(
                "SELECT total_cost_usd FROM content_requests WHERE id = ?", BigDecimal.class, reqId);
        jdbcTemplate.update("UPDATE system_policies SET cost_limit_usd = ? WHERE id = 1",
                currentCost.add(new BigDecimal("0.05")));

        mockMvc.perform(post("/api/v1/requests/" + reqId + "/regenerate")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"target\":\"TTS\",\"comment\":\"무료 예산 우회 시도\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BUDGET_EXCEEDED"));
    }

    // ==========================================================================
    // 4. P1-4: JWT 강제 폐기 DB 영속화(서버 재시작 후 부활 방지)
    // ==========================================================================

    /**
     * 방어 대상 결함: 강제 로그아웃·비밀번호 변경 등으로 사용자 토큰을 폐기한 뒤 서버 재시작(인메모리 캐시 소실)이
     * 발생하더라도 이전에 발급된 JWT가 다시 유효해지지 않고 DB 기준 시각으로 계속 차단되는지 검증한다.
     */
    @Test
    void p1_4_tokenRevocationPersistsAndNeverResurrectsAfterCacheClear() {
        User user = createUser(UserRole.REQUESTER);
        String oldToken = jwtTokenService.issue(user, false);
        Jwt oldJwt = jwtDecoder.decode(oldToken);
        assertThat(tokenRevocationService.isRevoked(oldJwt, user.getId())).isFalse();

        tokenRevocationService.revokeAllForUser(user.getId());
        assertThat(tokenRevocationService.isRevoked(oldJwt, user.getId())).isTrue();

        // 캐시 초기화(서버 재시작 시뮬레이션) 후에도 DB 기준 시각으로 여전히 무효
        tokenRevocationService.clearInMemoryCache();
        assertThat(tokenRevocationService.isRevoked(oldJwt, user.getId())).isTrue();
    }

    // ==========================================================================
    // 5. P2-9: 유료 생성 요청 삭제 후 ai_cost_ledger 기반 월예산 보존
    // ==========================================================================

    /**
     * 방어 대상 공격/결함: 유료 AI 파이프라인을 실행해 비용이 발생한 요청을 {@code bulkDelete}로 삭제했을 때
     * 월간 누적 집행액({@code monthlySpentUsd})이 0으로 초기화되어 월 예산 한도를 무한 우회하는 문제를
     * 독립 비용 원장({@code ai_cost_ledger})으로 방지하는지 검증한다.
     */
    @Test
    void p2_9_bulkDeletePaidRequestPreservesMonthlySpendViaCostLedger() throws Exception {
        User admin = createUser(UserRole.ADMIN);
        Long reqId = createQueuedAndRunToReviewPending(admin, "삭제 후 월예산 보존 검증", 15);

        BigDecimal reqCost = jdbcTemplate.queryForObject(
                "SELECT total_cost_usd FROM content_requests WHERE id = ?", BigDecimal.class, reqId);
        assertThat(reqCost).isGreaterThan(BigDecimal.ZERO);

        MvcResult beforeRes = mockMvc.perform(get("/api/v1/dashboard/summary")
                        .header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andReturn();
        double spentBefore = ((Number) JsonPath.read(beforeRes.getResponse().getContentAsString(), "$.monthlySpentUsd")).doubleValue();

        // 요청 삭제(bulkDelete) 수행
        mockMvc.perform(delete("/api/v1/requests/bulk")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ids\":[" + reqId + "]}"))
                .andExpect(status().isNoContent());

        // 삭제 후에도 ai_cost_ledger가 비용을 보존해 월간 집행액이 0으로 리셋되지 않음
        MvcResult afterRes = mockMvc.perform(get("/api/v1/dashboard/summary")
                        .header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andReturn();
        double spentAfter = ((Number) JsonPath.read(afterRes.getResponse().getContentAsString(), "$.monthlySpentUsd")).doubleValue();
        assertThat(spentAfter).isGreaterThanOrEqualTo(spentBefore);
    }

    // ==========================================================================
    // 6. P2-10: WebP 청크 크기 정수 오버플로 DoS/500 방어
    // ==========================================================================

    /**
     * 방어 대상 공격: WebP 청크 크기에 {@code 0x7FFFFFFF}(홀수 최대 양수)를 넣어 짝수 패딩 덧셈({@code chunkSize + 1}) 시
     * 부호 있는 32비트 정수 오버플로(음수 전환)로 무한 루프나 HTTP 500을 유발하는 악성 파일 업로드를
     * {@code IllegalArgumentException} 및 HTTP 400 {@code INVALID_IMAGE_CONTENT}로 안전 차단하는지 검증한다.
     */
    @Test
    void p2_10_webpChunkSizeOverflowThrowsIllegalArgumentAndDirectUploadReturns400() throws Exception {
        // 0x7FFFFFFF (2147483647) 홀수 청크 크기 -> 이전 int padded = chunkSize + 1 음수 오버플로 500 재현 payload
        ByteArrayOutputStream evilWebp = new ByteArrayOutputStream();
        evilWebp.write("RIFF".getBytes(StandardCharsets.US_ASCII));
        evilWebp.write(new byte[] { 0x10, 0x00, 0x00, 0x00 });
        evilWebp.write("WEBP".getBytes(StandardCharsets.US_ASCII));
        evilWebp.write("VP8 ".getBytes(StandardCharsets.US_ASCII));
        evilWebp.write(new byte[] { (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x7F }); // 0x7FFFFFFF LE
        evilWebp.write(new byte[] { 0x00, 0x00, 0x00, 0x00 });

        assertThatThrownBy(() -> ImageMetadataStripper.strip(evilWebp.toByteArray(), "image/webp"))
                .isInstanceOf(IllegalArgumentException.class);

        User requester = createUser(UserRole.REQUESTER);
        MvcResult presignRes = mockMvc.perform(post("/api/v1/uploads/presign")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileName\":\"evil.webp\",\"contentType\":\"image/webp\",\"sizeBytes\":24,\"portraitConsentConfirmed\":true}"))
                .andExpect(status().isOk())
                .andReturn();
        String uploadUrl = JsonPath.read(presignRes.getResponse().getContentAsString(), "$.uploadUrl");
        String directPath = uploadUrl.substring(uploadUrl.indexOf("/api/v1/uploads/direct/"));

        // HTTP 500이 아니라 400 INVALID_IMAGE_CONTENT로 안전하게 차단되어야 함
        mockMvc.perform(put(directPath)
                        .contentType("image/webp")
                        .content(evilWebp.toByteArray()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_IMAGE_CONTENT"));
    }

    // ==========================================================================
    // 7. P2-12: 게시 완료 요청의 미배포 구버전 타인 다운로드 격리
    // ==========================================================================

    /**
     * 방어 대상 공격: 요청자 역할에 MP4 다운로드 권한이 허용된 정책에서, 게시 완료({@code PUBLISHED})된 타인 요청의
     * 최종 배포 버전(v2) 외에 반려·교체된 미배포 구버전(v1)까지 타인이 다운로드할 수 있는 버전 격리 누락을 차단한다.
     */
    @Test
    void p2_12_crossUserCannotDownloadPriorRejectedVersionOfPublishedRequest() throws Exception {
        User owner = createUser(UserRole.REQUESTER);
        User otherRequester = createUser(UserRole.REQUESTER);
        User admin = createUser(UserRole.ADMIN);

        // 정책에서 REQUESTER에게도 MP4 다운로드 허용 시나리오
        jdbcTemplate.update(
                "UPDATE system_policies SET role_permissions_json = jsonb_set(role_permissions_json, '{REQUESTER,downloadMp4}', 'true'::jsonb) WHERE id = 1");

        // v1 생성 후 반려 -> v2 재생성 후 승인·배포(PUBLISHED)
        Long reqId = createQueuedAndRunToReviewPending(owner, "구버전 다운로드 격리 검증", 15);
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/regenerate")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"target\":\"SUBTITLE\",\"comment\":\"v2 생성\"}"))
                .andExpect(status().isOk());
        drainQueue();

        mockMvc.perform(post("/api/v1/requests/" + reqId + "/review")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"APPROVED\",\"comment\":\"v2 승인\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/publications")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestId\":" + reqId + ",\"mode\":\"IMMEDIATE\"}"))
                .andExpect(status().isCreated());

        // 타 요청자는 배포된 최종 버전(v2)은 다운로드 가능하지만, 미배포 구버전(v1)은 403 차단
        mockMvc.perform(get("/api/v1/requests/" + reqId + "/versions/2/download")
                        .header("Authorization", bearer(otherRequester)))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/requests/" + reqId + "/versions/1/download")
                        .header("Authorization", bearer(otherRequester)))
                .andExpect(status().isForbidden());
    }

    // ==========================================================================
    // 8. P3-16: 외부 AI 계정 오류 캐시 TTL 상한 검증
    // ==========================================================================

    /**
     * 방어 대상 장애 모드: Kling 계정 잔액/상태 조회가 일시적 네트워크 오류로 실패했을 때 오류 응답이 너무 오래 캐시되어
     * 복구 후에도 운영 화면에 장시간 장애 상태로 고정되는 문제를 막기 위해 {@code ERROR_CACHE_TTL}이 30초 이하인지 검증한다.
     */
    @Test
    void p3_16_klingAccountServiceErrorTtlIsShort() throws Exception {
        var field = KlingAccountService.class.getDeclaredField("ERROR_CACHE_TTL");
        field.setAccessible(true);
        Duration errTtl = (Duration) field.get(null);
        assertThat(errTtl).isLessThanOrEqualTo(Duration.ofSeconds(30));
    }

    // ==========================================================================
    // 9. Round 14: BCrypt 72바이트 · 손상 이미지 Fail-Closed · 누락컷 자막 재생성 차단
    // ==========================================================================

    /**
     * 방어 대상 장애/공격: Spring Security 7의 BCrypt 72바이트 UTF-8 길이 제한을 초과하는 멀티바이트(한글) 비밀번호 입력 시
     * 서버가 처리되지 않은 예외(HTTP 500)를 내는 대신, 비밀번호 변경은 400 {@code PASSWORD_TOO_LONG}으로,
     * 로그인은 401 {@code INVALID_CREDENTIALS}로 일관되게 응답하는지 검증한다.
     */
    @Test
    void r14_p1_3_changePasswordAndLoginRejectOver72Utf8BytesCleanlyWithout500() throws Exception {
        User user = createUser(UserRole.REQUESTER);
        // 한글 24자(72바이트) + "a1"(2바이트) = 26글자 / 74 UTF-8 바이트 -> Spring Security 7 BCrypt 72B 제한에서 500 대신 400 차단
        String multibyteOver72 = "가".repeat(24) + "a1";
        mockMvc.perform(post("/api/v1/auth/change-password")
                        .header("Authorization", bearer(user))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "currentPassword", "Passw0rd!",
                                "newPassword", multibyteOver72
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PASSWORD_TOO_LONG"));

        // 로그인 시 73바이트 이상 비밀번호도 HTTP 500 대신 401 INVALID_CREDENTIALS 반환
        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "email", user.getEmail(),
                                "password", "A".repeat(80) + "1!",
                                "remember", false
                        ))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
    }

    /**
     * 방어 대상 공격: 앞 4바이트만 위장한 가짜 PNG나 3바이트 초단형 깨진 JPEG처럼 파싱할 수 없는 비정상 바이너리를
     * 메타데이터 제거 없이 통과(Fail-Open)시키지 않고 400 {@code INVALID_IMAGE_CONTENT}로 Fail-Closed 차단하는지 검증한다.
     */
    @Test
    void r14_p2_1_malformedShortImagesAndBadPngSignatureFailClosedWith400() throws Exception {
        User requester = createUser(UserRole.REQUESTER);

        // 1) \x89PNG 다음 4바이트가 깨진 위조 PNG
        byte[] fakePng = new byte[] {
                (byte) 0x89, 'P', 'N', 'G', 'X', 'X', 'X', 'X', 1, 2, 3, 4, 5, 6, 7, 8
        };
        MvcResult p1 = mockMvc.perform(post("/api/v1/uploads/presign")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileName\":\"fake.png\",\"contentType\":\"image/png\",\"sizeBytes\":16,\"portraitConsentConfirmed\":true}"))
                .andExpect(status().isOk())
                .andReturn();
        String u1 = JsonPath.read(p1.getResponse().getContentAsString(), "$.uploadUrl");
        mockMvc.perform(put(u1.substring(u1.indexOf("/api/v1/uploads/direct/")))
                        .contentType(MediaType.IMAGE_PNG)
                        .content(fakePng))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_IMAGE_CONTENT"));

        // 2) 3바이트 초단형 JPEG
        byte[] tinyJpeg = new byte[] { (byte) 0xFF, (byte) 0xD8, (byte) 0xFF };
        MvcResult p2 = mockMvc.perform(post("/api/v1/uploads/presign")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileName\":\"tiny.jpg\",\"contentType\":\"image/jpeg\",\"sizeBytes\":3,\"portraitConsentConfirmed\":true}"))
                .andExpect(status().isOk())
                .andReturn();
        String u2 = JsonPath.read(p2.getResponse().getContentAsString(), "$.uploadUrl");
        mockMvc.perform(put(u2.substring(u2.indexOf("/api/v1/uploads/direct/")))
                        .contentType(MediaType.IMAGE_JPEG)
                        .content(tinyJpeg))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_IMAGE_CONTENT"));
    }

    /**
     * 방어 대상 결함/우회: 반려 후 영상 길이를 15초(3컷)에서 30초(6컷)로 늘린 상태에서 4~6컷 원본 클립이 존재하지 않는데도
     * 무료 자막 부분 재생성({@code SUBTITLE})을 실행해 깨진 합성이 진행되는 것을 409 {@code MISSING_PRIOR_CLIPS}로 차단한다.
     */
    @Test
    void r14_p2_2_subtitlePartialRegenAfterRejectedDurationExpansionReturns409MissingPriorClips() throws Exception {
        User admin = createUser(UserRole.ADMIN);
        Long reqId = createQueuedAndRunToReviewPending(admin, "자막부분재생성 누락컷 차단", 15);
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/review")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"REJECTED\",\"reasonCode\":\"SCRIPT_ERROR\",\"comment\":\"30초로 변경\"}"))
                .andExpect(status().isOk());

        List<Map<String, Object>> sixScenes = List.of(
                Map.of("sceneNo", 1, "durationSec", 5, "timeRangeLabel", "00:00~00:05", "label", "1컷", "bg", "#1B365D", "narrationKo", "1", "visualPromptEn", "s1"),
                Map.of("sceneNo", 2, "durationSec", 5, "timeRangeLabel", "00:05~00:10", "label", "2컷", "bg", "#1B365D", "narrationKo", "2", "visualPromptEn", "s2"),
                Map.of("sceneNo", 3, "durationSec", 5, "timeRangeLabel", "00:10~00:15", "label", "3컷", "bg", "#1B365D", "narrationKo", "3", "visualPromptEn", "s3"),
                Map.of("sceneNo", 4, "durationSec", 5, "timeRangeLabel", "00:15~00:20", "label", "4컷", "bg", "#1B365D", "narrationKo", "4", "visualPromptEn", "s4"),
                Map.of("sceneNo", 5, "durationSec", 5, "timeRangeLabel", "00:20~00:25", "label", "5컷", "bg", "#1B365D", "narrationKo", "5", "visualPromptEn", "s5"),
                Map.of("sceneNo", 6, "durationSec", 5, "timeRangeLabel", "00:25~00:30", "label", "6컷", "bg", "#1B365D", "narrationKo", "6", "visualPromptEn", "s6")
        );
        mockMvc.perform(put("/api/v1/requests/" + reqId)
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.ofEntries(
                                Map.entry("title", "자막부분재생성 누락컷 차단"),
                                Map.entry("dept", "컴퓨터공학과"),
                                Map.entry("purpose", "30초로 확장"),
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
                                Map.entry("proposals", List.of(Map.of(
                                        "id", "exp-sub",
                                        "code", "A",
                                        "name", "확장 6컷",
                                        "tone", "밝은 톤",
                                        "scenes", sixScenes
                                ))),
                                Map.entry("selectedProposalId", "exp-sub")
                        ))))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/requests/" + reqId + "/regenerate")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"target\":\"SUBTITLE\",\"comment\":\"누락컷 $0 자막 재생성 시도\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("MISSING_PRIOR_CLIPS"));
    }

    // ==========================================================================
    // 10. 테스트 픽스처 및 워커 실행 헬퍼
    // ==========================================================================

    /**
     * 지정한 사용자와 목표 재생 길이로 {@code DRAFT} 제작 요청을 생성하고 ID를 반환한다.
     */
    private Long createDraft(User actor, String title, int durationSec) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(actor))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.ofEntries(
                                Map.entry("title", title),
                                Map.entry("dept", "컴퓨터공학과"),
                                Map.entry("purpose", "보안 회귀 테스트"),
                                Map.entry("durationSec", durationSec),
                                Map.entry("resolution", "720p"),
                                Map.entry("aspectRatio", "16:9"),
                                Map.entry("bgmPreset", "campus_bright"),
                                Map.entry("scriptMode", "AI"),
                                Map.entry("scriptText", ""),
                                Map.entry("ttsVoice", "ko_female_bright"),
                                Map.entry("subtitleStyle", "clean_white"),
                                Map.entry("showAiWatermark", true),
                                Map.entry("desiredPublishDate", "2027-01-15"),
                                Map.entry("status", "DRAFT")
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        return ((Number) JsonPath.read(res.getResponse().getContentAsString(), "$.id")).longValue();
    }

    /**
     * 초안 생성 → 시안 생성 → 첫 번째 시안 선택(720p) → 대기 파이프라인 워커 실행까지 일괄 수행해
     * {@code REVIEW_PENDING} 상태의 요청 ID를 반환한다.
     */
    private Long createQueuedAndRunToReviewPending(User actor, String title, int durationSec) throws Exception {
        Long reqId = createDraft(actor, title, durationSec);
        MvcResult propRes = mockMvc.perform(post("/api/v1/requests/" + reqId + "/proposals")
                        .header("Authorization", bearer(actor))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.ofEntries(
                                Map.entry("title", title),
                                Map.entry("dept", "컴퓨터공학과"),
                                Map.entry("purpose", "보안 회귀 테스트"),
                                Map.entry("durationSec", durationSec),
                                Map.entry("resolution", "720p"),
                                Map.entry("aspectRatio", "16:9"),
                                Map.entry("bgmPreset", "campus_bright"),
                                Map.entry("scriptMode", "AI"),
                                Map.entry("scriptText", ""),
                                Map.entry("selectedFacts", List.of("전액장학금")),
                                Map.entry("clarifyAnswers", Map.of("targetAudience", List.of("고3 수험생")))
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        String propId = JsonPath.read(propRes.getResponse().getContentAsString(), "$.proposals[0].id");
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/proposals/" + propId + "/select")
                        .header("Authorization", bearer(actor))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"resolution\":\"720p\"}"))
                .andExpect(status().isOk());
        drainQueue();
        return reqId;
    }

    /**
     * 큐에 쌓인 스텁 파이프라인 작업을 최대 10회까지 순차 실행해 테스트 상태를 안정화한다.
     * 무한 루프 방지를 위해 상한(10회)을 둔다.
     */
    private void drainQueue() {
        int processed = 0;
        while (processed < 10 && pipelineJobWorker.processNextQueuedJob()) {
            processed++;
        }
    }
}
