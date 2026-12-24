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

        // 2) Phase 3C MMAudio Foley 트랙이 원음 존재 시 극도로 절제된 volume=0.07 + highpass=180/lowpass=5500 + 부드러운 페이드로 믹싱됨
        assertThat(fc).contains("highpass=f=180,lowpass=f=5500");
        assertThat(fc).contains("volume=0.07");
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

    @Test
    void smartFoleyGatingSkipsTalkingCommercialsByDefaultAndEnablesBrollOrExplicitOptIn() {
        AiPipelineProperties props = new AiPipelineProperties();
        props.getTvcf().setFoleyEnabled(true);
        MediaStorageService storage = new LocalFileStorageService(tempDir.toString());
        FfmpegVideoComposerService composer = new FfmpegVideoComposerService(
                props, new SubtitleSrtService(), new SubtitleAssGeneratorService(props, storage), storage, null);
        TvcfMotionOrchestratorService orch = new TvcfMotionOrchestratorService(
                props, composer, new SfxLibraryService(props, storage), storage, new ObjectMapper());

        // 토킹 TVCF(hasSpokenCues=true)에서는 기본 자동 생략 → 스튜디오 클린 음성 + 0% 바람 히스 보존!
        assertThat(orch.shouldApplyMmaudioFoley(Map.of(), true)).isFalse();
        // 비발화 B-roll(hasSpokenCues=false)에서는 RTX 4090 MMAudio mode=visual 자동 활성화!
        assertThat(orch.shouldApplyMmaudioFoley(Map.of(), false)).isTrue();
        // 명시적 사용자 오버라이드(foleyEnabled=true/false)는 최우선 존중!
        assertThat(orch.shouldApplyMmaudioFoley(Map.of("foleyEnabled", true), true)).isTrue();
        assertThat(orch.shouldApplyMmaudioFoley(Map.of("foleyEnabled", false), false)).isFalse();

        // v4.0.2 공모전 헤드라인 추출기 — 미완성 조건절('대학 가면') 차단 & 조리/셰프 연속 중복 분리
        assertThat(TvcfMotionOrchestratorService.extractTvcfAdHeadline("대학 가면 알바만 할 줄 알았죠?", null, "컴공", 0))
                .isEqualTo("등록금 걱정?");
        assertThat(TvcfMotionOrchestratorService.extractTvcfAdHeadline("내 3D 게임에 올인!", null, "컴공", 2))
                .isEqualTo("3D 게임 올인");
        assertThat(TvcfMotionOrchestratorService.extractTvcfAdHeadline("내신 때문에 꿈을 접을 뻔했죠?", null, "호텔조리", 0))
                .isEqualTo("면접 80% 선발");
        assertThat(TvcfMotionOrchestratorService.extractTvcfAdHeadline("등록금 0원, 호텔 키친에서 실습해요!", null, "호텔조리", 1))
                .isEqualTo("호텔급 키친");
        assertThat(TvcfMotionOrchestratorService.extractTvcfAdHeadline("매일 셰프와 함께요!", null, "호텔조리", 2))
                .isEqualTo("셰프 실전 수업");
        // v4.1.2 소방·실전·팀워크 헤드라인 정제 (미완성 어간 '누군가 지키'/'실전 배우고'/'팀과 실제' 원천 차단)
        assertThat(TvcfMotionOrchestratorService.extractTvcfAdHeadline("누군가를 지키는 일?", null, "소방안전관리학과", 0))
                .isEqualTo("지키는 히어로?");
        assertThat(TvcfMotionOrchestratorService.extractTvcfAdHeadline("실전에서 배우고 성장해요!", null, "소방안전관리학과", 1))
                .isEqualTo("실전 현장 교육");
        assertThat(TvcfMotionOrchestratorService.extractTvcfAdHeadline("우리 팀과 함께 실제 훈련을 받으세요!", null, "소방안전관리학과", 2))
                .isEqualTo("팀워크 실전 훈련");
    }

    @Test
    void sceneCutDetectorPreservesExactDynamic3sVisualCutsAndParsesShowinfoMatteCoverage() {
        // v3.1: #36 실측 패턴 — FFmpeg가 정확히 2개의 가변 컷([3.00, 9.08])을 감지했을 때 5.01로 덮어쓰지 않고 3.00을 그대로 보존!
        List<Double> aligned = SceneCutDetectorService.alignRawCutsToExpectedBoundaries(
                List.of(3.00, 9.08), 15.04, 3);
        assertThat(aligned).containsExactly(3.00, 9.08);

        // 후보가 3개 이상일 때도 v3.0 동적 기준점(3.0s, 9.0s)으로 스냅
        List<Double> alignedMulti = SceneCutDetectorService.alignRawCutsToExpectedBoundaries(
                List.of(2.96, 6.40, 9.12), 15.0, 3);
        assertThat(alignedMulti).containsExactly(2.96, 9.12);

        // RVM 매트 상단 중앙 가림률 파싱 (mean:[68 128 128] -> 68/255 ≈ 0.266 >= 0.16 -> front_side 전환 대상)
        double coverCloseUp = FfmpegVideoComposerService.parseShowinfoMeanY(
                "[Parsed_showinfo_1] n:0 pts:0 mean:[68 128 128] stdev:[90.2 0 0]");
        double coverWide = FfmpegVideoComposerService.parseShowinfoMeanY(
                "[Parsed_showinfo_1] n:0 pts:0 mean:[8 128 128] stdev:[12.1 0 0]");
        assertThat(coverCloseUp).isGreaterThan(0.20);
        assertThat(coverWide).isLessThan(0.05);
    }
}
