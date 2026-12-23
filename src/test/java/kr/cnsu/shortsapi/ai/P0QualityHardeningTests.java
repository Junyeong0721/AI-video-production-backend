package kr.cnsu.shortsapi.ai;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.ai.adapter.LiveScriptPlannerAdapter;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.ai.service.FfmpegVideoComposerService;
import kr.cnsu.shortsapi.ai.service.SceneCutDetectorService;
import kr.cnsu.shortsapi.ai.service.SubtitleSrtService;
import kr.cnsu.shortsapi.ai.service.SubtitleTimingAlignerService;
import kr.cnsu.shortsapi.ai.service.TvcfMotionOrchestratorService;
import kr.cnsu.shortsapi.common.enums.TvcfTemplateCode;
import kr.cnsu.shortsapi.request.dto.SubtitleCueDto;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

/**
 * 14편 실영상 전수 감사에서 도출된 P0 핵심 품질 회귀 방지 단위 테스트 (v2.1).
 */
class P0QualityHardeningTests {

    @Test
    void visualGenderOverridePreventsParityInversionOnFemaleAndMaleCuts() {
        assertEquals("F", LiveScriptPlannerAdapter.resolveVisualGenderOverride(
                "Close-up on female student smiling warmly in lab", "여자 대학생 화자", "수험생"));
        assertEquals("M", LiveScriptPlannerAdapter.resolveVisualGenderOverride(
                "Over-the-shoulder shot on a young Korean man asking a question", "남자 대학생 화자", "선배"));
        assertEquals("F", LiveScriptPlannerAdapter.resolveVisualGenderOverride(
                "Medium close-up of a Korean female university student waving warmly", "캠퍼스 인사", null));
        assertNull(LiveScriptPlannerAdapter.resolveVisualGenderOverride(
                "Two Korean university students (a male student and a female student) walking together", "투샷", null));
    }

    @Test
    void speakerPrefixesAndUnrequestedFullNamesAreStrippedCleanly() {
        assertEquals("이곳이 우리의 캠퍼스예요!",
                LiveScriptPlannerAdapter.stripSpeakerRolePrefix("여자 학생 (B): 이곳이 우리의 캠퍼스예요!"));
        assertEquals("실습실 분위기는 어때요?",
                LiveScriptPlannerAdapter.stripSpeakerRolePrefix("남자 학생 (A): 실습실 분위기는 어때요?"));
        assertEquals("전액장학금으로 꿈을 키워요!",
                LiveScriptPlannerAdapter.stripSpeakerRolePrefix("수험생: 전액장학금으로 꿈을 키워요!"));

        String cleanedFull = LiveScriptPlannerAdapter.stripInventedNamePrefix(
                "컴퓨터공학과 2학년 임철수, 소개합니다.", "컴퓨터공학과 홍보", "실습실 소개");
        assertFalse(cleanedFull.contains("임철수"), "미요청 임의 풀네임 제거: " + cleanedFull);
        assertTrue(cleanedFull.contains("컴퓨터공학과 2학년"));

        String keptRequested = LiveScriptPlannerAdapter.stripInventedNamePrefix(
                "컴퓨터공학과 2학년 임철수, 소개합니다.", "임철수 학생 인터뷰");
        assertTrue(keptRequested.contains("임철수"), "사용자가 명시한 이름은 보존");
    }

    @Test
    void stageDirectionCaptionsTriggerNarrationRewrite() {
        assertTrue(LiveScriptPlannerAdapter.needsNarrationRewrite("아두이노 실습에 몰입하는 대학생", 21));
        assertTrue(LiveScriptPlannerAdapter.needsNarrationRewrite("수진과 준호, 미래 향해 걷는 중.", 21));
        assertFalse(LiveScriptPlannerAdapter.needsNarrationRewrite("충남도립대, 전액장학금으로 꿈을 키워요!", 21));
    }

    @Test
    void sceneCutDetectorParsesAndSnapsRealVisualCutTimestamp() throws Exception {
        String fakeStderr = """
                [Parsed_showinfo_1 @ 0x1] n:   0 pts: 109000 pts_time:4.54167 pos: 12345
                [Parsed_showinfo_1 @ 0x1] n:   1 pts: 112000 pts_time:4.66667 pos: 13000
                """;
        var mParse = SceneCutDetectorService.class.getDeclaredMethod("parseShowinfoCutTimes", String.class, double.class);
        mParse.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<Double> raw = (List<Double>) mParse.invoke(null, fakeStderr, 10.0);
        assertEquals(List.of(4.54), raw);

        var mAlign = SceneCutDetectorService.class.getDeclaredMethod(
                "alignRawCutsToExpectedBoundaries", List.class, double.class, int.class);
        mAlign.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<Double> aligned = (List<Double>) mAlign.invoke(null, raw, 10.0, 2);
        assertEquals(List.of(4.54), aligned);
    }

    @Test
    void visualBoundaryClampEliminates1200msSubtitleLeakOnReq29Pattern() throws Exception {
        List<SubtitleCueDto> leaked = List.of(
                new SubtitleCueDto(1, 0.0, 5.7, "오프닝", "2027 충남도립대, 전액장학금으로 꿈을 키워요!", null),
                new SubtitleCueDto(2, 5.7, 10.0, "실습실", "최신 장비로 미래를 준비하세요!", null)
        );
        var mClamp = SubtitleTimingAlignerService.class.getDeclaredMethod(
                "clampCuesToVisualBoundaries", List.class, List.class, double.class);
        mClamp.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<SubtitleCueDto> fixed = (List<SubtitleCueDto>) mClamp.invoke(null, leaked, List.of(4.54), 10.0);
        assertEquals(2, fixed.size());
        assertTrue(fixed.get(0).endSec() <= 4.7, "1컷 자막이 4.54s 시각 컷을 크게 넘기지 않음: " + fixed.get(0).endSec());
        assertTrue(fixed.get(1).startSec() <= 4.7, "2컷 자막이 시각 컷 전환 직후 시작: " + fixed.get(1).startSec());
    }

