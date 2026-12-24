package kr.cnsu.shortsapi.ai.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.common.enums.CinemaColorLook;
import kr.cnsu.shortsapi.common.enums.SubtitleStyleCode;
import kr.cnsu.shortsapi.common.enums.TvcfTemplateCode;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import kr.cnsu.shortsapi.storage.service.LocalFileStorageService;
import kr.cnsu.shortsapi.storage.service.MediaStorageService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

/**
 * v3.0 시네마 마스터링 · 방송 성우 EQ · 가변 상업 리듬 · 첫 2초 인물 훅 · 1080p CAS 업스케일 · MMAudio Foley 믹스 단위 검증 ($0).
 */
class V30CinemaMasteringTests {

    @TempDir
    Path tempDir;

    @Test
    void cinemaColorLookMapsTemplateDefaultsAndFilters() {
        assertThat(CinemaColorLook.defaultFor(TvcfTemplateCode.CINEMA_TRAILER)).isEqualTo(CinemaColorLook.CINEMA_2383);
        assertThat(CinemaColorLook.defaultFor(TvcfTemplateCode.NEON_POP)).isEqualTo(CinemaColorLook.VIBRANT_POP);
        assertThat(CinemaColorLook.defaultFor(TvcfTemplateCode.STUDIO_FRAME)).isEqualTo(CinemaColorLook.CLEAN_CAMPUS);
        assertThat(CinemaColorLook.CLEAN_CAMPUS.isActive()).isTrue();
        assertThat(CinemaColorLook.CLEAN_CAMPUS.getFfmpegFilter()).contains("colorbalance=").contains("noise=alls=3");
        assertThat(CinemaColorLook.NONE.isActive()).isFalse();
        assertThat(CinemaColorLook.from("warm_golden")).isEqualTo(CinemaColorLook.WARM_GOLDEN);
    }

    @Test
    void ffmpegTvcfCompositeAppliesColorGradeAndCasBeforeOverlaySplitAndMixesFoley() throws Exception {
        AiPipelineProperties props = new AiPipelineProperties();
        MediaStorageService storage = new LocalFileStorageService(tempDir.toString());
        FfmpegVideoComposerService composer = new FfmpegVideoComposerService(
                props, new SubtitleSrtService(), new SubtitleAssGeneratorService(props, storage), storage, null);

        Path raw = tempDir.resolve("raw.mp4");
        Path behind = tempDir.resolve("behind.webm");
        Path matte = tempDir.resolve("matte.mp4");
        Path front = tempDir.resolve("front.webm");
        Path foley = tempDir.resolve("foley.wav");
        Path out = tempDir.resolve("out.mp4");
        Files.write(raw, new byte[16]); // stub <=256B so clipHasAudioStream returns true
        Files.write(behind, new byte[16]);
        Files.write(matte, new byte[16]);
        Files.write(front, new byte[16]);
        Files.write(foley, new byte[1024]); // >256B so isRealMediaSize returns true

        List<String> cmd = composer.buildTvcfLayerCompositeCommand(
                raw, behind, matte, front, null, SubtitleStyleCode.CINEMA_WHITE, null,
                List.of(), null, CinemaColorLook.WARM_GOLDEN, true, foley, 1920, 1080, out);

        String fc = cmd.get(cmd.indexOf("-filter_complex") + 1);
        // 1) 1080p CAS 샤프닝 + 시네마 색보정이 split=2[vbg][vfgsrc] 직전 [0:v]에만 적용되어 타이포/자막을 오염시키지 않음
        int casPos = fc.indexOf("cas=strength=0.30");
        int gradePos = fc.indexOf("colorbalance=");
        int splitPos = fc.indexOf("split=2[vbg][vfgsrc]");
        assertThat(casPos).isGreaterThan(0);
        assertThat(gradePos).isGreaterThan(casPos);
        assertThat(splitPos).isGreaterThan(gradePos);

        // 2) Phase 3C MMAudio Foley 트랙이 volume=0.20 + highpass/lowpass + 부드러운 페이드로 믹싱됨
        assertThat(fc).contains("highpass=f=120,lowpass=f=9000");
        assertThat(fc).contains("volume=0.20");
        assertThat(fc).contains("[afoley]");
        assertThat(fc).contains("amix=inputs=2");
    }

    @Test
    void ffmpegPipelineAppliesBroadcastVoiceMasteringEq() throws Exception {
        AiPipelineProperties props = new AiPipelineProperties();
        MediaStorageService storage = new LocalFileStorageService(tempDir.toString());
        FfmpegVideoComposerService composer = new FfmpegVideoComposerService(
                props, new SubtitleSrtService(), new SubtitleAssGeneratorService(props, storage), storage, null);

        Path clip = tempDir.resolve("clip.mp4");
        Files.write(clip, new byte[16]);
        var req = new FfmpegVideoComposerService.ComposeRequest(
                1L, 1, VideoResolution.P720, AspectRatioCode.LANDSCAPE_16_9,
                BgmPresetCode.NONE, null, null, SubtitleStyleCode.CINEMA_WHITE,
                false, "", List.of(new FfmpegVideoComposerService.ClipInput(clip, 15, true)), List.of());

        List<String> cmd = composer.buildCleanMasterCommand(req, tempDir.resolve("master.mp4"));
        String joined = String.join(" ", cmd);
        assertThat(joined).contains("highpass=f=85");
        assertThat(joined).contains("equalizer=f=2800");
        assertThat(joined).contains("equalizer=f=6800");
        assertThat(joined).contains("acompressor=threshold=-18dB");
    }

    @Test
    void orchestratorResolvesColorLookFromOverrideOrTemplateDefault() {
        AiPipelineProperties props = new AiPipelineProperties();
        MediaStorageService storage = new LocalFileStorageService(tempDir.toString());
        FfmpegVideoComposerService composer = new FfmpegVideoComposerService(
                props, new SubtitleSrtService(), new SubtitleAssGeneratorService(props, storage), storage, null);
        TvcfMotionOrchestratorService orch = new TvcfMotionOrchestratorService(
                props, composer, new SfxLibraryService(props, storage), storage, new ObjectMapper());

        assertThat(orch.resolveEffectiveColorLook(TvcfTemplateCode.CINEMA_TRAILER, Map.of()))
                .isEqualTo(CinemaColorLook.CINEMA_2383);
        assertThat(orch.resolveEffectiveColorLook(TvcfTemplateCode.STUDIO_FRAME, Map.of("colorLook", "warm_golden")))
                .isEqualTo(CinemaColorLook.WARM_GOLDEN);
        assertThat(orch.resolveEffectiveColorLook(TvcfTemplateCode.NEON_POP, Map.of("colorLook", "none")))
                .isEqualTo(CinemaColorLook.NONE);
    }
}
