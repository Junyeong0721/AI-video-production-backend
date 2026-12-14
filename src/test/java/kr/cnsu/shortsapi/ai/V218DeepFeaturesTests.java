package kr.cnsu.shortsapi.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.ai.adapter.PromptChecklistSupport;
import kr.cnsu.shortsapi.ai.adapter.ScriptPlannerAdapter;
import kr.cnsu.shortsapi.ai.adapter.StubScriptPlannerAdapter;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.ai.service.FfmpegVideoComposerService;
import kr.cnsu.shortsapi.ai.service.SubtitleSrtService;
import kr.cnsu.shortsapi.ai.service.SubtitleTimingAlignerService;
import kr.cnsu.shortsapi.ai.worker.PipelineJobWorker;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.common.enums.ScriptMode;
import kr.cnsu.shortsapi.common.enums.SubtitleStyleCode;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import kr.cnsu.shortsapi.request.dto.SubtitleCueDto;
import kr.cnsu.shortsapi.support.ApiTestSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;

/**
 * v2.18 심층 연구·구현 회귀 테스트:
 * 1) 역할 검증 사진 매핑 + 연속 중복 방지 + 강의실 줌인 + 1인 독백 / 2인 대화 / 반전 스토리 분기
 * 2) 자막 없음(SubtitleStyleCode.NONE) 무마이그레이션(V1~V7 유지) 영속화 및 FFmpeg 필터 생략
 * 3) 소수 초(double) SRT 밀리초 포맷 + FFmpeg silencedetect / whisper JSON 자막 싱크 자동 정렬
 * 4) 1차→2차 텍스트 수정 지시(revisionPrompt) FULL 연속 잡 등록 및 주인공 외형 유지 메타 보존
 */
class V218DeepFeaturesTests extends ApiTestSupport {

    @Autowired
    private FfmpegVideoComposerService composerService;

    @Autowired
    private SubtitleSrtService subtitleSrtService;

    @Autowired
    private SubtitleTimingAlignerService timingAlignerService;

    @Autowired
    private PipelineJobWorker pipelineJobWorker;

    @Autowired
    private ObjectMapper json;

    private static List<ScriptPlannerAdapter.PhotoContext> officialFourPhotos() {
        return List.of(
                new ScriptPlannerAdapter.PhotoContext("ph-summer", "충남도립대 본관·학생회관 (여름 항공).jpg",
                        "CAMPUS_AERIAL", "담쟁이 붉은 벽돌 본관 여름 캠퍼스 항공 전경", "/samples/campus/cnsu-campus-summer.jpg"),
                new ScriptPlannerAdapter.PhotoContext("ph-spring", "충남도립대 전체 캠퍼스 (봄 항공).jpg",
                        "CAMPUS_AERIAL", "벚꽃 핀 교정, 기숙사, 운동장 봄 전체 항공 전경", "/samples/campus/cnsu-campus-spring.jpg"),
                new ScriptPlannerAdapter.PhotoContext("ph-game", "컴퓨터·게임 3D 실습실.jpg",
                        "CLASSROOM_LAB", "대형 모니터 게임 디자인 3D 모델링 실습 현장", "/samples/campus/cnsu-game-lab.jpg"),
                new ScriptPlannerAdapter.PhotoContext("ph-iot", "예지관 2211호 IoT·아두이노 실습실.jpg",
                        "CLASSROOM_LAB", "예지관 2211호 IoT 아두이노 기초 실습 특강 현장", "/samples/campus/cnsu-iot-lab.jpg")
        );
    }

