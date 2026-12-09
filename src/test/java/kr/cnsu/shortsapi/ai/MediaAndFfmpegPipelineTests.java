package kr.cnsu.shortsapi.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.ai.service.BgmAssetResolver;
import kr.cnsu.shortsapi.ai.service.FfmpegVideoComposerService;
import kr.cnsu.shortsapi.ai.service.SubtitleSrtService;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.common.enums.SubtitleStyleCode;
import kr.cnsu.shortsapi.common.exception.ApiException;
import kr.cnsu.shortsapi.request.dto.SubtitleCueDto;
import kr.cnsu.shortsapi.storage.service.LocalFileStorageService;
import kr.cnsu.shortsapi.storage.service.MediaStorageService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * BGM 프리셋 실오디오 생성, 썸네일 추출 명령, 자막 재합성, MediaStorageService 보안 경계 단위 테스트.
 */
class MediaAndFfmpegPipelineTests {

    @Test
    void bgmAssetResolverGeneratesValidLoopWavForAllActivePresets(@TempDir Path tempDir) throws Exception {
        AiPipelineProperties props = new AiPipelineProperties();
        MediaStorageService storage = new LocalFileStorageService(tempDir.toString());
        BgmAssetResolver resolver = new BgmAssetResolver(props, storage);

        assertThat(resolver.resolve(BgmPresetCode.NONE)).isNull();
        assertThat(resolver.countReadyPresets()).isEqualTo(3);

        for (BgmPresetCode preset : List.of(
                BgmPresetCode.CAMPUS_BRIGHT, BgmPresetCode.ACOUSTIC_CALM, BgmPresetCode.TRENDY_BEAT)) {
            Path wavPath = resolver.resolve(preset);
            assertThat(wavPath).isNotNull();
            assertThat(Files.isRegularFile(wavPath)).isTrue();
            byte[] header = Files.readAllBytes(wavPath);
            assertThat(header.length).isGreaterThan(100_000);
            assertThat(new String(header, 0, 4, StandardCharsets.US_ASCII)).isEqualTo("RIFF");
            assertThat(new String(header, 8, 4, StandardCharsets.US_ASCII)).isEqualTo("WAVE");
        }
    }

