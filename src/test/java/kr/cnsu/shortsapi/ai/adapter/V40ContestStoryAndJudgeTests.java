package kr.cnsu.shortsapi.ai.adapter;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.ai.service.FfmpegVideoComposerService;
import kr.cnsu.shortsapi.ai.service.SubtitleAssGeneratorService;
import kr.cnsu.shortsapi.ai.service.SubtitleSrtService;
import kr.cnsu.shortsapi.ai.service.VisualFrameQaService;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.SubtitleStyleCode;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import kr.cnsu.shortsapi.request.dto.ProposalSceneDto;
import kr.cnsu.shortsapi.request.dto.SubtitleCueDto;
import kr.cnsu.shortsapi.storage.service.LocalFileStorageService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

/**
 * v4.0 공모전 대상급 스토리텔링 · 13개 학과 DNA · L-Cut Action-VO 연출 · 수험생/심사위원 냉정 매력도 QA 단위 검증 ($0).
 */
class V40ContestStoryAndJudgeTests {

    @TempDir
    Path tempDir;

    @Test
    void departmentDnaCatalogCoversAllCoreCnsuDepartmentsAndUniversityKillerFacts() {
        var com = CnsuDepartmentDnaCatalog.resolve("컴퓨터공학과");
        assertThat(com.deptName()).isEqualTo("컴퓨터공학과");
        assertThat(com.signatureActionShotEn()).contains("mechanical keyboard").contains("3D");
        assertThat(com.authenticWardrobeEn()).contains("zero chest logos");

        var chef = CnsuDepartmentDnaCatalog.resolve("호텔조리제빵학과");
        assertThat(chef.deptName()).isEqualTo("호텔조리제빵학과");
        assertThat(chef.verifiedDeptFactKo()).contains("면접 80%");

        var fire = CnsuDepartmentDnaCatalog.resolve("소방안전관리학과");
        assertThat(fire.deptName()).isEqualTo("소방안전관리학과");
        assertThat(fire.careerPayoffKo()).contains("소방공무원");

        var farm = CnsuDepartmentDnaCatalog.resolve("스마트농생명학과");
        assertThat(farm.deptName()).isEqualTo("스마트농생명학과");
        assertThat(CnsuDepartmentDnaCatalog.resolve("스마트팜학과").deptName()).isEqualTo("스마트농생명학과");

        var tech = CnsuDepartmentDnaCatalog.resolve("첨단기술융합학부");
        assertThat(tech.deptName()).isEqualTo("첨단기술융합학부");
        assertThat(CnsuDepartmentDnaCatalog.resolve("스마트기술융합학과").deptName()).isEqualTo("첨단기술융합학부");

        String brief = CnsuDepartmentDnaCatalog.formatDirectorBrief("자치행정학과");
        assertThat(brief).contains("등록금 전액장학금").contains("1,200명").contains("연 100만 원");
    }

    @Test
    void kling4ContinuousPromptSupportsLcutActionVoCutsWithoutForcingStaticCameraStare() {
        List<ProposalSceneDto> scenes20s = List.of(
                new ProposalSceneDto(1, 5, "00:00~00:05", "공감 훅", "#1B365D", null,
                        "알바만 할 줄 알았죠?",
                        "Medium chest-up close-up of a relatable young Korean female student smiling wryly on sunlit campus",
                        null, "A", null),
                new ProposalSceneDto(2, 5, "00:05~00:10", "3D 몰입 액션", "#254E85", null,
                        "여긴 등록금 0원, 내 3D 게임에 올인해요!",
                        "Dynamic push-in as her hands type rapidly on a mechanical keyboard beside glowing 3D monitors, absorbed in coding without looking at the camera",
                        null, "NARRATOR", null),
                new ProposalSceneDto(3, 5, "00:10~00:15", "팀원 환호", "#1F5B78", null,
                        "최신 AI 실습실에서 꿈이 현실이 됐죠!",
                        "Warm gimbal glide as a teammate leans in and high-fives her joyfully while watching the 3D scene run, absorbed in teamwork without speaking",
                        null, "NARRATOR", null),
                new ProposalSceneDto(4, 5, "00:15~00:20", "수시 초대", "#123456", null,
                        "2027 수시, 충남도립대에서 만나요!",
                        "Golden hour campus overlook, she turns naturally from her laptop with a bright genuine smile",
                        null, "A", null)
        );
        var cmd = new VideoGeneratorAdapter.ContinuousGenerationCommand(
                40L, 1, 1, 20, VideoResolution.P720, AspectRatioCode.LANDSCAPE_16_9,
                scenes20s, List.of(), Map.of(), null,
                "kling-native", true, true, true);

        String prompt = LiveVideoGeneratorAdapter.buildKling4ContinuousPrompt(cmd, List.of(), 20);
        // 1) 중반 액션 컷(2·3컷)이 정면 낭독 대신 L-cut 보이스오버 액션 컷으로 컴파일됨!
        assertThat(prompt).contains("hands-on department action");
        assertThat(prompt).contains("warm L-cut voiceover over live action");
        assertThat(prompt).contains("without staring at lens");
        // 2) 동적 20초 가변 리듬(0-3s, 3-8s, 8-14s, 14-20s) + 발음 전용 한국어 숫자 보정
        assertThat(prompt).contains("Shot 1 (0-3s");
        assertThat(prompt).contains("Shot 2 (3-8s");
        assertThat(prompt).contains("Shot 3 (8-14s");
        assertThat(prompt).contains("Shot 4 (14-20s");
        assertThat(prompt).contains("이천이십칠 수시");
        assertThat(prompt).contains("등록금 영원");
    }

