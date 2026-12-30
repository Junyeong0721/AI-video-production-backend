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
import kr.cnsu.shortsapi.ai.service.SubtitleTimingAlignerService;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.common.enums.SubtitleStyleCode;
import kr.cnsu.shortsapi.common.exception.ApiException;
import kr.cnsu.shortsapi.request.dto.SubtitleCueDto;
import kr.cnsu.shortsapi.storage.service.LocalFileStorageService;
import kr.cnsu.shortsapi.storage.service.MediaStorageService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 영상 후처리 파이프라인(BGM 프리셋 실오디오 생성, FFmpeg 썸네일·합성·클린 마스터 명령어 조립,
 * 자막 재합성 방어 처리)과 {@link MediaStorageService}의 파일 노출 보안 경계를 검증하는 순수 단위 테스트.
 *
 * <p><b>검증 대상 계약</b>:
 * <ul>
 *   <li>{@link BgmAssetResolver}: 3종 활성 프리셋의 유효한 RIFF/WAVE 루프 오디오 생성</li>
 *   <li>{@link FfmpegVideoComposerService}: 물리 파일 토큰 형식, 썸네일/클린 마스터 키 파생, 3-입력 {@code amix} 오디오 믹싱,
 *       클린 마스터의 자막/워터마크 미소각(이중 소각 방지), stub 더미 MP4에 대한 안전한 무작업 반환</li>
 *   <li>{@link LocalFileStorageService}: 공개 허용 미디어(썸네일 JPG, TTS MP3)와 차단 대상(.srt, docs/) 접근 제어</li>
 * </ul>
 * <p><b>유료 API 격리 ($0)</b>: 외부 AI/Kling API를 전혀 호출하지 않으며, JUnit {@code @TempDir} 임시 디렉토리에서
 * 로컬 파일 시스템과 FFmpeg 명령어 빌더만 직접 검증합니다.
 */
class MediaAndFfmpegPipelineTests {

    /**
     * {@code NONE} 프리셋은 {@code null}을 반환하고, 나머지 3종 활성 BGM 프리셋은 각각
     * 100KB 이상의 유효한 RIFF/WAVE 헤더를 가진 루프 WAV 파일로 생성·해석되는지 검증한다.
     */
    @Test
    void bgmAssetResolverGeneratesValidLoopWavForAllActivePresets(@TempDir Path tempDir) throws Exception {
        AiPipelineProperties props = new AiPipelineProperties();
        MediaStorageService storage = new LocalFileStorageService(tempDir.toString());
        BgmAssetResolver resolver = new BgmAssetResolver(props, storage, new tools.jackson.databind.ObjectMapper());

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

        // v2.36: 같은 '밝은 캠퍼스' 분위기여도 서로 다른 시나리오/프롬프트면 서로 다른 음악 프롬프트·WAV가 생성되어야 함
        var techReq = new BgmAssetResolver.BgmCompositionRequest(
                901L, 1, BgmPresetCode.CAMPUS_BRIGHT,
                "컴퓨터공학과 AI 코딩 실습실 투어", "컴퓨터공학과", "AI·IoT 실무 프로젝트 소개", 30, List.of());
        var twistReq = new BgmAssetResolver.BgmCompositionRequest(
                902L, 1, BgmPresetCode.CAMPUS_BRIGHT,
                "여기선 등록금이 0원? — 반전 스토리", "입학홍보처", "등록금 고민에서 전액장학금 반전", 30, List.of());
        String techPrompt = BgmAssetResolver.composeMusicPrompt(techReq);
        String twistPrompt = BgmAssetResolver.composeMusicPrompt(twistReq);
        assertThat(techPrompt).contains("no vocals").contains("tech synth");
        assertThat(twistPrompt).contains("no vocals").contains("hopeful reveal");
        assertThat(techPrompt).isNotEqualTo(twistPrompt);

        Path techWav = resolver.resolveForRequest(techReq);
        Path twistWav = resolver.resolveForRequest(twistReq);
        assertThat(techWav).isNotNull();
        assertThat(twistWav).isNotNull();
        assertThat(Files.readAllBytes(techWav)).isNotEqualTo(Files.readAllBytes(twistWav));

        // v2.36: MusicGen SSRF 가드 검증 (루프백 허용, 메타데이터·외부 호스트·userinfo 차단)
        assertThat(BgmAssetResolver.isAllowedInternalBgmApiUri(java.net.URI.create("http://127.0.0.1:8001/generate"))).isTrue();
        assertThat(BgmAssetResolver.isAllowedInternalBgmApiUri(java.net.URI.create("http://169.254.169.254/latest/meta-data"))).isFalse();
        assertThat(BgmAssetResolver.isAllowedInternalBgmApiUri(java.net.URI.create("http://user@127.0.0.1:8001/generate"))).isFalse();
        assertThat(BgmAssetResolver.isAllowedInternalBgmApiUri(java.net.URI.create("https://evil.example.com/generate"))).isFalse();
    }

