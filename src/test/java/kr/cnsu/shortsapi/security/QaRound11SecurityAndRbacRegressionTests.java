package kr.cnsu.shortsapi.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.ai.adapter.KlingNativeAudioAdapter;
import kr.cnsu.shortsapi.ai.adapter.PromptChecklistSupport;
import kr.cnsu.shortsapi.ai.worker.PipelineJobWorker;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.storage.service.LocalFileStorageService;
import kr.cnsu.shortsapi.storage.service.MediaUrlSigner;
import kr.cnsu.shortsapi.support.ApiTestSupport;
import kr.cnsu.shortsapi.user.entity.User;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;

/**
 * QA Round 11 (v2.15.2) P0~P3 보안·RBAC·워크플로 회귀 검증 통합 테스트.
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>미디어 서명 및 파일 제공: {@code MediaUrlSigner}, {@code LocalFileStorageService}, {@code /api/v1/files/**}</li>
 *   <li>권한·정책·요청·검수·배포 API: {@code /api/v1/admin/policy}, {@code /api/v1/requests/**}, {@code /api/v1/publications/**}</li>
 *   <li>업로드 동의 및 감사 로그: {@code /api/v1/uploads/presign}, {@code audit_logs} 테이블</li>
 *   <li>AI 프롬프트·음성 정책: {@code PromptChecklistSupport}, {@code KlingNativeAudioAdapter}, {@code PipelineJobWorker}</li>
 * </ul>
 *
 * <p>검증 항목:
 * <ul>
 *   <li>P0-1: HMAC 미디어 서명 오라클 및 {@code *-raw.mp4} 무워터마크 원본 파일 노출 차단</li>
 *   <li>P1-1: {@code REQUESTER.reviewVideo=true} 시도 시 타인 요청 IDOR 및 자가 승인 차단 / {@code REVIEWER.reviewVideo=false} 초안 열람 차단</li>
 *   <li>P1-2: {@code REVIEWER.createRequest=true} 비관리자의 보호 상태 요청 {@code bulkDelete} 상태 가드 강제</li>
 *   <li>P1-4 / P3-3: 10슬롯 기본 프리셋 음성 판별 단일화 및 {@code ko_female_anchor} 보이스 매핑 정합성</li>
 *   <li>P2-4: {@code /uploads/presign} 초상권 동의 서버 강제 및 {@code audit_logs} 감사 기록</li>
 *   <li>P2-5: {@code POST /api/v1/publications/{id}/unpublish} 게시 철회 및 공개 뷰어 즉시 404 전환</li>
 * </ul>
 */
class QaRound11SecurityAndRbacRegressionTests extends ApiTestSupport {

    @Autowired
    private MediaUrlSigner mediaUrlSigner;

    @Autowired
    private LocalFileStorageService storageService;

    @Autowired
    private PipelineJobWorker pipelineJobWorker;

    @Autowired
    private ObjectMapper objectMapper;

    // ==========================================================================
    // 1. P0-1: HMAC 미디어 서명 오라클 및 무워터마크 원본(-raw.mp4) 차단
    // ==========================================================================

