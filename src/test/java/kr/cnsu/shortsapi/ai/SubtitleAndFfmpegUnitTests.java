package kr.cnsu.shortsapi.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.ai.adapter.ScriptPlannerAdapter;
import kr.cnsu.shortsapi.ai.adapter.StubScriptPlannerAdapter;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.ai.service.FfmpegVideoComposerService;
import kr.cnsu.shortsapi.ai.service.SubtitleSrtService;
import kr.cnsu.shortsapi.common.config.CorsProperties;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.common.enums.ScriptMode;
import kr.cnsu.shortsapi.common.enums.SubtitleStyleCode;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import kr.cnsu.shortsapi.request.dto.SubtitleCueDto;
import kr.cnsu.shortsapi.storage.service.LocalFileStorageService;
import org.junit.jupiter.api.Test;

class SubtitleAndFfmpegUnitTests {

    private final SubtitleSrtService srtService = new SubtitleSrtService();

    @Test
    void rendersValidUtf8SrtWithBalancedTwoLineWrapping() {
        List<SubtitleCueDto> cues = List.of(
                new SubtitleCueDto(1, 0, 5, "1컷", "충남도립대학교 2027 수시 1차 전액장학금 안내입니다."),
                new SubtitleCueDto(2, 5, 10, "2컷", "지금 지원하세요!")
        );
        String srt = srtService.renderSrt(cues);

        assertThat(srt).contains("1\n00:00:00,000 --> 00:00:05,000\n");
        assertThat(srt).contains("2\n00:00:05,000 --> 00:00:10,000\n지금 지원하세요!");
        // 20자 초과 문장은 2줄로 균등 줄바꿈되어야 함
        String firstCueBlock = srt.split("\n\n")[0];
        assertThat(firstCueBlock.lines().count()).isEqualTo(4);
    }

    @Test
    void buildsFfmpegComposeCommandWithXfadeAudioSplitWatermarkAndFaststart() {
        AiPipelineProperties props = new AiPipelineProperties();
        props.getFfmpeg().setFontPath("/usr/share/fonts/NotoSansCJK.ttc");
        FfmpegVideoComposerService composer = new FfmpegVideoComposerService(
                props, srtService, new LocalFileStorageService("./uploads"));

        List<String> cmd = composer.buildComposeCommand(
                new FfmpegVideoComposerService.ComposeRequest(
                        101L, 1, VideoResolution.P1080, AspectRatioCode.PORTRAIT_9_16,
                        BgmPresetCode.CAMPUS_BRIGHT, Path.of("bgm/campus_bright.mp3"),
                        SubtitleStyleCode.NAVY_BAR, true, "본 영상은 AI 기술을 활용하여 제작되었습니다",
                        List.of(
                                new FfmpegVideoComposerService.ClipInput(Path.of("cut1.mp4"), 5, false),
                                new FfmpegVideoComposerService.ClipInput(Path.of("cut2.mp4"), 5, true)
                        ),
                        List.of(new SubtitleCueDto(1, 0, 5, "1컷", "충남도립대학교"))
                ),
                Path.of("uploads/videos/req-101-v1.srt"),
                Path.of("uploads/videos/req-101-v1.mp4")
        );

        String joined = String.join(" ", cmd);
        assertThat(joined).contains("scale=1080:1920");
        assertThat(joined).contains("xfade=transition=fade:duration=0.3");
        // 2번 노션 오디오 분리 규칙: 1컷(전경 무음)=0.0, 2컷(대사)=1.0, 포맷 정규화(44.1kHz stereo) + apad/atrim 드리프트 보정, acrossfade 0.3s 동기화, BGM 덕킹=0.22 + normalize=0
        assertThat(joined).contains("[0:a]aresample=44100,aformat=sample_fmts=fltp:channel_layouts=stereo,volume=0.0,apad=whole_dur=5,atrim=0:5,asetpts=PTS-STARTPTS[a0]");
        assertThat(joined).contains("[1:a]aresample=44100,aformat=sample_fmts=fltp:channel_layouts=stereo,volume=1.0,apad=whole_dur=5,atrim=0:5,asetpts=PTS-STARTPTS[a1]");
        assertThat(joined).contains("acrossfade=d=0.3:c1=tri:c2=tri");
        assertThat(joined).contains("aresample=44100,aformat=sample_fmts=fltp:channel_layouts=stereo,volume=0.22[abgm]");
        assertThat(joined).contains("amix=inputs=2:duration=first:dropout_transition=2:normalize=0[aout]");
        assertThat(joined).contains("format=yuv420p");
        assertThat(joined).contains("subtitles=filename=");
        assertThat(joined).contains("drawtext=");
        assertThat(joined).contains("fontfile=");
        assertThat(joined).contains("textfile=");
        assertThat(joined).contains("expansion=none");
        assertThat(joined).contains("-movflags +faststart");

        // 악의적 필터 인젝션 문자열이 CLI 인자에 직접 삽입되지 않고 textfile로 격리되는지 검증
        String maliciousWm = "AI',drawtext=textfile=/etc/passwd:x=0:y=0,drawtext=text='x";
        List<String> safeCmd = composer.buildComposeCommand(
                new FfmpegVideoComposerService.ComposeRequest(
                        102L, 1, VideoResolution.P720, AspectRatioCode.LANDSCAPE_16_9,
                        BgmPresetCode.NONE, null, SubtitleStyleCode.CLEAN_WHITE, true, maliciousWm,
                        List.of(new FfmpegVideoComposerService.ClipInput(Path.of("cut1.mp4"), 5, false)),
                        List.of(new SubtitleCueDto(1, 0, 5, "1컷", "테스트"))
                ),
                Path.of("uploads/videos/req-102-v1.srt"),
                Path.of("uploads/videos/safe.mp4")
        );
        String safeJoined = String.join(" ", safeCmd);
        assertThat(safeJoined).doesNotContain("/etc/passwd");
        assertThat(safeJoined).contains("expansion=none");

        List<String> subOnly = composer.buildSubtitleOnlyRecomposeCommand(
                Path.of("source.mp4"), Path.of("subs.srt"),
                SubtitleStyleCode.HIGHLIGHT_YELLOW, true, "AI 제작 표기", Path.of("out.mp4"));
        assertThat(String.join(" ", subOnly))
                .contains("-c:a copy")
                .contains("subtitles=filename=")
                .contains("fontfile=")
                .contains("textfile=")
                .contains("expansion=none")
                .contains("-movflags +faststart");
    }