    @Test
    void smartPhotoMappingFixesCut3AndCut6ErrorsAndPreventsConsecutiveLabDuplicates() {
        var photos = officialFourPhotos();

        // 1컷: LLM이 잘못된 실내 사진을 줘도 여름 캠퍼스 항공으로 교정
        String cut1 = PromptChecklistSupport.resolveBestPhotoIdForCut(
                1, 6, "캠퍼스 드론 오프닝", "충남도립대학교, 새로운 시작입니다.", "Korean university campus aerial",
                "ph-iot", null, photos);
        assertThat(cut1).isEqualTo("ph-summer");

        // 3컷: 3D 게임 실습실 키워드 → 영문 프롬프트에 'campus'가 있어도 봄 항공이 아니라 3D 게임 실습실 선택
        String cut3 = PromptChecklistSupport.resolveBestPhotoIdForCut(
                3, 6, "3D 게임 실습", "최신 3D 게임 실습실에서 직접 만들어요!",
                "Modern lab in Korean university campus, 3D modeling screen",
                "ph-spring", "ph-summer", photos);
        assertThat(cut3).isEqualTo("ph-game");

        // 4컷: IoT·아두이노 실습실 → 직전 3컷(ph-game)과 겹치지 않고 ph-iot 선택
        String cut4 = PromptChecklistSupport.resolveBestPhotoIdForCut(
                4, 6, "예지관 IoT 실습", "예지관 아두이노 실습실 체험해요!",
                "Hands-on IoT Arduino lab in Korean university campus",
                "ph-game", cut3, photos);
        assertThat(cut4).isEqualTo("ph-iot");

        // 6컷(엔딩): LLM이 5컷에 이어 ph-iot를 중복 지정해도 봄 캠퍼스 항공 엔딩으로 교정
        String cut6 = PromptChecklistSupport.resolveBestPhotoIdForCut(
                6, 6, "봄 캠퍼스 엔딩", "2027 수시, 충남도립대 지원해요!",
                "Hopeful spring campus ending",
                "ph-iot", "ph-iot", photos);
        assertThat(cut6).isEqualTo("ph-spring");
    }

    @Test
    void stubPlannerSupportsTwistScenarioTwoPersonDialogueAndClassroomZoomIn() {
        var planner = new StubScriptPlannerAdapter();
        var res = planner.generateProposals(new ScriptPlannerAdapter.ProposalCommand(
                101L,
                "등록금 0원의 반전 스토리 — 2인 대화형",
                "컴퓨터공학과",
                "초반 호기심·긴장감 도입 후 전액장학금과 실습실로 반전",
                30,
                VideoResolution.P720,
                AspectRatioCode.LANDSCAPE_16_9,
                BgmPresetCode.CAMPUS_BRIGHT,
                ScriptMode.AI,
                "",
                List.of("전국 최초 전액장학금"),
                Map.of(
                        PromptChecklistSupport.SLOT_VOICE_DIALOGUE, List.of("2인 대화 · 수험생 질문 ↔ 선배 친근한 안내 톤"),
                        PromptChecklistSupport.SLOT_CHARACTERS_OUTFIT, List.of("수험생+선배 2인 대화 · 캐주얼 사복/과잠")
                ),
                "kling-native",
                officialFourPhotos()
        ));

        assertThat(res.proposals()).hasSize(3);
        var propB = res.proposals().get(1);
        assertThat(propB.name()).contains("반전 스토리");
        assertThat(propB.tone()).contains("2인 대화");
        assertThat(propB.scenes()).hasSize(6);
        assertThat(propB.scenes().get(0).photoId()).isEqualTo("ph-summer");
        assertThat(propB.scenes().get(5).photoId()).isEqualTo("ph-spring");
        // 2인 대화 화자 분리·무음 규칙 및 강의실 줌인 연출 포함 확인
        assertThat(propB.scenes().get(2).visualPromptEn())
                .contains("remains silent")
                .contains("push-in zoom");
    }

