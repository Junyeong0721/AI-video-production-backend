package kr.cnsu.shortsapi.ai;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.ai.adapter.PromptChecklistSupport;
import kr.cnsu.shortsapi.ai.adapter.ScriptPlannerAdapter;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.ai.service.FfmpegVideoComposerService;
import kr.cnsu.shortsapi.ai.service.SubtitleSrtService;
import kr.cnsu.shortsapi.ai.service.VisualFrameQaService;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.common.enums.SubtitleStyleCode;
import kr.cnsu.shortsapi.common.enums.TvcfTemplateCode;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import kr.cnsu.shortsapi.request.dto.RecomposeMotionRequestDto;
import kr.cnsu.shortsapi.request.dto.SubtitleCueDto;
import kr.cnsu.shortsapi.storage.service.LocalFileStorageService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * P1(MusicGen 사이드체인 덕킹 · CD 코치) + P2(로컬 RTX 4090 Vision QA · Video-Aware 수정) 품질 회귀 테스트 (v2.2).
 */
class P1P2QualityTests {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void tvcfCompositeCommandUsesBroadcastSidechainDuckingWhenBgmProvided(@TempDir Path tempDir) throws Exception {
        AiPipelineProperties props = new AiPipelineProperties();
        // OS에 ffprobe 설치 여부와 무관하게 오디오 스트림 존재 경로를 결정적으로 검증
        props.getFfmpeg().setBinary("nonexistent-ffmpeg-for-unit-test");
        LocalFileStorageService storage = new LocalFileStorageService(tempDir.toString());
        FfmpegVideoComposerService composer = new FfmpegVideoComposerService(
                props, new SubtitleSrtService(), storage);

        Path raw = tempDir.resolve("raw.mp4");
        Path bgm = tempDir.resolve("bgm.wav");
        Path out = tempDir.resolve("out.mp4");
        // <=256B 스텁 플레이스홀더로 clipHasAudioStream()=true 경로 검증, BGM은 >256B 실파일 판정
        Files.write(raw, new byte[64]);
        Files.write(bgm, new byte[2048]);

        List<String> cmd = composer.buildTvcfLayerCompositeCommand(
                raw, null, null, null, null, SubtitleStyleCode.NONE,
                null, List.of(), bgm, 1280, 720, out);
        String joined = String.join(" ", cmd);

        assertTrue(joined.contains("-stream_loop -1"), "TVCF BGM은 루프 입력으로 연결되어야 함");
        assertTrue(joined.contains("sidechaincompress=threshold=0.035:ratio=2.6:attack=40:release=550:makeup=1"),
                "TVCF BGM은 방송급 사이드체인 덕킹을 적용해야 함: " + joined);
        assertTrue(joined.contains("loudnorm=I=-16"), "최종 마스터 오디오 -16 LUFS 정규화 유지");
        assertTrue(joined.contains("alimiter=limit=0.82"), "피크 클리핑 방지 리미터 유지");
    }

    @Test
    void visualFrameQaParsesJsonMergesSpeechQaAndBuildsVideoAwareRevisionContext(@TempDir Path tempDir) {
        AiPipelineProperties props = new AiPipelineProperties();
        props.setMode("stub");
        LocalFileStorageService storage = new LocalFileStorageService(tempDir.toString());
        FfmpegVideoComposerService composer = new FfmpegVideoComposerService(
                props, new SubtitleSrtService(), storage);
        VisualFrameQaService vqa = new VisualFrameQaService(props, composer, objectMapper);

        // stub 모드에서는 외부 호출 없이 안전하게 empty 반환
        assertTrue(vqa.inspectVideo(tempDir.resolve("missing.mp4"), 10, List.of(), "컴공", "테스트").isEmpty());

        String fencedJson = """
                ```json
                {
                  "visualScore": 91,
                  "severity": "OK",
                  "summary": "캠퍼스 항공샷과 실습실 인물 구도가 선명하고 타이포가 깨지지 않았습니다.",
                  "issues": [],
                  "sceneDescriptions": [
                    "1컷(2.5초): 봄 캠퍼스 항공 전경, 상단 네온 타이포 선명",
                    "2컷(7.5초): 실습실 여대생 미디엄 샷, 인물 뒤 타이포 분리 자연스러움"
                  ]
                }
                ```
                """;
        var parsedOpt = vqa.parseVisionQaJson(fencedJson, "qwen2.5vl:7b", List.of(2.5, 7.5));
        assertTrue(parsedOpt.isPresent());
        var report = parsedOpt.get();
        assertEquals(91, report.visualScore());
        assertEquals("OK", report.severity());
        assertEquals(2, report.sceneDescriptions().size());

        String existingSpeechQa = """
                {"severity":"WARN","matchedCuts":2,"totalCuts":2,"coveragePct":100,"warnings":["2컷 발화 속도 약간 빠름"]}
                """;
        String merged = vqa.mergeVisualQaIntoSpeechQaJson(existingSpeechQa, report);
        JsonNode root = objectMapper.readTree(merged);
        assertEquals(100, root.path("coveragePct").asInt());
        assertEquals(91, root.path("visualQa").path("visualScore").asInt());
        assertEquals("qwen2.5vl:7b", root.path("visualQa").path("model").asText());

        String revCtx = vqa.buildVideoAwareRevisionContext(merged);
        assertTrue(revCtx.contains("직전 버전 AI 화면·음성 실제 분석"));
        assertTrue(revCtx.contains("실습실 여대생 미디엄 샷"));
        assertTrue(revCtx.contains("2컷 발화 속도 약간 빠름"));
    }