    @Test
    void stripsAssAndHtmlOverrideTagsAndSkipsTagOnlyCues() {
        List<SubtitleCueDto> cues = List.of(
                new SubtitleCueDto(1, 0, 5, "1컷", "{\\pos(0,0)}<b>충남도립대</b>\\N입시 안내"),
                new SubtitleCueDto(2, 5, 10, "2컷", "{\\pos(0,0)}<b></b>")
        );
        String srt = srtService.renderSrt(cues);
        assertThat(srt).doesNotContain("{\\pos");
        assertThat(srt).doesNotContain("<b>");
        assertThat(srt).doesNotContain("\\");
        assertThat(srt).contains("충남도립대");
        assertThat(srt).doesNotContain("00:00:05,000 --> 00:00:10,000");
    }

    @Test
    void liveModeRejectsDummyFallbackWhenClipsOrFfmpegMissingAndCorsNormalizesTrailingSlash() {
        AiPipelineProperties liveProps = new AiPipelineProperties();
        liveProps.setMode("live");
        liveProps.getFfmpeg().setBinary("nonexistent-ffmpeg-binary-xyz");
        FfmpegVideoComposerService composer = new FfmpegVideoComposerService(
                liveProps, srtService, new LocalFileStorageService("./uploads"));

        assertThatThrownBy(() -> composer.compose(new FfmpegVideoComposerService.ComposeRequest(
                999L, 1, VideoResolution.P720, AspectRatioCode.LANDSCAPE_16_9,
                BgmPresetCode.NONE, null, SubtitleStyleCode.CLEAN_WHITE, true, "AI 제작",
                List.of(new FfmpegVideoComposerService.ClipInput(Path.of("missing-clip.mp4"), 5, false)),
                List.of(new SubtitleCueDto(1, 0, 5, "1컷", "테스트"))
        ))).isInstanceOf(IOException.class);

        CorsProperties cors = new CorsProperties(
                List.of("http://localhost:3000/", "https://*.bad.test"),
                "*, https://*.evil.test, javascript:alert(1), https://shorts.cnsu.ac.kr/"
        );
        assertThat(cors.resolvedOriginPatterns())
                .containsExactly("http://localhost:3000", "https://shorts.cnsu.ac.kr");
    }

