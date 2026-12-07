package kr.cnsu.shortsapi.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.ai.service.FfmpegVideoComposerService;
import kr.cnsu.shortsapi.ai.service.SubtitleSrtService;
import kr.cnsu.shortsapi.common.config.CorsProperties;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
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
        // 2번 노션 오디오 분리 규칙: 1컷(전경 무음)=0.0, 2컷(대사)=1.0, acrossfade 0.3s 동기화, BGM 덕킹=0.22
        assertThat(joined).contains("[0:a]volume=0.0[a0]");
        assertThat(joined).contains("[1:a]volume=1.0[a1]");
        assertThat(joined).contains("acrossfade=d=0.3:c1=tri:c2=tri");
        assertThat(joined).contains("volume=0.22[abgm]");
        assertThat(joined).contains("subtitles=");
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
    void liveModeRejectsDummyFallbackWhenClipsOrFfmpegMissingAndCorsFiltersWildcards() {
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
                List.of("http://localhost:3000"),
                "*, https://*.evil.test, javascript:alert(1), https://shorts.cnsu.ac.kr"
        );
        assertThat(cors.resolvedOriginPatterns())
                .containsExactly("http://localhost:3000", "https://shorts.cnsu.ac.kr");
    }
}