    @Test
    void thumbnailCommandAndSubtitleRecomposeHandleStubPlaceholderSafely(@TempDir Path tempDir) throws Exception {
        AiPipelineProperties props = new AiPipelineProperties();
        MediaStorageService storage = new LocalFileStorageService(tempDir.toString());
        SubtitleSrtService srtService = new SubtitleSrtService();
        FfmpegVideoComposerService composer = new FfmpegVideoComposerService(props, srtService, storage);

        assertThat(FfmpegVideoComposerService.newPhysicalMediaToken())
                .matches("^\\d{14}_[0-9a-f]{16}$");
        assertThat(FfmpegVideoComposerService.extractThumbnailKey("videos/abc123.mp4"))
                .isEqualTo("videos/abc123.jpg");
        assertThat(FfmpegVideoComposerService.extractThumbnailKey("videos/abc123.srt"))
                .isNull();
        assertThat(FfmpegVideoComposerService.extractRawMasterKey("videos/abc123.mp4"))
                .isEqualTo("videos/abc123-raw.mp4");
        assertThat(FfmpegVideoComposerService.extractRawMasterKey("videos/abc123-raw.mp4"))
                .isEqualTo("videos/abc123-raw.mp4");

        List<String> thumbCmd = composer.buildThumbnailCommand(
                tempDir.resolve("in.mp4"), tempDir.resolve("out.jpg"), "00:00:01");
        assertThat(thumbCmd).contains("-ss", "00:00:01", "-vframes", "1", "-q:v", "4");

        // 24바이트 Stub MP4에 대해서는 Optional.empty() 반환 및 임시 .srt 미잔류 확인 (공용 req-77-v1.srt는 서비스 TX 커밋 후 갱신)
        byte[] stubMp4 = new byte[24];
        storage.storeBytes("videos/stubtest.mp4", stubMp4);
        var result = composer.recomposeSubtitlesOnly(
                77L, 1, "videos/stubtest.mp4", SubtitleStyleCode.CLEAN_WHITE,
                true, "AI 제작 표기",
                List.of(new SubtitleCueDto(1, 0, 5, "1컷", "충남도립대 자막 수정 테스트"))
        );
        assertThat(result).isEmpty();
        assertThat(storage.exists("videos/req-77-v1.srt")).isFalse();

        var diag = composer.inspectRuntime();
        assertThat(diag.binary()).isEqualTo("ffmpeg");
        assertThat(diag.fontPath()).isNotBlank();

        // TTS 내레이션 트랙 + BGM 3-입력 amix(normalize=0) 명령 생성 검증
        List<String> ttsMixCmd = composer.buildComposeCommand(
                new FfmpegVideoComposerService.ComposeRequest(
                        77L, 1,
                        kr.cnsu.shortsapi.common.enums.VideoResolution.P720,
                        kr.cnsu.shortsapi.common.enums.AspectRatioCode.PORTRAIT_9_16,
                        BgmPresetCode.CAMPUS_BRIGHT,
                        tempDir.resolve("bgm.wav"),
                        tempDir.resolve("tts.mp3"),
                        SubtitleStyleCode.CLEAN_WHITE,
                        true, "AI 제작 표기",
                        List.of(new FfmpegVideoComposerService.ClipInput(tempDir.resolve("c1.mp4"), 5, false)),
                        List.of(new SubtitleCueDto(1, 0, 5, "1컷", "안내 자막"))
                ),
                tempDir.resolve("sub.srt"),
                tempDir.resolve("wm.txt"),
                tempDir.resolve("out.mp4")
        );
        String filterArg = ttsMixCmd.get(ttsMixCmd.indexOf("-filter_complex") + 1);
        assertThat(ttsMixCmd).contains(tempDir.resolve("tts.mp3").toString());
        assertThat(filterArg).contains("[2:a]aresample=44100,aformat=sample_fmts=fltp:channel_layouts=stereo,volume=1.0[atts]");
        assertThat(filterArg).contains("[1:a]aresample=44100,aformat=sample_fmts=fltp:channel_layouts=stereo,volume=0.22[abgm]");
        assertThat(filterArg).contains("amix=inputs=3:duration=first:dropout_transition=2:normalize=0[aout]");

        // 클린 마스터(-raw.mp4) 명령은 subtitles/drawtext 소각을 포함하지 않아 자막 재합성 시 이중 소각 방지
        List<String> cleanCmd = composer.buildCleanMasterCommand(
                new FfmpegVideoComposerService.ComposeRequest(
                        77L, 1,
                        kr.cnsu.shortsapi.common.enums.VideoResolution.P720,
                        kr.cnsu.shortsapi.common.enums.AspectRatioCode.PORTRAIT_9_16,
                        BgmPresetCode.CAMPUS_BRIGHT,
                        tempDir.resolve("bgm.wav"),
                        null,
                        SubtitleStyleCode.CLEAN_WHITE,
                        true, "AI 제작 표기",
                        List.of(new FfmpegVideoComposerService.ClipInput(tempDir.resolve("c1.mp4"), 5, false)),
                        List.of(new SubtitleCueDto(1, 0, 5, "1컷", "안내 자막"))
                ),
                tempDir.resolve("out-raw.mp4")
        );
        String cleanFilter = cleanCmd.get(cleanCmd.indexOf("-filter_complex") + 1);
        assertThat(cleanFilter).doesNotContain("subtitles=");
        assertThat(cleanFilter).doesNotContain("drawtext=");
        assertThat(cleanFilter).contains("amix=inputs=2:duration=first:dropout_transition=2:normalize=0[aout]");
    }

    @Test
    void mediaStorageAllowsVideoThumbnailsAndTtsMp3WhileBlockingDocsAndSrt(@TempDir Path tempDir) {
        MediaStorageService storage = new LocalFileStorageService(tempDir.toString());
        storage.storeBytes("videos/thumb123.jpg", new byte[] { (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0x00 });
        storage.storeBytes("videos/tts-abc.mp3", "ID3audio".getBytes(StandardCharsets.UTF_8));
        storage.storeBytes("videos/secret.srt", "1\n00:00:00,000 --> 00:00:05,000\nhi".getBytes(StandardCharsets.UTF_8));
        storage.storeBytes("docs/private.txt", "confidential".getBytes(StandardCharsets.UTF_8));

        var thumb = storage.loadFile("videos", "thumb123.jpg");
        assertThat(thumb.mediaType().toString()).isEqualTo("image/jpeg");

        var tts = storage.loadFile("videos", "tts-abc.mp3");
        assertThat(tts.mediaType().toString()).isEqualTo("audio/mpeg");

        assertThatThrownBy(() -> storage.loadFile("videos", "secret.srt"))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> storage.loadFile("docs", "private.txt"))
                .isInstanceOf(ApiException.class);

        var usage = storage.inspectUsage();
        assertThat(usage.backend()).isEqualTo("local");
        assertThat(usage.uploadsBytes()).isGreaterThan(0L);
    }
}