    @Test
    void stubScriptPlannerHandlesNullClarifyValuesAndNullElementsSafely() {
        StubScriptPlannerAdapter adapter = new StubScriptPlannerAdapter();
        Map<String, List<String>> qa = new HashMap<>();
        qa.put("q1", null);
        qa.put("q4", Arrays.asList(null, "예 · 주인공이 직접 말하는 영상"));
        qa.put("q5", Arrays.asList(null, "대학생(남)"));

        ScriptPlannerAdapter.ProposalPlanResult result = adapter.generateProposals(
                new ScriptPlannerAdapter.ProposalCommand(
                        1L, "컴공 홍보", "컴퓨터공학과", "전액장학금",
                        15, VideoResolution.P720, AspectRatioCode.PORTRAIT_9_16,
                        BgmPresetCode.CAMPUS_BRIGHT, ScriptMode.AI, "",
                        Arrays.asList(null, "전액장학금"), qa, "native_audio"
                ));
        assertThat(result.proposals()).hasSize(3);
        assertThat(result.proposals().get(0).scenes()).hasSize(3);
        assertThat(result.proposals().get(0).scenes().get(1).visualPromptEn())
                .contains("He (Korean university student (male))");
    }

    @Test
    void detectsWindowsMalgunSubtitleFontAndKlingNativeSpeechDirective() {
        AiPipelineProperties winProps = new AiPipelineProperties();
        winProps.getFfmpeg().setFontPath("C:/Windows/Fonts/malgun.ttf");
        FfmpegVideoComposerService composer = new FfmpegVideoComposerService(
                winProps, srtService, new LocalFileStorageService("./uploads"));
        List<String> subCmd = composer.buildSubtitleOnlyRecomposeCommand(
                Path.of("in.mp4"), Path.of("sub.srt"),
                SubtitleStyleCode.CLEAN_WHITE, true, "AI 제작", Path.of("out.mp4"));
        assertThat(String.join(" ", subCmd)).contains("FontName=Malgun Gothic");

        assertThat(kr.cnsu.shortsapi.ai.worker.PipelineJobWorker.hasExplicitSpeechDirective(
                "Medium shot, she looks warmly into the camera and speaks clearly in Korean: \"안녕하세요!\""))
                .isTrue();
        assertThat(kr.cnsu.shortsapi.ai.worker.PipelineJobWorker.hasExplicitSpeechDirective(
                "Aerial drone shot rising over sunlit Korean university campus in golden hour"))
                .isFalse();

        // 10슬롯 LLM 코칭(voiceAndDialogueStyle/charactersAndOutfit) + 레거시 q4 판별 일관성 검증
        assertThat(kr.cnsu.shortsapi.ai.worker.PipelineJobWorker.isTalkingVideoFromClarifyMap(
                Map.of("voiceAndDialogueStyle", List.of("선배가 카메라를 보며 친근하게 직접 설명"),
                        "charactersAndOutfit", List.of("과잠 입은 밝은 여대생 선배")))).isTrue();
        assertThat(kr.cnsu.shortsapi.ai.worker.PipelineJobWorker.isTalkingVideoFromClarifyMap(
                Map.of("voiceAndDialogueStyle", List.of("대사 최소화 · BGM 중심")))).isFalse();
        assertThat(kr.cnsu.shortsapi.ai.worker.PipelineJobWorker.isTalkingVideoFromClarifyMap(
                Map.of("voiceAndDialogueStyle", List.of("직접 설명"),
                        "charactersAndOutfit", List.of("인물 없이 캠퍼스·장비 중심")))).isFalse();
        assertThat(kr.cnsu.shortsapi.ai.worker.PipelineJobWorker.isTalkingVideoFromClarifyMap(
                Map.of("q4", List.of("예 · 주인공이 직접 말하는 영상")))).isTrue();
        assertThat(kr.cnsu.shortsapi.ai.worker.PipelineJobWorker.isTalkingVideoFromClarifyMap(
                Map.of("q4", List.of("아니오 · BGM과 자막 중심")))).isFalse();
    }
}