    @Test
    void recomposeMotionDtoSupportsBgmPresetAndLegacySixArgConstructor() {
        RecomposeMotionRequestDto legacy = new RecomposeMotionRequestDto(
                TvcfTemplateCode.NEON_POP, Map.of(), SubtitleStyleCode.CNSU_BADGE, true, true, false);
        assertNull(legacy.bgmPreset());

        String json = """
                {"tvcfTemplate":"neon_pop","subtitleStyle":"cnsu_badge","includeEndingCard":true,"bgmPreset":"trendy_beat"}
                """;
        RecomposeMotionRequestDto deserialized = objectMapper.readValue(json, RecomposeMotionRequestDto.class);
        assertEquals(TvcfTemplateCode.NEON_POP, deserialized.tvcfTemplate());
        assertEquals(BgmPresetCode.TRENDY_BEAT, deserialized.bgmPreset());
    }

    @Test
    void cdCoachRefinedPreviewIncludesTvcfHeadroomAndPronunciationDirecting() {
        ScriptPlannerAdapter.ClarifyCommand cmd = new ScriptPlannerAdapter.ClarifyCommand(
                1L, "컴공 홍보", "컴퓨터공학과", "실습실 소개", 15,
                List.of("전액장학금"), "", "", "16:9", "720p", "trendy_beat", "cnsu_badge",
                1, true, Map.of(), List.of(), List.of());
        Map<String, String> slots = PromptChecklistSupport.inferBaseSlots(cmd);
        String preview = PromptChecklistSupport.buildRefinedPromptPreview(cmd, slots);
        assertTrue(preview.contains("상단 30% 여백"), "CD 코치 미리보기에 TVCF 상단 여백 가이드 포함");
        assertTrue(preview.contains("쉼표 호흡"), "CD 코치 미리보기에 발음 쉼표 호흡 가이드 포함");
    }

    @Test
    void sidechainDuckingAlsoAppliedInStandardComposePipeline(@TempDir Path tempDir) throws Exception {
        AiPipelineProperties props = new AiPipelineProperties();
        LocalFileStorageService storage = new LocalFileStorageService(tempDir.toString());
        FfmpegVideoComposerService composer = new FfmpegVideoComposerService(
                props, new SubtitleSrtService(), storage);

        Path clip1 = tempDir.resolve("c1.mp4");
        Path clip2 = tempDir.resolve("c2.mp4");
        Path bgm = tempDir.resolve("bgm.wav");
        Path out = tempDir.resolve("clean.mp4");
        Files.write(clip1, new byte[1024]);
        Files.write(clip2, new byte[1024]);
        Files.write(bgm, new byte[2048]);

        var req = new FfmpegVideoComposerService.ComposeRequest(
                1L, 1, VideoResolution.P720, AspectRatioCode.LANDSCAPE_16_9,
                BgmPresetCode.CAMPUS_BRIGHT, bgm, null, SubtitleStyleCode.CNSU_BADGE,
                true, "AI 제작",
                List.of(
                        new FfmpegVideoComposerService.ClipInput(clip1, 5, true),
                        new FfmpegVideoComposerService.ClipInput(clip2, 5, true)),
                List.of(
                        new SubtitleCueDto(1, 0.0, 5.0, "1컷", "충남도립대 캠퍼스"),
                        new SubtitleCueDto(2, 5.0, 10.0, "2컷", "전액장학금으로 시작해요")),
                null);
        List<String> cmd = composer.buildCleanMasterCommand(req, out);
        String joined = String.join(" ", cmd);
        assertTrue(joined.contains("sidechaincompress=threshold=0.035:ratio=2.6:attack=40:release=550:makeup=1"),
                "일반 파이프라인 BGM도 사이드체인 덕킹 적용: " + joined);
    }

