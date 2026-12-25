package kr.cnsu.shortsapi.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.ai.adapter.LiveScriptPlannerAdapter;
import kr.cnsu.shortsapi.ai.adapter.PromptChecklistSupport;
import kr.cnsu.shortsapi.ai.service.FfmpegVideoComposerService;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.request.dto.RecomposeMotionRequestDto;
import kr.cnsu.shortsapi.support.ApiTestSupport;
import kr.cnsu.shortsapi.user.entity.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

/**
 * v5.0 품질·차별화·UX 혁신 검증 테스트:
 * <ul>
 *   <li>5대 대본/프롬프트 버그 수정(1인 L-Cut 오판 차단, 24자 완결 문장 보존, 반말·조사 보정, 빈 콜론 대사 복원, 과잠·자기모순 가드)</li>
 *   <li>학과 추천 공식 DSLR API({@code /api/v1/campus-photos/recommended}) & 학과 DNA API({@code /api/v1/department-dna})</li>
 *   <li>V16 스튜디오 풀번들 프리셋 및 1클릭 학과 시리즈 복제({@code POST /api/v1/requests/{id}/clone-for-department})</li>
 *   <li>REQUESTER 셀프서비스($0 리마스터·AI QA + 본인 승인본 MP4 다운로드) & 통합 Recompose DTO 검증</li>
 * </ul>
 */
class V50KlingMoatAndUxTests extends ApiTestSupport {

    @Test
    @DisplayName("v5.0 1인 스토리 프리셋의 '선배와 함께' 문구로 2인 대화 오판 차단")
    void singlePersonPresetWithSeniorMentionIsNotMisclassifiedAsTwoPersonDialogue() {
        String purpose = "2. [3~8초 성장 액션 L-Cut] 따스한 도서관에서 선배와 함께 실전 기출 분석\n3. [8~14초] 열정관 2인1실 기숙사로 집중";
        String script = "스물둘, 내 첫 출근이 충남도청이라면? 1,200명 공직 선배의 노하우를 바로 옆에서 배워요!";
        assertThat(PromptChecklistSupport.isTwoPersonDialogue("", "", purpose, script)).isFalse();
        assertThat(PromptChecklistSupport.isTwoPersonDialogue("2인 대화형 (수험생 질문 ↔ 선배 답변)", "")).isTrue();
    }

    @Test
    @DisplayName("v5.0 24자 한국어 완결 문장 보존 + 반말·미완성 조사 자동 교정")
    void koreanNarrationPreservesCompleteEndingAndFixesBanmalAndDanglingParticles() {
        String fullEnding = "2027 수시, 충남도립대에서 공직의 꿈을 여세요!";
        assertThat(LiveScriptPlannerAdapter.clampKoreanNarration(fullEnding, 24))
                .isEqualTo(fullEnding);

        assertThat(LiveScriptPlannerAdapter.clampKoreanNarration("2027, 공직의 꿈을 향해 달려가!", 24))
                .isEqualTo("2027, 공직의 꿈을 향해 달려가요!");

        assertThat(LiveScriptPlannerAdapter.clampKoreanNarration("1,200명 선배들이 알려주는 공직의 꿈을", 24))
                .doesNotEndWith("을");
    }