    @Test
    void whisperAlignFlagsSilentCollapseAndCaps17sFrozenLastSubtitle() throws Exception {
        List<SubtitleCueDto> planned = List.of(
                new SubtitleCueDto(1, 0, 5, "1컷", "충남도립대 컴퓨터공학과 하루 시작!", null),
                new SubtitleCueDto(2, 5, 10, "2컷", "이곳이 우리의 캠퍼스예요!", null),
                new SubtitleCueDto(3, 10, 15, "3컷", "실제 수업 현장을 보여드릴게요", null),
                new SubtitleCueDto(4, 15, 20, "4컷", "실습실 분위기는 어때요?", null),
                new SubtitleCueDto(5, 20, 25, "5컷", "프로젝트 진행 중 함께 성장해요", null),
                new SubtitleCueDto(6, 25, 30, "6컷", "2027 수시 충남도립대 지원하세요!", null)
        );
        // #25 패턴: 1컷만 발화 후 25초 무음
        List<SubtitleTimingAlignerService.SpeechSegment> mutedSegs = List.of(
                new SubtitleTimingAlignerService.SpeechSegment(0.2, 4.3, "충남 도립대의 컴퓨터공학과 하루 시작")
        );
        var mAlign = SubtitleTimingAlignerService.class.getDeclaredMethod(
                "alignCuesWithWhisperText", List.class, List.class, double.class, List.class, String.class);
        mAlign.setAccessible(true);
        Object outcome = mAlign.invoke(null, planned, mutedSegs, 30.0, List.of(), "whisper-gpu");
        var reportGetter = outcome.getClass().getDeclaredMethod("qaReport");
        reportGetter.setAccessible(true);
        SubtitleTimingAlignerService.SpeechQaReport report =
                (SubtitleTimingAlignerService.SpeechQaReport) reportGetter.invoke(outcome);
        assertEquals("CRITICAL", report.severity());
        assertEquals(1, report.matchedCuts());
        assertEquals(5, report.affectedCuts().size());
        assertFalse(report.warnings().isEmpty());

        var cuesGetter = outcome.getClass().getDeclaredMethod("cues");
        cuesGetter.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<SubtitleCueDto> alignedCues = (List<SubtitleCueDto>) cuesGetter.invoke(outcome);
        double lastDur = alignedCues.get(5).endSec() - alignedCues.get(5).startSec();
        assertTrue(lastDur <= 6.5, "마지막 자막이 17초씩 얼어붙지 않도록 상한 제한: " + lastDur);
    }

    @Test
    void tvcfMotionBeatsSyncExactlyToDetectedVisualCuts() {
        AiPipelineProperties props = new AiPipelineProperties();
        FfmpegVideoComposerService composer = new FfmpegVideoComposerService(props, new SubtitleSrtService(), null);
        TvcfMotionOrchestratorService orch = new TvcfMotionOrchestratorService(
                props, composer, null, null, new ObjectMapper());
        List<SubtitleCueDto> cues = List.of(
                new SubtitleCueDto(1, 0.0, 4.6, "오프닝", "2027 충남도립대 전액장학금!", null),
                new SubtitleCueDto(2, 4.6, 10.0, "실습실", "최신 장비로 미래를 준비하세요!", null)
        );
        Map<String, Object> spec = orch.buildEffectiveMotionSpec(
                TvcfTemplateCode.NEON_POP, Map.of(), "전액장학금 TVCF", "컴퓨터공학과",
                List.of("전액장학금"), List.of(), cues, 10, List.of(4.54), 10.0);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> beats = (List<Map<String, Object>>) spec.get("beats");
        assertEquals(2, beats.size());
        assertEquals(0.15, ((Number) beats.get(0).get("startSec")).doubleValue(), 0.01);
        assertEquals(4.54, ((Number) beats.get(0).get("endSec")).doubleValue(), 0.01);
        assertEquals(4.54, ((Number) beats.get(1).get("startSec")).doubleValue(), 0.01);
    }

    @Test
    void endingCardFilterComplexUsesAnimatedCardAndChimeAudioWithoutAnullsrcSilence() throws Exception {
        AiPipelineProperties props = new AiPipelineProperties();
        FfmpegVideoComposerService composer = new FfmpegVideoComposerService(props, new SubtitleSrtService(), null);
        var m = FfmpegVideoComposerService.class.getDeclaredMethod(
                "buildEndingCardFilterComplex",
                int.class, int.class, double.class, double.class, double.class, double.class,
                boolean.class, int.class, int.class, int.class, int.class, int.class, String.class,
                Path.class, Path.class, Path.class, Path.class,
                int.class, int.class, int.class, int.class,
                boolean.class, Path.class, String.class, int.class, int.class);
        m.setAccessible(true);
        Path dummy = Path.of("dummy.txt");
        String fc = (String) m.invoke(composer,
                1280, 720, 10.0, 2.5, 0.35, 9.65, true,
                70, 46, 538, 204, 4, "",
                dummy, dummy, dummy, dummy,
                22, 44, 24, 20, false, null, "24", 1, 2);
        assertTrue(fc.contains("[1:v]scale=1280:720"), "Remotion 애니메이션 카드 비디오 스트림 사용");
        assertTrue(fc.contains("[2:a]aresample=44100"), "브랜드 차임 오디오 스트림 사용");
        assertFalse(fc.contains("anullsrc"), "무음 엔딩 anullsrc 제거됨");
    }
}