    @Test
    void maleFirstSpeakerDetectsLongKoreanDialoguePromptAndParticleFragmentTriggersRewrite() {
        assertTrue(PromptChecklistSupport.isMaleFirstSpeaker(
                "수험생+선배 2인 대화 · 캐주얼 사복/과잠",
                "2인 대화 · 남학생 수험생 질문 ↔ 여학생 선배 친근한 안내 톤",
                "남학생 수험생이 궁금한 점(등록금 0원, 기숙사, 실습실)을 먼저 질문하고 여학생 선배가 답변"));
        assertTrue(kr.cnsu.shortsapi.ai.adapter.LiveScriptPlannerAdapter.needsNarrationRewrite(
                "최신 컴퓨터·게임 3D 실습실에서!", 21),
                "느낌표가 붙어도 미완성 조사('에서!')로 끝나면 자동 재작성 대상이어야 함");
    }

    @Test
    @SuppressWarnings("unchecked")
    void tvcfHeadlineExtractorStripsKoreanParticlesAndBuildsPunchyCopy() {
        AiPipelineProperties props = new AiPipelineProperties();
        FfmpegVideoComposerService composer = new FfmpegVideoComposerService(props, new SubtitleSrtService(), null);
        var orch = new kr.cnsu.shortsapi.ai.service.TvcfMotionOrchestratorService(
                props, composer, null, null, objectMapper);

        // #30 패턴: "컴퓨터공학과에서 미래를 시작하세요." -> "컴퓨터공학과" (조사 '에서' 제거)
        Map<String, Object> spec30 = orch.buildEffectiveMotionSpec(
                TvcfTemplateCode.NEON_POP, Map.of(), "컴공 홍보", "컴퓨터공학과",
                List.of(), List.of(), List.of(
                        new SubtitleCueDto(1, 0, 5, "1컷", "컴퓨터공학과에서 미래를 시작하세요."),
                        new SubtitleCueDto(2, 5, 10, "2컷", "등록금 0원으로 꿈을 키워요!")),
                10);
        List<Map<String, Object>> beats30 = (List<Map<String, Object>>) spec30.get("beats");
        assertEquals("컴퓨터공학과", beats30.get(0).get("headline"));
        assertEquals("등록금 0원", beats30.get(1).get("headline"));

        // #31 패턴: "2027년 충남도립대, 미래를 향해 나아가요!" / "등록금 정말 전액 지원되나요?" / "네, 전액장학금이에요!"
        Map<String, Object> spec31 = orch.buildEffectiveMotionSpec(
                TvcfTemplateCode.STUDIO_FRAME, Map.of(), "수시 안내", "충남도립대학교",
                List.of(), List.of(), List.of(
                        new SubtitleCueDto(1, 0, 5, "1컷", "2027년 충남도립대, 미래를 향해 나아가요!"),
                        new SubtitleCueDto(2, 5, 10, "2컷", "등록금 정말 전액 지원되나요?"),
                        new SubtitleCueDto(3, 10, 15, "3컷", "네, 전액장학금이에요! 지금 지원하세요!")),
                15);
        List<Map<String, Object>> beats31 = (List<Map<String, Object>>) spec31.get("beats");
        assertEquals("미래를 향해", beats31.get(0).get("headline"));
        assertEquals("등록금 전액?", beats31.get(1).get("headline"));
        assertEquals("전액장학금", beats31.get(2).get("headline"));

        // #34 패턴: "등록금 걱정 없는 대학, 여기 있어요!" -> 부정어("등록금 걱정") 대신 "등록금 걱정 끝"
        Map<String, Object> spec34 = orch.buildEffectiveMotionSpec(
                TvcfTemplateCode.NEON_POP, Map.of(), "컴공 홍보", "컴퓨터공학과",
                List.of(), List.of(), List.of(
                        new SubtitleCueDto(1, 0, 5, "1컷", "등록금 걱정 없는 대학, 여기 있어요!"),
                        new SubtitleCueDto(2, 5, 10, "2컷", "최신 3D 실습실에서 실무를 키워요!")),
                10);
        List<Map<String, Object>> beats34 = (List<Map<String, Object>>) spec34.get("beats");
        assertEquals("등록금 걱정 끝", beats34.get(0).get("headline"));
        assertEquals("최신 실무실습", beats34.get(1).get("headline"));
    }