    @Test
    @DisplayName("v5.0 영문 프롬프트 발화 보호·빈 콜론 복원·과잠 제거·인물 샷 자기모순 방지")
    void visualPromptSafetyFixesEmptyColonVarsityJacketAndPersonContradiction() throws Exception {
        String stripped = LiveScriptPlannerAdapter.stripForbiddenOnScreenText(
                "Medium shot, the senior answers warmly in Korean (warm tone): \"등록금 0원이에요!\" while nodding");
        assertThat(stripped).contains("\"등록금 0원이에요!\"");

        var method = LiveScriptPlannerAdapter.class.getDeclaredMethod(
                "enforceVisualPromptSafety",
                String.class, AspectRatioCode.class, boolean.class, boolean.class,
                String.class, String.class, String.class);
        method.setAccessible(true);

        // 1) 빈 콜론 자동 복원 + 과잠(college varsity jackets) 제거 검증
        String fixedSpeech = (String) method.invoke(
                null,
                "Medium shot, student answers warmly in Korean (warm tone): while nodding",
                AspectRatioCode.LANDSCAPE_16_9, true, true, "She", "bright Korean female voice", "등록금 0원이에요!");
        assertThat(fixedSpeech)
                .contains("\"등록금 0원이에요!\"")
                .doesNotContain("varsity jackets")
                .contains("unbranded casual outfits");

        // 2) NARRATOR L-Cut 인물 샷에 'no people in the foreground' 자기모순 부착 금지 검증
        String lcutShot = (String) method.invoke(
                null,
                "Close-up of a young Korean university student focused in a sunlit library",
                AspectRatioCode.LANDSCAPE_16_9, false, false, "She", "", "스물둘 첫 출근!");
        assertThat(lcutShot).doesNotContain("no people in the foreground");

        // 3) 순수 드론 캠퍼스 풍경 샷에는 'no people in the foreground' 유지
        String aerialShot = (String) method.invoke(
                null,
                "Cinematic aerial drone glide over sunlit red-brick Chungnam State University campus",
                AspectRatioCode.LANDSCAPE_16_9, false, false, "She", "", "충남도립대 캠퍼스!");
        assertThat(aerialShot).contains("no people in the foreground");
    }

    @Test
    @DisplayName("v5.0 EndingCardSpec 커스텀 오버라이드 및 통합 RecomposeMotionRequestDto 직렬화")
    void endingCardOverridesAndUnifiedRecomposeDto() {
        FfmpegVideoComposerService.EndingCardSpec base = FfmpegVideoComposerService.EndingCardSpec.forDepartment(
                "자치행정학과", List.of("공직 1,200명+", "등록금 0원"), "2026-12-31");
        FfmpegVideoComposerService.EndingCardSpec custom = base.withOverrides(Map.of(
                "headline", "자치행정학과 · 스물둘 첫 출근",
                "ctaLine", "수시 접수 041-635-6600"
        ));
        assertThat(custom.headline()).isEqualTo("자치행정학과 · 스물둘 첫 출근");
        assertThat(custom.ctaLine()).isEqualTo("수시 접수 041-635-6600");
        assertThat(custom.badgeLine()).isEqualTo(base.badgeLine());

        RecomposeMotionRequestDto legacy = new RecomposeMotionRequestDto(
                kr.cnsu.shortsapi.common.enums.TvcfTemplateCode.STUDIO_FRAME,
                Map.of("colorLook", "clean_campus"),
                kr.cnsu.shortsapi.common.enums.SubtitleStyleCode.CINEMA_GRADIENT,
                true, true, false, kr.cnsu.shortsapi.common.enums.BgmPresetCode.CAMPUS_BRIGHT);
        assertThat(legacy.cues()).isNull();
        assertThat(legacy.endingCard()).isNull();
    }