    @Test
    void subtitleNoneOmitsSrtFilterButKeepsAiWatermarkAndFloatSrtFormatsMilliseconds() {
        List<String> noSubCmd = composerService.buildSubtitleOnlyRecomposeCommand(
                Path.of("raw.mp4"), null, SubtitleStyleCode.NONE, true,
                "본 영상은 AI 기술을 활용하여 제작되었습니다", Path.of("wm.txt"), Path.of("out.mp4"));
        String vf = noSubCmd.get(noSubCmd.indexOf("-vf") + 1);
        assertThat(vf).doesNotContain("subtitles=").contains("drawtext=");

        List<String> cleanCopyCmd = composerService.buildSubtitleOnlyRecomposeCommand(
                Path.of("raw.mp4"), null, SubtitleStyleCode.NONE, false, "", null, Path.of("out.mp4"));
        assertThat(cleanCopyCmd).contains("-c:v", "copy").doesNotContain("-vf");

        String srt = subtitleSrtService.renderSrt(List.of(
                new SubtitleCueDto(1, 2.1, 4.9, "1컷", "충남도립대학교, 새로운 시작입니다."),
                new SubtitleCueDto(2, 5.7, 8.3, "2컷", "진로와 등록금 고민 많았어요.")
        ));
        assertThat(srt).contains("00:00:02,100 --> 00:00:04,900");
        assertThat(srt).contains("00:00:05,700 --> 00:00:08,300");
    }

    @Test
    void timingAlignerParsesSilenceAndWhisperJsonAndSnapsCuesWithoutOverlap() {
        // 실제 Request #820 Kling 4.0 30초 음성에서 측정된 silencedetect 로그 샘플
        String realLikeStderr = """
                [Parsed_silencedetect_3] silence_start: 0
                [Parsed_silencedetect_3] silence_end: 2.085 | silence_duration: 2.085
                [Parsed_silencedetect_3] silence_start: 4.935
                [Parsed_silencedetect_3] silence_end: 5.759 | silence_duration: 0.824
                [Parsed_silencedetect_3] silence_start: 8.275
                [Parsed_silencedetect_3] silence_end: 11.276 | silence_duration: 3.001
                [Parsed_silencedetect_3] silence_start: 13.946
                [Parsed_silencedetect_3] silence_end: 16.024 | silence_duration: 2.078
                [Parsed_silencedetect_3] silence_start: 19.065
                [Parsed_silencedetect_3] silence_end: 20.129 | silence_duration: 1.064
                [Parsed_silencedetect_3] silence_start: 22.732
                [Parsed_silencedetect_3] silence_end: 24.574 | silence_duration: 1.842
                [Parsed_silencedetect_3] silence_start: 29.747
                [Parsed_silencedetect_3] silence_end: 30.023 | silence_duration: 0.276
                """;
        var islands = invokeParseSilence(realLikeStderr, 30.04);
        assertThat(islands).hasSizeGreaterThanOrEqualTo(5);

        List<SubtitleCueDto> planned = List.of(
                new SubtitleCueDto(1, 0, 5, "1컷", "충남도립대학교, 새로운 시작입니다."),
                new SubtitleCueDto(2, 5, 10, "2컷", "진로와 등록금 때문에 고민했어요."),
                new SubtitleCueDto(3, 10, 15, "3컷", "캠퍼스 투어로 마음 편안해졌어요."),
                new SubtitleCueDto(4, 15, 20, "4컷", "실습실에서 직접 미래를 경험했어요."),
                new SubtitleCueDto(5, 20, 25, "5컷", "전액장학금과 신축 기숙사로 안심!"),
                new SubtitleCueDto(6, 25, 30, "6컷", "2027 수시, 지금 지원하세요!")
        );
        var aligned = invokeSnap(planned, islands, 30.04);
        assertThat(aligned).hasSize(6);
        // 1컷은 실제 발화 시작(2.085s) 근처인 ~2.0초로 스냅되어야 함 (0.0초 고정 해소)
        assertThat(aligned.get(0).startSec()).isBetween(1.8, 2.2);
        // 모든 컷이 비겹침·단조 증가·원본 한글 대본 100% 보존 확인
        for (int i = 0; i < aligned.size(); i++) {
            assertThat(aligned.get(i).text()).isEqualTo(planned.get(i).text());
            assertThat(aligned.get(i).endSec()).isGreaterThan(aligned.get(i).startSec());
            if (i > 0) {
                assertThat(aligned.get(i).startSec()).isGreaterThanOrEqualTo(aligned.get(i - 1).endSec());
            }
        }

        // FFmpeg 9.1 whisper.cpp JSON 포맷 파싱 검증 (ms 및 sec 모두 지원)
        var whisperParsed = timingAlignerService.parseWhisperJsonSegments("""
                {"start": 2100, "end": 4900, "text": "충남도립대학교 새로운 시작입니다"}
                {"start": 5800, "end": 8300, "text": "진로와 등록금 고민이 많았어요"}
                """);
        assertThat(whisperParsed).hasSize(2);
        assertThat(whisperParsed.get(0).startSec()).isCloseTo(2.1, org.assertj.core.data.Offset.offset(0.01));
    }