    /**
     * FFmpeg 합성 서비스의 핵심 유틸리티와 필터 그래프 조립 계약을 한 번에 검증한다.
     *
     * <p>불변 조건:
     * <ul>
     *   <li>물리 파일 토큰({@code yyyyMMddHHmmss_16hex}), 썸네일(.jpg)/클린 마스터(-raw.mp4) 스토리지 키 파생 규칙</li>
     *   <li>24바이트 stub 더미 MP4에 자막 재합성 요청 시 예외 없이 {@code Optional.empty()}를 반환하고 임시 SRT를 남기지 않음</li>
     *   <li>TTS+BGM+원본 오디오 3-입력 {@code amix(normalize=0)} 필터와 볼륨 비율(TTS 1.0 / BGM 0.22) 정확성</li>
     *   <li>클린 마스터 명령에는 {@code subtitles=}/{@code drawtext=}가 절대 포함되지 않아 추후 자막 재합성 시 이중 소각을 방지</li>
     * </ul>
     */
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

        List<String> smartThumbCmd = composer.buildSmartThumbnailCommand(
                tempDir.resolve("in.mp4"), tempDir.resolve("out.jpg"));
        assertThat(smartThumbCmd).contains(
                "-ss", "00:00:00.5", "-vf", "fps=10,scale='min(720,iw)':-2,thumbnail=n=25", "-frames:v", "1", "-q:v", "4");

        // 중첩 HTML/ASS 태그 우회(<<>font size="999">) 및 유니코드 전각 공백 화자명 정규화 검증 (v2.35)
        String srt = srtService.renderSrt(List.of(
                new SubtitleCueDto(1, 0.0, 4.0, "1컷", "<<>font size=\"999\">{\\fs80}충남도립대 안내", "\u3000")));
        String cueBody = srt.lines().skip(2).reduce("", (a, b) -> a + " " + b);
        assertThat(cueBody)
                .doesNotContain("<")
                .doesNotContain(">")
                .doesNotContain("{")
                .doesNotContain("}")
                .doesNotContain("\\")
                .contains("충남도립대 안내");
        assertThat(SubtitleCueDto.normalizeSpeaker("\u3000\u00A0")).isNull();
        assertThat(SubtitleCueDto.normalizeSpeaker("{\\fs99}선배\n학생")).isEqualTo("선배 학생");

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
        assertThat(filterArg).contains("volume=0.30,afade=t=in:st=0:d=0.35,afade=t=out:");
        assertThat(filterArg).contains("curve=qsin[abgm_pre]");
        assertThat(filterArg).contains("sidechaincompress=threshold=0.035:ratio=2.6:attack=40:release=550:makeup=1[abgm]");
        assertThat(filterArg).contains("[aspeech][abgm]amix=inputs=2:duration=first:dropout_transition=2:normalize=0[amixed]");
        assertThat(filterArg).contains("[amixed]loudnorm=I=-16:TP=-2.0:LRA=11,alimiter=limit=0.82:level=disabled:attack=5:release=50[aout]");
        assertThat(ttsMixCmd).contains("192k");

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
        assertThat(cleanFilter).contains("amix=inputs=2:duration=first:dropout_transition=2:normalize=0[amixed]");
        assertThat(cleanFilter).contains("[amixed]loudnorm=I=-16:TP=-2.0:LRA=11,alimiter=limit=0.82:level=disabled:attack=5:release=50[aout]");