    /**
     * 방어 대상 공격: 외부 URL이나 다른 카테고리({@code videos})·무워터마크 원본({@code *-raw.mp4}) 경로를
     * 요청 사진 URL로 주입해 서버가 유효한 HMAC 서명을 대신 발급하게 만드는 서명 오라클 공격 및 원본 영상 직접 탈취.
     * 단위 서명기 거부, 디스크 실존 {@code *-raw.mp4} GET/HEAD 404 차단, 요청 생성 400 차단을 함께 검증한다.
     */
    @Test
    void p0_1_mediaUrlSignerAndControllerBlockExternalSigningOracleAndRawMasterFiles() throws Exception {
        User requester = createUser(UserRole.REQUESTER);

        // 1) MediaUrlSigner 단위 방어: 외부 URL 오라클 / 카테고리 불일치 / -raw.mp4 원천 차단
        String oracleUrl = "https://attacker.invalid/api/v1/files/videos/20261212130428_abc1234567890def-raw.mp4";
        assertThat(mediaUrlSigner.signUrl(oracleUrl, MediaUrlSigner.PORTAL_TTL_SECONDS))
                .isEqualTo(oracleUrl)
                .doesNotContain("sig=");
        assertThat(mediaUrlSigner.signUrl("/api/v1/files/videos/sample-raw.mp4", "videos", 600))
                .doesNotContain("sig=");
        assertThat(mediaUrlSigner.signUrl("/api/v1/files/videos/sample.mp4", "photos", 600))
                .doesNotContain("sig=");
        assertThat(mediaUrlSigner.signUrl("/api/v1/files/photos/sample.jpg", "photos", 600))
                .contains("?exp=")
                .contains("&sig=");
        assertThat(mediaUrlSigner.verify("videos", "sample-raw.mp4", Long.MAX_VALUE, "anything"))
                .isFalse();

        // 2) 물리 *-raw.mp4 파일이 디스크에 존재하더라도 GET/HEAD 즉시 404 차단
        String rawName = "20261212999999_0011223344556677-raw.mp4";
        Path rawPath = storageService.rootDirectory().resolve("videos").resolve(rawName);
        Files.createDirectories(rawPath.getParent());
        Files.write(rawPath, new byte[]{0x00, 0x00, 0x00, 0x18, 'f', 't', 'y', 'p'});
        try {
            mockMvc.perform(head("/api/v1/files/videos/" + rawName))
                    .andExpect(status().isNotFound());
            mockMvc.perform(get("/api/v1/files/videos/" + rawName)
                            .param("exp", "9999999999")
                            .param("sig", "forged"))
                    .andExpect(status().isNotFound());
        } finally {
            Files.deleteIfExists(rawPath);
        }

        // 3) POST /api/v1/requests photos[].imageUrl 오라클 주입 시 400 즉시 차단
        Map<String, Object> oracleBody = Map.ofEntries(
                Map.entry("title", "P0-1 오라클 차단 검증"),
                Map.entry("dept", "입학홍보처"),
                Map.entry("purpose", "보안 회귀 테스트"),
                Map.entry("durationSec", 15),
                Map.entry("resolution", "720p"),
                Map.entry("aspectRatio", "16:9"),
                Map.entry("bgmPreset", "campus_bright"),
                Map.entry("scriptMode", "AI"),
                Map.entry("scriptText", ""),
                Map.entry("ttsVoice", "ko_female_bright"),
                Map.entry("subtitleStyle", "clean_white"),
                Map.entry("showAiWatermark", true),
                Map.entry("desiredPublishDate", "2026-12-30"),
                Map.entry("status", "DRAFT"),
                Map.entry("photos", List.of(
                        Map.of("id", "p1", "name", "oracle.jpg", "imageUrl", oracleUrl)
                ))
        );
        mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(oracleBody)))
                .andExpect(status().isBadRequest());

        Map<String, Object> videoCatBody = Map.ofEntries(
                Map.entry("title", "P0-1 videos 카테고리 주입 차단 검증"),
                Map.entry("dept", "입학홍보처"),
                Map.entry("purpose", "보안 회귀 테스트"),
                Map.entry("durationSec", 15),
                Map.entry("resolution", "720p"),
                Map.entry("aspectRatio", "16:9"),
                Map.entry("bgmPreset", "campus_bright"),
                Map.entry("scriptMode", "AI"),
                Map.entry("scriptText", ""),
                Map.entry("ttsVoice", "ko_female_bright"),
                Map.entry("subtitleStyle", "clean_white"),
                Map.entry("showAiWatermark", true),
                Map.entry("desiredPublishDate", "2026-12-30"),
                Map.entry("status", "DRAFT"),
                Map.entry("photos", List.of(
                        Map.of("id", "p2", "name", "video-cat.jpg", "imageUrl", "/api/v1/files/videos/secret.mp4")
                ))
        );
        mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(videoCatBody)))
                .andExpect(status().isBadRequest());
    }

    // ==========================================================================
    // 2. P1-1 / P1-2: 역할 권한 매트릭스 · IDOR · 자가 승인 · 비관리자 보호 삭제 차단
    // ==========================================================================

    /**
     * 방어 대상 공격: 정책 매트릭스가 완화된 상황에서도 (a) 요청자가 타인 요청을 수정·승인·재생성하는 IDOR,
     * (b) 요청자/검수자가 본인이 생성한 영상을 스스로 승인하는 자가 승인(직무 분리 위반),
     * (c) 검수 권한이 회수된 검수자의 타인 비공개 초안 열람,
     * (d) 비관리자가 {@code REVIEW_PENDING} 상태의 보호된 요청을 일괄 삭제하는 행위를 모두 차단하는지 검증한다.
     */
    @Test
    void p1_1_and_p1_2_rolePermissionMatrixBlocksCrossUserIdorSelfApprovalAndNonAdminProtectedDelete() throws Exception {
        User admin = createUser(UserRole.ADMIN);
        User requester = createUser(UserRole.REQUESTER);
        User reviewer = createUser(UserRole.REVIEWER);

        // 정책 변경: REQUESTER.reviewVideo=true, REVIEWER.createRequest=true, REVIEWER.reviewVideo=false
        String policyPayload = """
                {
                  "costLimitUsd": 15.0,
                  "monthlyBudgetUsd": 200.0,
                  "aiWatermarkEnabled": true,
                  "enforceAiWatermark": true,
                  "aiWatermarkText": "본 영상은 AI로 제작되었습니다.",
                  "rolePermissions": {
                    "REQUESTER": {"createRequest": true, "downloadMp4": false, "manageTriggers": false, "retryFailed": false, "reviewVideo": true, "publishVideo": false, "manageSettings": false},
                    "REVIEWER": {"createRequest": true, "downloadMp4": false, "manageTriggers": false, "retryFailed": false, "reviewVideo": false, "publishVideo": false, "manageSettings": false},
                    "ADMIN": {"createRequest": true, "downloadMp4": true, "manageTriggers": true, "retryFailed": true, "reviewVideo": true, "publishVideo": true, "manageSettings": true}
                  }
                }
                """;
        mockMvc.perform(put("/api/v1/admin/policy")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(policyPayload))
                .andExpect(status().isOk());

        // 관리자 소유의 REVIEW_PENDING 요청 생성 + 파이프라인 완료
        Long adminReqId = createQueuedAndRunToReviewPending(admin, "관리자 소유 검수대기 영상");
        // 요청자 본인의 REVIEW_PENDING 요청 생성 + 파이프라인 완료
        Long requesterReqId = createQueuedAndRunToReviewPending(requester, "요청자 본인 검수대기 영상");
        // 검수자(createRequest=true) 본인의 REVIEW_PENDING 요청 생성 + 파이프라인 완료
        Long reviewerReqId = createQueuedAndRunToReviewPending(reviewer, "검수자 본인 검수대기 영상");
        // 요청자 비공개 DRAFT
        Long requesterDraftId = createDraft(requester, "요청자 비공개 초안");

        // P1-1(a): REQUESTER.reviewVideo=true여도 타인(admin) 요청 자막수정·승인·부분재생성 모두 403 차단
        mockMvc.perform(patch("/api/v1/requests/" + adminReqId + "/versions/1/subtitles")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"cues":[{"index":1,"startSec":0,"endSec":5,"sceneLabel":"1컷","text":"변조 시도"}]}
                                """))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/v1/requests/" + adminReqId + "/review")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"decision":"APPROVED","comment":"무단 승인 시도"}
                                """))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/v1/requests/" + adminReqId + "/regenerate")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"target":"SUBTITLE","comment":"무단 재생성"}
                                """))
                .andExpect(status().isForbidden());

        // P1-1(b): v2.33 REQUESTER.reviewVideo는 서버에서 항상 false 정규화되어 403 차단되며,
        //          REVIEWER.reviewVideo=true + createRequest=true일 때 본인 요청 자가 승인은 403 SELF_APPROVAL_FORBIDDEN 차단
        mockMvc.perform(post("/api/v1/requests/" + requesterReqId + "/review")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"decision":"APPROVED","comment":"권한 없는 요청자 셀프 승인 시도"}
                                """))
                .andExpect(status().isForbidden());

        String reviewerSelfPolicy = """
                {
                  "costLimitUsd": 15.0,
                  "monthlyBudgetUsd": 200.0,
                  "aiWatermarkEnabled": true,
                  "enforceAiWatermark": true,
                  "aiWatermarkText": "본 영상은 AI로 제작되었습니다.",
                  "rolePermissions": {
                    "REQUESTER": {"createRequest": true, "downloadMp4": false, "manageTriggers": false, "retryFailed": false, "reviewVideo": false, "publishVideo": false, "manageSettings": false},
                    "REVIEWER": {"createRequest": true, "downloadMp4": false, "manageTriggers": false, "retryFailed": false, "reviewVideo": true, "publishVideo": false, "manageSettings": false},
                    "ADMIN": {"createRequest": true, "downloadMp4": true, "manageTriggers": true, "retryFailed": true, "reviewVideo": true, "publishVideo": true, "manageSettings": true}
                  }
                }
                """;
        mockMvc.perform(put("/api/v1/admin/policy")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(reviewerSelfPolicy))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/requests/" + reviewerReqId + "/review")
                        .header("Authorization", bearer(reviewer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"decision":"APPROVED","comment":"검수자 본인 요청 자가 승인 시도"}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SELF_APPROVAL_FORBIDDEN"));

        // 이후 P1-1(c) 테스트를 위해 REVIEWER.reviewVideo=false 상태 복원
        mockMvc.perform(put("/api/v1/admin/policy")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(policyPayload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rolePermissions.REQUESTER.reviewVideo").value(false));

        // P1-1(c): REVIEWER.reviewVideo=false이면 타인 비공개 DRAFT 열람 403 차단
        mockMvc.perform(get("/api/v1/requests/" + requesterDraftId)
                        .header("Authorization", bearer(reviewer)))
                .andExpect(status().isForbidden());

        // P1-2: REVIEWER.createRequest=true여도 비관리자는 REVIEW_PENDING 상태 삭제 409 REQUEST_NOT_DELETABLE 차단
        mockMvc.perform(delete("/api/v1/requests/bulk")
                        .header("Authorization", bearer(reviewer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ids\":[" + reviewerReqId + "]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REQUEST_NOT_DELETABLE"));
    }

    // ==========================================================================
    // 3. P1-4 / P3-3: 프리셋 음성 판별 단일화 및 아나운서 보이스 매핑 검증
    // ==========================================================================

    /**
     * 방어 대상 결함: "1컷 전경 무음" 문구가 포함된 기본 화자 프리셋을 무음 전용으로 오판해 대사가 누락되는 버그와,
     * 신규 음성 프로필({@code ko_female_anchor})의 한국어 설명 및 영문 Kling 디렉티브 매핑 누락을 방지한다.
     */
    @Test
    void p1_4_and_p3_3_talkingVoicePresetAndAnchorVoiceMappingWorkConsistently() {
        // 1순위 기본 프리셋("1컷 전경 무음 + 본론 주인공 직접 말하기")은 반드시 true
        assertThat(PromptChecklistSupport.isTalkingVoicePreference(
                "1컷 전경 무음 + 본론 주인공 직접 말하기 (밝고 경쾌한 톤)",
                "대학생(여) · 캐주얼 사복/과잠",
                false
        )).isTrue();
        // 무음/자막 중심 프리셋은 반드시 false
        assertThat(PromptChecklistSupport.isTalkingVoicePreference(
                "대사 최소화 · 캠퍼스 분위기 및 자막 중심",
                "대학생(여) · 캐주얼 사복/과잠",
                true
        )).isFalse();
        assertThat(PromptChecklistSupport.isTalkingVoicePreference(
                "무음 BGM만",
                "대학생(여)",
                true
        )).isFalse();
        assertThat(PromptChecklistSupport.isTalkingVoicePreference(
                "주인공 직접 말하기",
                "인물 없이 캠퍼스·실습 장비 중심",
                true
        )).isFalse();

        // P3-3: ko_female_anchor 매핑
        assertThat(KlingNativeAudioAdapter.describeVoiceProfile("ko_female_anchor"))
                .contains("아나운서");
        assertThat(KlingNativeAudioAdapter.toEnglishVoiceDirective("ko_female_anchor"))
                .contains("anchor");
    }

    // ==========================================================================
    // 4. P2-4: 사진 업로드 Presign 초상권 동의 강제 및 감사 로그 기록
    // ==========================================================================

    /**
     * 방어 대상 결함: 프론트엔드 체크박스를 우회해 직접 {@code POST /api/v1/uploads/presign}을 호출할 때
     * 초상권 동의({@code portraitConsentConfirmed=true}) 없이 사진 업로드 URL이 발급되는 법적·개인정보 리스크를 차단하고,
     * 동의 확인 시 {@code audit_logs}에 증적 행위가 기록되는지 검증한다.
     */
    @Test
    void p2_4_presignEnforcesPortraitConsentAndRecordsAuditLog() throws Exception {
        User requester = createUser(UserRole.REQUESTER);

        // 동의 미전송(null) -> 400
        mockMvc.perform(post("/api/v1/uploads/presign")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fileName":"student.jpg","contentType":"image/jpeg","sizeBytes":1024}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PORTRAIT_CONSENT_REQUIRED"));

        // 동의 false -> 400
        mockMvc.perform(post("/api/v1/uploads/presign")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fileName":"student.jpg","contentType":"image/jpeg","sizeBytes":1024,"portraitConsentConfirmed":false}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PORTRAIT_CONSENT_REQUIRED"));

        // 동의 true -> 200 + 감사 로그 기록
        mockMvc.perform(post("/api/v1/uploads/presign")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fileName":"student.jpg","contentType":"image/jpeg","sizeBytes":1024,"portraitConsentConfirmed":true}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.publicUrl").isString());

        Integer auditCnt = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_logs WHERE actor_id = ? AND action = '사진 업로드 동의 확인'",
                Integer.class,
                requester.getId()
        );
        assertThat(auditCnt).isGreaterThanOrEqualTo(1);
    }

    // ==========================================================================
    // 5. P2-5: 게시 철회(Unpublish) 상태 전이 및 공개 뷰어 즉시 차단
    // ==========================================================================

    /**
     * 방어 대상 결함: 게시 완료({@code PUBLISHED}) 영상을 내린 뒤에도 공개 뷰어 URL에 영상이 계속 노출되거나
     * 요청 상태가 재배포 가능한 {@code PUBLISH_PENDING}으로 복귀하지 않는 상태 불일치를 방지한다.
     */
    @Test
    void p2_5_unpublishTransitionsPublishedToCanceledAndHidesPublicViewer() throws Exception {
        User admin = createUser(UserRole.ADMIN);
        Long reqId = createQueuedAndRunToReviewPending(admin, "P2-5 게시 내리기 검증 영상");

        // 관리자 승인 -> PUBLISH_PENDING
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/review")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"decision":"APPROVED","comment":"배포 승인"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PUBLISH_PENDING"));

        // 즉시 배포 -> PUBLISHED
        MvcResult pubRes = mockMvc.perform(post("/api/v1/publications")
                        .header("Authorization", bearer(admin))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestId\":" + reqId + ",\"mode\":\"IMMEDIATE\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PUBLISHED"))
                .andReturn();
        Number pubIdNum = JsonPath.read(pubRes.getResponse().getContentAsString(), "$.id");
        long pubId = pubIdNum.longValue();

        // 공개 뷰어 200 확인
        mockMvc.perform(get("/api/v1/public/publications/" + reqId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.requestId").value(reqId));

        // 게시 내리기 -> 200 CANCELED, 요청 상태 PUBLISH_PENDING 복귀, 공개 뷰어 즉시 404
        mockMvc.perform(post("/api/v1/publications/" + pubId + "/unpublish")
                        .header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELED"));

        mockMvc.perform(get("/api/v1/requests/" + reqId)
                        .header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PUBLISH_PENDING"));

        mockMvc.perform(get("/api/v1/public/publications/" + reqId))
                .andExpect(status().isNotFound());
    }

    // ==========================================================================
    // 6. 테스트 픽스처 생성 헬퍼
    // ==========================================================================

    /**
     * 지정한 사용자 소유의 비공개 {@code DRAFT} 제작 요청을 생성하고 생성된 요청 ID를 반환한다.
     */
    private Long createDraft(User actor, String title) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(actor))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.ofEntries(
                                Map.entry("title", title),
                                Map.entry("dept", "입학홍보처"),
                                Map.entry("purpose", "회귀 검증"),
                                Map.entry("durationSec", 15),
                                Map.entry("resolution", "720p"),
                                Map.entry("aspectRatio", "16:9"),
                                Map.entry("bgmPreset", "campus_bright"),
                                Map.entry("scriptMode", "AI"),
                                Map.entry("scriptText", ""),
                                Map.entry("ttsVoice", "ko_female_bright"),
                                Map.entry("subtitleStyle", "clean_white"),
                                Map.entry("showAiWatermark", true),
                                Map.entry("desiredPublishDate", "2026-12-30"),
                                Map.entry("status", "DRAFT")
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        return ((Number) JsonPath.read(res.getResponse().getContentAsString(), "$.id")).longValue();
    }

    /**
     * 지정한 사용자 소유의 {@code QUEUED} 요청을 생성한 뒤 스텁 파이프라인 워커를 1회 실행해
     * {@code REVIEW_PENDING} 상태(v1 영상 생성 완료)까지 전이시킨 요청 ID를 반환한다.
     */
    private Long createQueuedAndRunToReviewPending(User actor, String title) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(actor))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.ofEntries(
                                Map.entry("title", title),
                                Map.entry("dept", "컴퓨터공학과"),
                                Map.entry("purpose", "QA11 회귀 검증"),
                                Map.entry("durationSec", 15),
                                Map.entry("resolution", "720p"),
                                Map.entry("aspectRatio", "16:9"),
                                Map.entry("bgmPreset", "campus_bright"),
                                Map.entry("scriptMode", "AI"),
                                Map.entry("scriptText", ""),
                                Map.entry("ttsVoice", "ko_female_bright"),
                                Map.entry("subtitleStyle", "clean_white"),
                                Map.entry("showAiWatermark", true),
                                Map.entry("desiredPublishDate", "2026-12-30"),
                                Map.entry("status", "QUEUED")
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        Long reqId = ((Number) JsonPath.read(res.getResponse().getContentAsString(), "$.id")).longValue();
        assertThat(pipelineJobWorker.processNextQueuedJob()).isTrue();
        return reqId;
    }
}
