package kr.cnsu.shortsapi;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import kr.cnsu.shortsapi.ai.adapter.KlingNativeAudioAdapter;
import kr.cnsu.shortsapi.ai.adapter.LiveVideoGeneratorAdapter;
import kr.cnsu.shortsapi.ai.adapter.SupertonicTtsAdapter;
import kr.cnsu.shortsapi.ai.adapter.TtsSynthesizerAdapter;
import kr.cnsu.shortsapi.ai.adapter.VideoGeneratorAdapter;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.common.enums.SubtitleStyleCode;
import kr.cnsu.shortsapi.common.enums.TvcfTemplateCode;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import kr.cnsu.shortsapi.request.dto.ProposalSceneDto;
import kr.cnsu.shortsapi.request.dto.RecomposeMotionRequestDto;
import kr.cnsu.shortsapi.storage.service.LocalFileStorageService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * v7.0 방송 성우 보이스오버(Supertonic 3) · Kling 2~3초 패스트컷 시네마 문법 · $0 재녹음 DTO 단위 검증 테스트.
 */
class V70VoiceoverAndFastCutTests {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @DisplayName("v7.0 SupertonicTtsAdapter: 내부 워커 인증 토큰 전송, 44.1kHz WAV 저장, 정밀 타임코드 반환 및 $0 비용 확인")
    void supertonicAdapterSynthesizesAndStoresWavWithExactTimings(@TempDir Path tempDir) throws Exception {
        byte[] fakeWav = buildMinimalWavBytes();
        String wavB64 = Base64.getEncoder().encodeToString(fakeWav);
        AtomicReference<String> receivedToken = new AtomicReference<>();
        AtomicReference<String> receivedBody = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/synthesize-cuts", exchange -> {
            receivedToken.set(exchange.getRequestHeaders().getFirst("X-Internal-Worker-Token"));
            receivedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String respJson = MAPPER.writeValueAsString(Map.of(
                    "wavBase64", wavB64,
                    "sampleRate", 44100,
                    "durationSec", 15.0,
                    "voiceUsed", "F1",
                    "engineUsed", "qwen3-tts-1.7b",
                    "cues", List.of(
                            Map.of("index", 1, "startSec", 0.22, "endSec", 4.10, "text", "등록금 0원, 충남도립대!"),
                            Map.of("index", 2, "startSec", 4.40, "endSec", 9.20, "text", "실무 중심 컴퓨터공학과에서 미래를 코딩하세요.")
                    )
            ));
            byte[] out = respJson.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.start();
        try {
            AiPipelineProperties props = new AiPipelineProperties();
            props.getTts().setApiUrl("http://127.0.0.1:" + server.getAddress().getPort());
            props.getTvcf().setInternalWorkerToken("secret-v7-token");
            LocalFileStorageService storage = new LocalFileStorageService(tempDir.toString());
            SupertonicTtsAdapter adapter = new SupertonicTtsAdapter(props, storage, MAPPER, new KlingNativeAudioAdapter());

            var result = adapter.synthesizeCuts(
                    77L, 1, "supertonic_f1",
                    List.of(
                            new TtsSynthesizerAdapter.CutNarration(1, "등록금 0원, 충남도립대!", 5.0),
                            new TtsSynthesizerAdapter.CutNarration(2, "실무 중심 컴퓨터공학과에서 미래를 코딩하세요.", 5.0)
                    ),
                    15
            );

            assertThat(receivedToken.get()).isEqualTo("secret-v7-token");
            assertThat(receivedBody.get()).contains("supertonic_f1");
            assertThat(result.externalVoiceover()).isTrue();
            assertThat(result.costUsd()).isEqualByComparingTo("0.0000");
            assertThat(result.audioStorageKey()).endsWith("-vo.wav");
            assertThat(storage.exists(result.audioStorageKey())).isTrue();
            assertThat(result.exactCues()).hasSize(2);
            assertThat(result.exactCues().get(0).startSec()).isEqualTo(0.22);
            assertThat(result.exactCues().get(1).endSec()).isEqualTo(9.20);
            assertThat(result.summaryLog()).contains("Qwen3-TTS GPU");
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("v7.0 SupertonicTtsAdapter: kling_native 또는 워커 미설정 시 Kling 네이티브 음성으로 무중단 폴백")
    void supertonicAdapterFallsBackCleanlyWhenKlingNativeOrUnconfigured(@TempDir Path tempDir) {
        AiPipelineProperties props = new AiPipelineProperties();
        props.getTts().setApiUrl("");
        LocalFileStorageService storage = new LocalFileStorageService(tempDir.toString());
        SupertonicTtsAdapter adapter = new SupertonicTtsAdapter(props, storage, MAPPER, new KlingNativeAudioAdapter());

        assertThat(SupertonicTtsAdapter.isExternalVoiceoverVoice("supertonic_f1")).isTrue();
        assertThat(SupertonicTtsAdapter.isExternalVoiceoverVoice("supertonic_m2")).isTrue();
        assertThat(SupertonicTtsAdapter.isExternalVoiceoverVoice("kling_native")).isFalse();
        assertThat(SupertonicTtsAdapter.isExternalVoiceoverVoice("ko_female_bright")).isFalse();

        var fallbackUnconfigured = adapter.synthesizeCuts(
                10L, 1, "supertonic_f1",
                List.of(new TtsSynthesizerAdapter.CutNarration(1, "테스트 대사", 5.0)),
                15
        );
        assertThat(fallbackUnconfigured.externalVoiceover()).isFalse();
        assertThat(fallbackUnconfigured.audioStorageKey()).isNull();
        assertThat(fallbackUnconfigured.costUsd()).isEqualByComparingTo("0.0000");

        var klingMode = adapter.synthesizeCuts(
                10L, 1, "kling_native",
                List.of(new TtsSynthesizerAdapter.CutNarration(1, "직접 말하기 대사", 5.0)),
                15
        );
        assertThat(klingMode.externalVoiceover()).isFalse();
        assertThat(klingMode.audioStorageKey()).isNull();
    }

    @Test
    @DisplayName("v7.0 Kling 무음 순수 시네마 보이스오버 모드: 2~3초 패스트컷 연출 문법 활성화 및 립싱크/대사 발화 지시 제거 검증")
    void silentVoiceoverModeActivatesFastCutCinemaGrammarWithoutLipSync() {
        List<ProposalSceneDto> scenes = List.of(
                new ProposalSceneDto(1, 5, "00:00~00:05", "오프닝", "#111827", null, "등록금 0원 충남도립대", "Golden hour aerial shot over Cheongyang campus", null, "NARRATOR", null),
                new ProposalSceneDto(2, 5, "00:05~00:10", "실습", "#111827", null, "실전 프로젝트로 바로 취업", "Student coding robotics arm in bright lab", null, "A", null),
                new ProposalSceneDto(3, 5, "00:10~00:15", "엔딩", "#111827", null, "지금 수시 모집 지원하세요", "Happy students walking sunlit walkway", null, "A", null)
        );
        var cmd = new VideoGeneratorAdapter.ContinuousGenerationCommand(
                99L, 1, 1, 15, VideoResolution.P720, AspectRatioCode.LANDSCAPE_16_9,
                scenes, List.of(), Map.of(), null, "kling-native",
                false, true, false
        );

        String prompt = LiveVideoGeneratorAdapter.buildKling4ContinuousPrompt(cmd, List.of(), 15);
        assertThat(prompt)
                .contains("Fast-Cut Cinema Film")
                .contains("2-3s")
                .contains("whip-pan")
                .contains("zero speaking")
                .contains("no background music")
                .doesNotContain("[Single Voice Lock]")
                .doesNotContain("speaks immediately")
                .doesNotContain("Same speaker continues naturally");
    }

    @Test
    @DisplayName("v7.0 RecomposeMotionRequestDto: reRecordVoiceover·ttsVoice JSON 역직렬화 및 기존 생성자 호환성 검증")
    void recomposeMotionDtoSupportsVoiceoverRedubAndLegacyConstructors() throws Exception {
        RecomposeMotionRequestDto legacy = new RecomposeMotionRequestDto(
                TvcfTemplateCode.STUDIO_FRAME, Map.of(), SubtitleStyleCode.CINEMA_WHITE, true, true, false, BgmPresetCode.NONE
        );
        assertThat(legacy.reRecordVoiceover()).isFalse();
        assertThat(legacy.ttsVoice()).isNull();

        String json = """
                {
                  "tvcfTemplate": "studio_frame",
                  "subtitleStyle": "cinema_white",
                  "reRecordVoiceover": true,
                  "ttsVoice": "supertonic_m1"
                }
                """;
        RecomposeMotionRequestDto parsed = MAPPER.readValue(json, RecomposeMotionRequestDto.class);
        assertThat(parsed.reRecordVoiceover()).isTrue();
        assertThat(parsed.ttsVoice()).isEqualTo("supertonic_m1");
    }

    @Test
    @DisplayName("v1.0.5 Kling 4.5 Preview: /image-to-video 라우팅, 45초 단일 패스, 1080p 해상도 보정 및 단가 계산 검증")
    void kling45PreviewRoutesToImageToVideoWith1080pAnd45sCap(@TempDir Path tempDir) throws Exception {
        AiPipelineProperties props = new AiPipelineProperties();
        props.getKling().setModel("kling-4.5-preview");
        assertThat(AiPipelineProperties.KlingProperties.isPathBasedModel("kling-4.5-preview")).isTrue();
        assertThat(AiPipelineProperties.KlingProperties.isKling45Model("kling-4.5-preview")).isTrue();
        assertThat(props.getKling().resolveMaxSingleClipSec(VideoResolution.P720)).isEqualTo(45);
        assertThat(props.getKling().ratePerSecUsd(VideoResolution.P720)).isEqualByComparingTo("0.246");

        AtomicReference<String> hitPath = new AtomicReference<>();
        AtomicReference<String> submitBody = new AtomicReference<>();
        byte[] fakeMp4 = new byte[] {
                0x00, 0x00, 0x00, 0x18, 'f', 't', 'y', 'p',
                'i', 's', 'o', 'm', 0x00, 0x00, 0x02, 0x00,
                'i', 's', 'o', 'm', 'i', 's', 'o', '2'
        };

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        server.createContext("/image-to-video/kling-4.5-preview", exchange -> {
            hitPath.set(exchange.getRequestURI().getPath());
            submitBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = """
                    {"code":0,"message":"SUCCEED","data":{"id":"k45-task-1","status":"submitted"}}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.createContext("/tasks", exchange -> {
            String resp = "{\"code\":0,\"data\":[{\"id\":\"k45-task-1\",\"status\":\"succeeded\","
                    + "\"outputs\":[{\"type\":\"video\",\"url\":\"http://127.0.0.1:" + port + "/k45.mp4\"}],"
                    + "\"billing\":[{\"charge_type\":\"unit\",\"amount\":\"31.4\"}]}]}";
            byte[] out = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.createContext("/k45.mp4", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "video/mp4");
            exchange.sendResponseHeaders(200, fakeMp4.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(fakeMp4);
            }
        });
        server.start();
        try {
            props.getKling().setBaseUrl("http://127.0.0.1:" + port);
            props.getKling().setApiKey("test-k45-key");
            props.getKling().setAllowPrivateDownloadUrls(true);
            props.getKling().setPollIntervalMs(10L);

            LocalFileStorageService storage = new LocalFileStorageService(tempDir.toString());
            // 320x320 valid PNG reference image so prepareReferenceImageBase64 succeeds
            java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(320, 320, java.awt.image.BufferedImage.TYPE_INT_RGB);
            ByteArrayOutputStream pngBuf = new ByteArrayOutputStream();
            javax.imageio.ImageIO.write(img, "png", pngBuf);
            storage.storeBytes("photos/campus.png", pngBuf.toByteArray());

            LiveVideoGeneratorAdapter adapter = new LiveVideoGeneratorAdapter(props, storage, MAPPER);
            List<ProposalSceneDto> scenes = List.of(
                    new ProposalSceneDto(1, 10, "00:00~00:10", "오프닝", "#111827", null, "등록금 0원 충남도립대", "Campus sunlit view", null, "NARRATOR", null),
                    new ProposalSceneDto(2, 10, "00:10~00:20", "엔딩", "#111827", null, "지금 지원하세요", "Students smiling", null, "A", null)
            );
            var result = adapter.generateContinuous(
                    new VideoGeneratorAdapter.ContinuousGenerationCommand(
                            45L, 1, 1, 20, VideoResolution.P720, AspectRatioCode.LANDSCAPE_16_9,
                            scenes,
                            List.of(new VideoGeneratorAdapter.MultiShotRefImage("ref_1", "photos/campus.png", "CAMPUS_EXTERIOR", "캠퍼스")),
                            Map.of(1, "ref_1"),
                            null, "kling-native", true, true, false
                    ),
                    VideoGeneratorAdapter.CutTaskTracker.NONE
            );

            assertThat(hitPath.get()).isEqualTo("/image-to-video/kling-4.5-preview");
            assertThat(submitBody.get()).contains("\"resolution\":\"1080p\"").contains("\"refer_image\"");
            assertThat(result.interactionId()).isEqualTo("k45-task-1");

            // v1.1.0: 요청별 모델 오버라이드 (kling-4.5-preview-draft -> 480p 초안 $0.066/s, kling-4.0-flash -> 720p $0.094/s)
            AiPipelineProperties defaultProps = new AiPipelineProperties();
            defaultProps.getKling().setModel("kling-4.0");
            assertThat(defaultProps.getKling().ratePerSecUsd(VideoResolution.P720, "kling-4.5-preview-draft"))
                    .isEqualByComparingTo("0.066");
            assertThat(defaultProps.getKling().ratePerSecUsd(VideoResolution.P720, "kling-4.0-flash"))
                    .isEqualByComparingTo("0.094");
            assertThat(defaultProps.getKling().ratePerSecUsd(VideoResolution.P720, "kling-4.0"))
                    .isEqualByComparingTo("0.157");
            assertThat(defaultProps.getKling().ratePerSecUsd(VideoResolution.P1080, "kling-4.5-preview"))
                    .isEqualByComparingTo("0.246");
            assertThat(defaultProps.getKling().resolveMaxSingleClipSec(VideoResolution.P720, "kling-4.5-preview-draft"))
                    .isEqualTo(45);
            assertThat(defaultProps.getKling().resolveMaxSingleClipSec(VideoResolution.P720, "kling-4.0-flash"))
                    .isEqualTo(20);
            assertThat(AiPipelineProperties.KlingProperties.normalizeRequestedModel("evil-model")).isNull();
            assertThat(AiPipelineProperties.KlingProperties.toApiModelName("kling-4.5-preview-draft"))
                    .isEqualTo("kling-4.5-preview");

            props.getKling().setModel("kling-4.0");
            var draftResult = adapter.generateContinuous(
                    new VideoGeneratorAdapter.ContinuousGenerationCommand(
                            46L, 1, 1, 20, VideoResolution.P720, AspectRatioCode.LANDSCAPE_16_9,
                            scenes,
                            List.of(new VideoGeneratorAdapter.MultiShotRefImage("ref_1", "photos/campus.png", "CAMPUS_EXTERIOR", "캠퍼스")),
                            Map.of(1, "ref_1"),
                            null, "kling-native", true, true, false, "kling-4.5-preview-draft"
                    ),
                    VideoGeneratorAdapter.CutTaskTracker.NONE
            );
            assertThat(hitPath.get()).isEqualTo("/image-to-video/kling-4.5-preview");
            assertThat(submitBody.get()).contains("\"resolution\":\"480p\"");
            assertThat(draftResult.interactionId()).isEqualTo("k45-task-1");
        } finally {
            server.stop(0);
        }
    }

    private static byte[] buildMinimalWavBytes() {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        out.writeBytes("RIFF".getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(new byte[] { 36, 0, 0, 0 });
        out.writeBytes("WAVEfmt ".getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(new byte[] { 16, 0, 0, 0, 1, 0, 2, 0, 0x44, (byte) 0xAC, 0, 0, 0x10, (byte) 0xB1, 2, 0, 4, 0, 16, 0 });
        out.writeBytes("data".getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(new byte[] { 0, 0, 0, 0 });
        return out.toByteArray();
    }
}