        // v1.0: bgmPreset=NONE 다중 클립(5초 부분 재생성) 합성 시 비발화 컷도 Kling 네이티브 오디오를 음소거하지 않고
        // 0.3초 acrossfade + dynaudnorm으로 컷 경계 음량 편차를 평탄화하는지 검증
        List<String> partialRegenNativeCmd = composer.buildCleanMasterCommand(
                new FfmpegVideoComposerService.ComposeRequest(
                        77L, 2,
                        kr.cnsu.shortsapi.common.enums.VideoResolution.P720,
                        kr.cnsu.shortsapi.common.enums.AspectRatioCode.LANDSCAPE_16_9,
                        BgmPresetCode.NONE,
                        null,
                        null,
                        SubtitleStyleCode.CLEAN_WHITE,
                        true, "AI 제작 표기",
                        List.of(
                                new FfmpegVideoComposerService.ClipInput(tempDir.resolve("c1.mp4"), 5, false),
                                new FfmpegVideoComposerService.ClipInput(tempDir.resolve("c2.mp4"), 5, true)
                        ),
                        List.of(
                                new SubtitleCueDto(1, 0, 5, "1컷", "충남도립대 오프닝"),
                                new SubtitleCueDto(2, 5, 10, "2컷", "부분 재생성 테스트")
                        )
                ),
                tempDir.resolve("out-partial-raw.mp4")
        );
        // bgmPreset=NONE 다중 클립(5초 부분 재생성) 합성 시 비발화 컷도 Kling 네이티브 오디오를 음소거하지 않고
        // 대사 비겹침 concat + dynaudnorm으로 컷 경계 음량 편차를 평탄화하는지 검증
        String partialFilter = partialRegenNativeCmd.get(partialRegenNativeCmd.indexOf("-filter_complex") + 1);
        assertThat(partialFilter).contains("concat=n=2:v=1:a=0[vbase]");
        assertThat(partialFilter).contains("concat=n=2:v=0:a=1");
        assertThat(partialFilter).contains("dynaudnorm=f=150:g=15:m=4:p=0.9[amixed]");
        assertThat(partialFilter).contains("[amixed]loudnorm=I=-16:TP=-2.0:LRA=11,alimiter=limit=0.82:level=disabled:attack=5:release=50[aout]");
        assertThat(partialFilter).doesNotContain("volume=0.0");

        // v1.0.1: 공식 엔딩카드 필터그래프는 FFmpeg 4.4 xfade 75프레임 드롭을 막기 위해
        // fade-out + fade-in/out + concat(v/a) + anullsrc + 안전 리미터를 사용한다.
        String endingFc = invokeEndingCardFilter(composer, tempDir, true);
        assertThat(endingFc)
                .contains("fade=t=out:st=29.69:d=0.35[vmain]")
                .contains("fade=t=in:st=0:d=0.35,fade=t=out:st=2.15:d=0.35,setpts=PTS-STARTPTS[vcard]")
                .contains("[vmain][vcard]concat=n=2:v=1:a=0[vout]")
                .contains("anullsrc=r=44100:cl=stereo,atrim=0:2.50")
                .contains("[amain][acard]concat=n=2:v=0:a=1,alimiter=limit=0.84:level=disabled:attack=5:release=50[aout]")
                .doesNotContain("xfade=")
                .doesNotContain("aevalsrc=");