    @Test
    void apiSupportsSubtitleNoneZeroMigrationToggleAndIterativeV2ContinuousRevision() throws Exception {
        var admin = createUser(UserRole.ADMIN);
        String adminAuth = bearer(admin);

        // 1) subtitleStyle="none"으로 요청 생성 → V1 CHECK 제약 통과 + 응답은 "none" + clarifyAnswers 내부키 비노출
        String createBody = """
                {
                  "title": "v2.18 자막없음 및 2차 반복수정 검증",
                  "dept": "컴퓨터공학과",
                  "purpose": "반전 스토리형 30초 홍보영상",
                  "durationSec": 30,
                  "resolution": "720p",
                  "aspectRatio": "16:9",
                  "bgmPreset": "campus_bright",
                  "scriptMode": "AI",
                  "scriptText": "",
                  "ttsVoice": "ko_female_bright",
                  "subtitleStyle": "none",
                  "showAiWatermark": true,
                  "desiredPublishDate": "2027-02-15",
                  "status": "DRAFT",
                  "clarifyAnswers": { "keyStrengths": ["등록금 0원 (전액장학금)"] },
                  "selectedFacts": ["전액장학금"]
                }
                """;
        MvcResult createRes = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.subtitleStyle").value("none"))
                .andExpect(jsonPath("$.clarifyAnswers._subtitleMode").doesNotExist())
                .andReturn();
        long reqId = json.readTree(createRes.getResponse().getContentAsString()).path("id").asLong();

        // 2) 시안 생성 → 확정 → v1 파이프라인 완료
        MvcResult propRes = mockMvc.perform(post("/api/v1/requests/" + reqId + "/proposals")
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "v2.18 자막없음 및 2차 반복수정 검증",
                                  "dept": "컴퓨터공학과",
                                  "purpose": "반전 스토리형 30초 홍보영상",
                                  "durationSec": 30,
                                  "resolution": "720p",
                                  "aspectRatio": "16:9",
                                  "bgmPreset": "campus_bright",
                                  "scriptMode": "AI",
                                  "scriptText": "",
                                  "selectedFacts": ["전액장학금"],
                                  "clarifyAnswers": { "keyStrengths": ["등록금 0원 (전액장학금)"] }
                                }
                                """))
                .andExpect(status().isOk())
                .andReturn();
        String proposalId = json.readTree(propRes.getResponse().getContentAsString())
                .path("proposals").get(1).path("id").asText();

        mockMvc.perform(post("/api/v1/requests/" + reqId + "/proposals/" + proposalId + "/select")
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"resolution\":\"720p\",\"aspectRatio\":\"16:9\",\"bgmPreset\":\"campus_bright\"}"))
                .andExpect(status().isOk());
        pipelineJobWorker.processNextQueuedJob();

        // 3) 검수실에서 소수 초(double) 자막 수정 + 스타일을 clean_white로 무료 전환 ($0)
        mockMvc.perform(patch("/api/v1/requests/" + reqId + "/versions/1/subtitles")
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "subtitleStyle": "clean_white",
                                  "autoAlignTiming": true,
                                  "cues": [
                                    {"index":1,"startSec":1.8,"endSec":4.9,"sceneLabel":"1컷","text":"충남도립대학교 새로운 시작!"},
                                    {"index":2,"startSec":5.2,"endSec":9.8,"sceneLabel":"2컷","text":"전액장학금으로 걱정 끝!"}
                                  ]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.subtitleStyle").value("clean_white"))
                .andExpect(jsonPath("$.versions[0].cues[0].startSec").value(1.8));

        // 4) 1차→2차 텍스트 지시 기반 연속 수정(revisionPrompt + keepProtagonist=true) → FULL 연속 잡 등록 확인
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/regenerate")
                        .header("Authorization", adminAuth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "target": "CLIPS",
                                  "resolution": "720p",
                                  "comment": "2차 톤 보강",
                                  "revisionPrompt": "초반 호기심을 더 살리고 3컷 실습실 줌인 역동성을 강화해 주세요.",
                                  "keepProtagonist": true
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentVersion").value(2));

        String jobType = jdbcTemplate.queryForObject(
                "SELECT job_type FROM pipeline_jobs WHERE request_id = ? AND target_version = 2 ORDER BY id DESC LIMIT 1",
                String.class, reqId);
        assertThat(jobType).isEqualTo("FULL");

        // 5) 시스템 상태 API v2.18 및 subtitleAlignMode 노출 검증
        mockMvc.perform(get("/api/v1/admin/system-status")
                        .header("Authorization", adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.appVersion").value("v2.18"))
                .andExpect(jsonPath("$.ffmpeg.subtitleAlignMode").isString());
    }

    @Test
    void kling1080pAutoPromotesFromFlashAndRef2AllowsExplicitOutfitChange() throws Exception {
        var props = new kr.cnsu.shortsapi.ai.config.AiPipelineProperties.KlingProperties();
        props.setModel("kling-4.0-flash");
        assertThat(props.resolveEffectiveModel(kr.cnsu.shortsapi.common.enums.VideoResolution.P720))
                .isEqualTo("kling-4.0-flash");
        assertThat(props.resolveEffectiveModel(kr.cnsu.shortsapi.common.enums.VideoResolution.P1080))
                .isEqualTo("kling-4.0");
        assertThat(props.ratePerSecUsd(kr.cnsu.shortsapi.common.enums.VideoResolution.P1080))
                .isEqualByComparingTo("0.235");

        var buildMethod = kr.cnsu.shortsapi.ai.adapter.LiveVideoGeneratorAdapter.class.getDeclaredMethod(
                "buildKling4Prompt", String.class, boolean.class, boolean.class, String.class, String.class);
        buildMethod.setAccessible(true);

        // 일반 컷 수정: 얼굴·헤어·복장 모두 유지
        String keepAll = (String) buildMethod.invoke(null,
                "Bright medium shot of student smiling in lab", true, true, "CLASSROOM_LAB", "3D 게임 실습실");
        assertThat(keepAll).contains("facial features, hairstyle, and university outfit consistently from @ref_2");

        // 복장 변경 명시 컷 수정: 얼굴·헤어는 @ref_2 유지하되 새 복장 지시를 따름
        String changeOutfit = (String) buildMethod.invoke(null,
                "Student changed into a navy college varsity jacket smiling brightly in lab", true, true, "CLASSROOM_LAB", "3D 게임 실습실");
        assertThat(changeOutfit).contains("facial features and hairstyle from @ref_2 while following the scene's specified outfit");
    }

    private static List<SubtitleTimingAlignerService.SpeechSegment> invokeParseSilence(String stderr, double dur) {
        try {
            var m = SubtitleTimingAlignerService.class.getDeclaredMethod(
                    "parseSilenceOutputToSpeechIslands", String.class, double.class);
            m.setAccessible(true);
            @SuppressWarnings("unchecked")
            var res = (List<SubtitleTimingAlignerService.SpeechSegment>) m.invoke(null, stderr, dur);
            return res;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static List<SubtitleCueDto> invokeSnap(
            List<SubtitleCueDto> planned,
            List<SubtitleTimingAlignerService.SpeechSegment> segs,
            double dur
    ) {
        try {
            var m = SubtitleTimingAlignerService.class.getDeclaredMethod(
                    "snapCuesToSpeechSegments", List.class, List.class, double.class);
            m.setAccessible(true);
            @SuppressWarnings("unchecked")
            var res = (List<SubtitleCueDto>) m.invoke(null, planned, segs, dur);
            return res;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
