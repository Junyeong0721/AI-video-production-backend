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