    @Test
    void visualFrameQaParsesViewerAppealScorecardAndInjectsIntoVideoAwareRevisionContext() {
        AiPipelineProperties props = new AiPipelineProperties();
        var storage = new LocalFileStorageService(tempDir.toString());
        var composer = new FfmpegVideoComposerService(
                props, new SubtitleSrtService(), new SubtitleAssGeneratorService(props, storage), storage, null);
        var qaService = new VisualFrameQaService(props, composer, new ObjectMapper());

        String sampleJudgeJson = """
                {
                  "hookPower": 14,
                  "storyEmotion": 12,
                  "visualAction": 10,
                  "enrollDesire": 13,
                  "schoolIdentity": 16,
                  "teenReaction": "영상은 깔끔한데 계속 정면 보고 설명만 해서 입학처 안내문 같아요.",
                  "judgeVerdict": "기술 완성도는 우수하나 스토리 반전과 전공 몰입 액션이 부족해 입선 이하 수준입니다.",
                  "topImprovements": [
                    "2컷 정면 낭독을 키보드·3D 모델 실습 몰입 액션과 L-cut 보이스오버로 전환",
                    "안내문체 대사를 고3 공감 반전 카피로 교체"
                  ]
                }
                """;
        var parsedOpt = qaService.parseViewerAppealJson(sampleJudgeJson, "qwen2.5:14b");
        assertThat(parsedOpt).isPresent();
        var appeal = parsedOpt.get();
        assertThat(appeal.appealScore()).isEqualTo(65);
        assertThat(appeal.grade()).isEqualTo("안내문 수준(C)");
        assertThat(appeal.teenReaction()).contains("입학처 안내문");
        assertThat(appeal.topImprovements()).hasSize(2);

        var vqa = new VisualFrameQaService.VisualQaReport(
                "qwen2.5vl:7b", 95, "OK", "시각 검수 통과",
                List.of(), List.of("1컷: 정면 여성", "2컷: 정면 실습실 여성"), List.of(1.5, 6.0), appeal);
        String merged = qaService.mergeVisualQaIntoSpeechQaJson("{}", vqa);
        assertThat(merged).contains("\"viewerAppeal\"").contains("\"appealScore\":65").contains("안내문 수준(C)");

        String revCtx = qaService.buildVideoAwareRevisionContext(merged);
        assertThat(revCtx).contains("65/100 (안내문 수준(C))");
        assertThat(revCtx).contains("공모전 대상급 도약 개선 과제");
        assertThat(revCtx).contains("L-cut 보이스오버");
    }

    @Test
    void hybridLcutVoicePresetIsNotMisclassifiedAsAllOffScreenVoiceover() {
        // v4.0.1: V15 하이브리드 영화 연출 프리셋이 전 구간 무화자 보이스오버로 오판되지 않아야 함!
        assertThat(PromptChecklistSupport.isOffScreenVoiceoverOnly(
                "1인 스토리 · 첫 컷 공감 훅 + 중반 액션 보이스오버(L-cut) + 엔딩 미소")).isFalse();
        assertThat(PromptChecklistSupport.isOffScreenVoiceoverOnly(
                "등장인물은 직접 말하지 않고 화면 밖 나레이션만")).isTrue();
        assertThat(PromptChecklistSupport.isOffScreenVoiceoverOnly(
                "보이스오버 전용 (입 모양 없음)")).isTrue();
    }

    @Test
    void v41VerticalShortsSafeZonesSpeechDensityAndCostumeArcWorkTogether() {
        // 1) 9:16 YouTube Shorts / Reels 안전 존 (우측 버튼 레일 176px · 하단 채널 UI 450px 회피)
        AiPipelineProperties props = new AiPipelineProperties();
        var storage = new LocalFileStorageService(tempDir.toString());
        var assService = new SubtitleAssGeneratorService(props, storage);
        String ass = assService.renderAss(
                List.of(new SubtitleCueDto(1, 0.5, 4.0, "오프닝", "등록금 0원으로 시작해요!", "A")),
                SubtitleStyleCode.CINEMA_WHITE,
                AspectRatioCode.PORTRAIT_9_16
        );
        assertThat(ass).contains("PlayResX: 1080").contains("PlayResY: 1920");
        assertThat(ass).contains(",176,176,450,1");

        // 2) 중반·엔딩 컷 초단문(공백 제외 11자 미만) 자동 확장 감지 vs 1컷 펀치 훅 허용
        assertThat(LiveScriptPlannerAdapter.needsNarrationRewrite("매일 셰프와 함께요!", 21, 2)).isTrue();
        assertThat(LiveScriptPlannerAdapter.needsNarrationRewrite("등록금 0원?", 21, 0)).isFalse();
        assertThat(LiveScriptPlannerAdapter.needsNarrationRewrite("충남도립대 호텔 키친에서 매일 실습해요!", 21, 2)).isFalse();

        // 3) 스토리 연계 전공 실습복 전환 아크 (무로고 셰프복 / 네이비 소방 안전조끼)
        assertThat(CnsuDepartmentDnaCatalog.resolvePracticeAttireArcNote("소방안전관리학과"))
                .contains("unbranded navy rescue safety training vest").contains("ZERO text/patches");
        assertThat(CnsuDepartmentDnaCatalog.resolvePracticeAttireArcNote("호텔조리제빵학과"))
                .contains("unbranded white double-breasted chef coat");
    }
}