    @Test
    void whisperAlignMatchesSpokenKoreanZeroWonHomophoneTo0WonScript() throws Exception {
        List<SubtitleCueDto> planned = List.of(
                new SubtitleCueDto(1, 0, 5, "1컷", "컴퓨터공학과에서 미래를 시작하세요.", null),
                new SubtitleCueDto(2, 5, 10, "2컷", "등록금 0원으로 꿈을 키워요!", null));
        List<kr.cnsu.shortsapi.ai.service.SubtitleTimingAlignerService.SpeechSegment> segs = List.of(
                new kr.cnsu.shortsapi.ai.service.SubtitleTimingAlignerService.SpeechSegment(0.1, 4.5, "컴퓨터 공학과에서 미래를 시작하세요."),
                new kr.cnsu.shortsapi.ai.service.SubtitleTimingAlignerService.SpeechSegment(5.1, 9.6, "등록금 영원으로 꿈을 키워요."));
        var mAlign = kr.cnsu.shortsapi.ai.service.SubtitleTimingAlignerService.class.getDeclaredMethod(
                "alignCuesWithWhisperText", List.class, List.class, double.class, List.class, String.class);
        mAlign.setAccessible(true);
        Object outcome = mAlign.invoke(null, planned, segs, 10.0, List.of(5.0), "whisper-gpu");
        var reportGetter = outcome.getClass().getDeclaredMethod("qaReport");
        reportGetter.setAccessible(true);
        var report = (kr.cnsu.shortsapi.ai.service.SubtitleTimingAlignerService.SpeechQaReport) reportGetter.invoke(outcome);
        assertEquals("OK", report.severity());
        assertEquals(2, report.matchedCuts());
        assertEquals(100, report.coveragePct());
    }

    @Test
    void roboticMetaCopyTriggersRewriteAndBgmHasSmoothFadeOut(@TempDir Path tempDir) throws Exception {
        assertTrue(kr.cnsu.shortsapi.ai.adapter.LiveScriptPlannerAdapter.needsNarrationRewrite(
                "등록금 0원, 컴퓨터공학과 홍보 시작!", 21),
                "기계적 메타 문구('홍보 시작!')는 자연스러운 구어체 재작성 대상이어야 함");
        assertTrue(kr.cnsu.shortsapi.ai.adapter.LiveScriptPlannerAdapter.needsNarrationRewrite(
                "꿈을 키우는 학생의 이야기 시작!", 21),
                "기계적 메타 문구('이야기 시작!')는 자연스러운 구어체 재작성 대상이어야 함");

        AiPipelineProperties props = new AiPipelineProperties();
        props.getFfmpeg().setBinary("nonexistent-ffmpeg-for-unit-test");
        LocalFileStorageService storage = new LocalFileStorageService(tempDir.toString());
        FfmpegVideoComposerService composer = new FfmpegVideoComposerService(props, new SubtitleSrtService(), storage);
        Path raw = tempDir.resolve("raw.mp4");
        Path bgm = tempDir.resolve("bgm.wav");
        Path out = tempDir.resolve("out.mp4");
        Files.write(raw, new byte[64]);
        Files.write(bgm, new byte[2048]);
        String joined = String.join(" ", composer.buildTvcfLayerCompositeCommand(
                raw, null, null, null, null, SubtitleStyleCode.CNSU_BADGE,
                null, List.of(), bgm, 1280, 720, out));
        assertTrue(joined.contains("afade=t=out:") && joined.contains("curve=qsin"),
                "엔딩카드 직전 BGM 뚝 끊김 방지를 위해 부드러운 afade=t=out이 적용되어야 함: " + joined);

        assertEquals("네, 지원해보세요!",
                kr.cnsu.shortsapi.ai.adapter.LiveScriptPlannerAdapter.stripSpeakerRolePrefix("응, 지원해보세요!"));

        var aligner = new kr.cnsu.shortsapi.ai.service.SubtitleTimingAlignerService(props, composer, objectMapper);
        String dashJson = "{\"segments\":[{\"start\":0.0,\"end\":9.5,\"text\":\"- 2027년 충남도립대 수시모집 안내 - 등록금 영원 전액 장학금 받을 수 있어요?\"}]}";
        var parsed = aligner.parseWhisperJsonSegments(dashJson);
        assertEquals(2, parsed.size(), "하이픈 구분 2발화 세그먼트는 2개로 분할되어야 함: " + parsed);
    }
}