        String silentEndingFc = invokeEndingCardFilter(composer, tempDir, false);
        assertThat(silentEndingFc)
                .contains("[vmain][vcard]concat=n=2:v=1:a=0[vout]")
                .contains("anullsrc=r=44100:cl=stereo,atrim=0:32.54")
                .doesNotContain("xfade=");
    }

    private static String invokeEndingCardFilter(FfmpegVideoComposerService composer, Path tempDir, boolean hasAudio) {
        try {
            var m = FfmpegVideoComposerService.class.getDeclaredMethod(
                    "buildEndingCardFilterComplex",
                    int.class, int.class, double.class, double.class, double.class, double.class,
                    boolean.class, int.class, int.class, int.class, int.class, int.class, String.class,
                    Path.class, Path.class, Path.class, Path.class,
                    int.class, int.class, int.class, int.class,
                    boolean.class, Path.class);
            m.setAccessible(true);
            return (String) m.invoke(composer,
                    1280, 720, 30.04, 2.5, 0.35, 29.69,
                    hasAudio, 70, 47, 538, 205, 4, "",
                    tempDir.resolve("b.txt"), tempDir.resolve("h.txt"),
                    tempDir.resolve("s.txt"), tempDir.resolve("c.txt"),
                    22, 45, 24, 19,
                    false, null);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * 공개 미디어 조회 엔드포인트가 사용하는 {@link MediaStorageService#loadFile}이
     * 영상 썸네일({@code image/jpeg})과 TTS 오디오({@code audio/mpeg})는 정상 허용하면서,
     * 내부용 자막 파일({@code .srt})과 문서 디렉토리({@code docs/}) 직접 열람은 {@link ApiException}으로 차단하는지 검증한다.
     */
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

    /**
     * v2.34 Tier 1a 로컬/Docker GPU Whisper HTTP 서버({@code APP_WHISPER_API_URL}) 연동을 검증한다.
     * - 루프백 모의 HTTP 서버의 {@code /health} 프로브 통과 및 {@code whisper-gpu} 모드 판정
     * - {@code /inference} 멀티파트 업로드 → {@code verbose_json} 세그먼트 정렬·환각 필터링·화자 보존
     * - 외부 공개 도메인({@code https://evil.example.com/inference})에 대한 SSRF 차단
     */
    @Test
    void whisperHttpApiAlignsSubtitlesAndRejectsExternalSsrfHosts(@TempDir Path tempDir) throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/health", exchange -> {
                byte[] ok = "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, ok.length);
                try (var os = exchange.getResponseBody()) {
                    os.write(ok);
                }
            });
            server.createContext("/inference", exchange -> {
                String json = """
                        {
                          "language": "korean",
                          "segments": [
                            {"id": 0, "start": 1.2, "end": 4.6, "text": "충남도립대학교 등록금 0원 혜택"},
                            {"id": 1, "start": 4.8, "end": 5.2, "text": "[구독 좋아요]"},
                            {"id": 2, "start": 5.4, "end": 9.1, "text": "컴퓨터공학과에서 미래를 코딩하세요"}
                          ]
                        }
                        """;
                byte[] body = json.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
                exchange.sendResponseHeaders(200, body.length);
                try (var os = exchange.getResponseBody()) {
                    os.write(body);
                }
            });
            server.start();
            int port = server.getAddress().getPort();

            AiPipelineProperties props = new AiPipelineProperties();
            props.getFfmpeg().setAutoAlignSubtitles(true);
            props.getFfmpeg().setWhisperUseGpu(true);
            props.getFfmpeg().setWhisperApiUrl("http://127.0.0.1:" + port + "/inference");

            MediaStorageService storage = new LocalFileStorageService(tempDir.toString());
            FfmpegVideoComposerService stubComposer = new FfmpegVideoComposerService(props, new SubtitleSrtService(), storage) {
                @Override
                public boolean isFfmpegAvailable() {
                    return true;
                }

                @Override
                public double probeClipDurationSec(Path clipPath, int fallbackSec) {
                    return 10.0;
                }
            };

            SubtitleTimingAlignerService aligner = new SubtitleTimingAlignerService(
                    props, stubComposer, new tools.jackson.databind.ObjectMapper());

            assertThat(aligner.isWhisperApiReady()).isTrue();
            assertThat(aligner.isWhisperModelReady()).isTrue();
            assertThat(aligner.describeActiveMode()).isEqualTo("whisper-gpu");

            Path wav = tempDir.resolve("sample.wav");
            Files.write(wav, new byte[1024]);
            List<SubtitleCueDto> planned = List.of(
                    new SubtitleCueDto(1, 0.0, 5.0, "1컷", "충남도립대학교 등록금 0원 혜택", "선배"),
                    new SubtitleCueDto(2, 5.0, 10.0, "2컷", "컴퓨터공학과에서 미래를 코딩하세요", "수험생")
            );

            var result = aligner.alignCuesToSingleMedia(wav, planned, 10);
            assertThat(result.method()).isEqualTo("whisper-gpu");
            assertThat(result.detectedSegments()).isEqualTo(2); // 환각 세그먼트([구독 좋아요]) 제외 확인
            assertThat(result.cues()).hasSize(2);
            assertThat(result.cues().get(0).startSec()).isCloseTo(1.2, org.assertj.core.data.Offset.offset(0.15));
            assertThat(result.cues().get(0).speaker()).isEqualTo("선배");
            assertThat(result.cues().get(1).speaker()).isEqualTo("수험생");
            assertThat(result.speechQaNote()).contains("교명 발음 정상");

            // 외부 공개 도메인 · 10.attacker.example · 10진/16진 IPv4 · userinfo · 링크로컬(169.254.169.254) SSRF 전면 차단 검증
            for (String blocked : List.of(
                    "https://evil.example.com/inference",
                    "http://10.attacker.example/inference",
                    "http://192.168.attacker.example/inference",
                    "http://2852039166/inference",
                    "http://0xa9fea9fe/inference",
                    "http://user@127.0.0.1:" + port + "/inference",
                    "http://169.254.169.254/latest/meta-data")) {
                props.getFfmpeg().setWhisperApiUrl(blocked);
                assertThat(aligner.isWhisperApiReady()).as("SSRF blocked: " + blocked).isFalse();
            }
        } finally {
            server.stop(0);
        }
    }
}