    @Test
    @DisplayName("v5.0 학과 추천 사진 API · 학과 DNA API · V16 풀번들 프리셋 · 1클릭 학과 시리즈 복제 · 본인 승인본 다운로드")
    void recommendedPhotosDnaPresetsSeriesCloneAndOwnerApprovedDownload() throws Exception {
        User requester = createUser(UserRole.REQUESTER);
        User reviewer = createUser(UserRole.REVIEWER);

        // 1) 학과 추천 공식 사진 API (인증 사용자 누구나 호출 가능)
        mockMvc.perform(get("/api/v1/campus-photos/recommended")
                        .param("deptName", "자치행정학과")
                        .param("limit", "4")
                        .header("Authorization", bearer(requester)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deptName").value("자치행정학과"))
                .andExpect(jsonPath("$.items").isArray());

        // 2) 학과 DNA API (14개 학과 별칭 정규화 포함)
        mockMvc.perform(get("/api/v1/department-dna")
                        .param("dept", "스마트팜학과")
                        .header("Authorization", bearer(requester)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deptName").value("스마트농생명학과"))
                .andExpect(jsonPath("$.teenHookKo").isNotEmpty())
                .andExpect(jsonPath("$.suggestedPurpose").isNotEmpty());

        // 3) V16 풀번들 프리셋 필드 확인
        mockMvc.perform(get("/api/v1/admin/scenario-presets")
                        .header("Authorization", bearer(requester)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.code=='contest-public-service-20s')].autoOfficialPhotos").value(org.hamcrest.Matchers.hasItem(true)))
                .andExpect(jsonPath("$[?(@.code=='contest-public-service-20s')].tvcfTemplate").value(org.hamcrest.Matchers.hasItem("studio_frame")))
                .andExpect(jsonPath("$[?(@.code=='contest-fire-hero-20s')].aspectRatio").value(org.hamcrest.Matchers.hasItem("9:16")));

        // 4) REQUESTER가 영상 생성 -> 승인 완료 후 본인 MP4 다운로드 + 다른 학과로 1클릭 시리즈 복제
        String createBody = """
                {
                  "title": "컴공 20초 공모전",
                  "dept": "컴퓨터공학과",
                  "purpose": "등록금 0원 3D 게임 실습 홍보",
                  "durationSec": 20,
                  "resolution": "720p",
                  "aspectRatio": "16:9",
                  "bgmPreset": "trendy_beat",
                  "scriptMode": "AI",
                  "subtitleStyle": "cinema_gradient",
                  "tvcfTemplate": "studio_frame",
                  "motionSpec": {"colorLook": "clean_campus", "upscaleTo1080p": true},
                  "showAiWatermark": true,
                  "desiredPublishDate": "2027-02-01",
                  "status": "DRAFT"
                }
                """;
        var created = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andReturn();
        Long reqId = ((Number) com.jayway.jsonpath.JsonPath.read(created.getResponse().getContentAsString(), "$.id")).longValue();

        // v1 검수 대기 세팅 -> REQUESTER 본인 $0 통합 리마스터 허용 (SoD 승인은 여전히 불가)
        jdbcTemplate.update("UPDATE content_requests SET status = 'REVIEW_PENDING', current_version = 1 WHERE id = ?", reqId);
        jdbcTemplate.update(
                "INSERT INTO video_versions (request_id, version, resolution, video_url, cues_json) "
                        + "VALUES (?, 1, '720p', '/api/v1/files/videos/demo_v5.mp4', '[{\"index\":1,\"startSec\":0,\"endSec\":5,\"sceneLabel\":\"1컷\",\"text\":\"원본 자막\"}]'::jsonb)",
                reqId);

        mockMvc.perform(post("/api/v1/requests/" + reqId + "/versions/1/recompose-motion")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "tvcfTemplate": "cinema_trailer",
                                  "subtitleStyle": "cinema_gradient",
                                  "motionSpec": {"colorLook": "warm_golden", "upscaleTo1080p": true},
                                  "endingCard": {"headline": "컴퓨터공학과 · 2027 수시"},
                                  "cues": [{"index": 1, "startSec": 0, "endSec": 5, "sceneLabel": "1컷", "text": "작성자가 직접 고친 자막!"}]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tvcfTemplate").value("cinema_trailer"))
                .andExpect(jsonPath("$.versions[0].cues[0].text").value("작성자가 직접 고친 자막!"));

        // 검수자 최종 승인 -> 승인 완료(PUBLISH_PENDING) 후 작성자 본인 MP4 다운로드 200 OK!
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/review")
                        .header("Authorization", bearer(reviewer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"APPROVED\",\"comment\":\"승인합니다\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/requests/" + reqId + "/versions/1/download")
                        .header("Authorization", bearer(requester)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.downloadUrl").isNotEmpty());

        // 5) 1클릭 학과 시리즈 복제 (컴퓨터공학과 -> 호텔조리제빵학과)
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/clone-for-department")
                        .header("Authorization", bearer(requester))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetDept\":\"호텔조리제빵학과\",\"autoSwapOfficialPhotos\":true,\"autoAdaptScript\":true}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.dept").value("호텔조리제빵학과"))
                .andExpect(jsonPath("$.tvcfTemplate").value("cinema_trailer"))
                .andExpect(jsonPath("$.status").value("DRAFT"));
    }
}
