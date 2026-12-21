package kr.cnsu.shortsapi.ai.service;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.storage.service.MediaStorageService;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 후반 제작(FFmpeg 최종 합성) 단계에서 사용하는 3종 BGM 프리셋의 실제 오디오 파일 경로 해석기.
 *
 * <p><b>전체 시스템 내 역할 및 연결:</b></p>
 * <ul>
 *   <li>앞단: AI 영상 생성 오케스트레이터(`AiGenerationOrchestrator`)가 사용자가 선택한 {@link BgmPresetCode}에 맞춰 호출합니다.</li>
 *   <li>뒷단: 반환된 로컬 파일 {@link Path}를 {@link FfmpegVideoComposerService}에 전달해 {@code -stream_loop -1} 무한 루프 및 덕킹(volume=0.22) 믹싱에 투입합니다.</li>
 *   <li>운영 진단: S08 시스템 진단 화면에서 {@link #countReadyPresets()}로 사용 가능한 BGM 프리셋 준비 상태를 점검합니다.</li>
 * </ul>
 *
 * <p><b>경로 해석 우선순위 및 안전 규칙:</b></p>
 * <ol>
 *   <li>외부 커스텀 디렉터리({@code APP_BGM_DIR})에 {@code {code}.mp3/.wav/.m4a} 파일이 있으면 학교 전용 음원으로 우선 사용합니다. (디렉터리 탈출 방지 검증 포함)</li>
 *   <li>외부 파일이 없으면 관리 스토리지({@code uploads/bgm/{code}.wav})에 저작권 100% 무관한 8초 앰비언트 코드 루프를 자동 합성·캐시하여 추가 설정 없이도 즉시 동작하게 합니다.</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
public class BgmAssetResolver {

    // ==========================================================================
    // 1. 상수·의존성 및 프리셋별 동시성 제어 락
    // ==========================================================================

    private static final Logger log = LoggerFactory.getLogger(BgmAssetResolver.class);
    /** 진단 및 자동 합성 대상이 되는 활성 BGM 프리셋 목록 (NONE 제외 3종) */
    private static final List<BgmPresetCode> ACTIVE_PRESETS = List.of(
            BgmPresetCode.CAMPUS_BRIGHT,
            BgmPresetCode.ACOUSTIC_CALM,
            BgmPresetCode.TRENDY_BEAT
    );

    private final AiPipelineProperties aiProperties;
    private final MediaStorageService storageService;
    /** 동일 프리셋 WAV를 여러 요청이 동시에 생성·덮어쓰기하지 못하도록 코드별로 격리한 락 맵 */
    private final java.util.concurrent.ConcurrentHashMap<String, Object> presetLocks = new java.util.concurrent.ConcurrentHashMap<>();

    // ==========================================================================
    // 2. BGM 파일 경로 해석 및 시스템 진단 API
    // ==========================================================================

    /**
     * 선택한 BGM 프리셋에 대응하는 실제 로컬 오디오 파일 경로를 반환합니다.
     *
     * <p>프리셋이 {@code null}이거나 {@link BgmPresetCode#NONE}이면 BGM 미사용으로 간주해 {@code null}을 반환합니다.
     * 합성 실패 시에도 전체 영상 제작이 중단되지 않도록 경고 로그만 남기고 {@code null}로 안전 폴백합니다.</p>
     */
    public Path resolve(BgmPresetCode preset) {
        if (preset == null || preset == BgmPresetCode.NONE) {
            return null;
        }
        String code = preset.getCode();

        // 1) 외부 커스텀 BGM 디렉터리 확인 (정규화 후 기준 디렉터리 내부 파일만 허용해 경로 탈출 차단)
        String customDir = aiProperties.getBgm().getDir();
        if (customDir != null && !customDir.isBlank()) {
            try {
                Path dir = Path.of(customDir.trim()).toAbsolutePath().normalize();
                for (String ext : List.of(".mp3", ".wav", ".m4a")) {
                    Path candidate = dir.resolve(code + ext).normalize();
                    if (candidate.startsWith(dir) && Files.isRegularFile(candidate)) {
                        return candidate;
                    }
                }
            } catch (java.nio.file.InvalidPathException | SecurityException e) {
                log.warn("Invalid custom BGM dir '{}'; falling back to built-in ambient loop: {}", customDir, e.getMessage());
            }
        }

        // 2) 관리 스토리지(uploads/bgm/{code}.wav) 캐시 확인 또는 저작권 프리 루프 생성
        //    동시 첫 요청 시 손상된 WAV가 읽히지 않도록 프리셋 코드 단위 락으로 생성 구간을 직렬화합니다 (QA10 P2-2).
        String storageKey = "bgm/" + code + ".wav";
        Object lock = presetLocks.computeIfAbsent(code, k -> new Object());
        synchronized (lock) {
            try {
                // 파일이 없거나 1KB 미만(손상·빈 파일)인 경우에만 새로 합성해 디스크에 캐시
                if (!storageService.exists(storageKey) || storageService.sizeBytes(storageKey) < 1024) {
                    byte[] wav = synthesizeAmbientLoopWav(preset);
                    storageService.storeBytes(storageKey, wav);
                }
                return storageService.resolveManagedPath(storageKey);
            } catch (Exception e) {
                log.warn("BGM preset resolve failed for {}: {}", code, e.getMessage());
                return null;
            }
        }
    }

    /** S08 시스템 진단용: 즉시 FFmpeg에 투입 가능한 BGM 프리셋 개수(최대 3)를 집계합니다. */
    public int countReadyPresets() {
        int ready = 0;
        for (BgmPresetCode preset : ACTIVE_PRESETS) {
            Path p = resolve(preset);
            if (p != null && Files.isRegularFile(p)) {
                ready++;
            }
        }
        return ready;
    }

    // ==========================================================================
    // 3. 내장 저작권 프리 앰비언트 루프 WAV 합성
    // ==========================================================================

    /**
     * 외부 음원 파일이 없을 때 사용할 8초 길이의 22.05kHz 스테레오 16-bit PCM 앰비언트 루프 WAV를 순수 Java로 합성합니다.
     *
     * <p>음성 내레이션(TTS/클립 대사)을 방해하지 않도록 부드러운 사인파 화음과 2배음만 얕게 섞고,
     * 루프 시작·끝 0.25초 페이드를 적용해 {@code -stream_loop -1} 반복 재생 시 클릭 노이즈(끊김음)를 방지합니다.</p>
     */
    static byte[] synthesizeAmbientLoopWav(BgmPresetCode preset) {
        final int sampleRate = 22050;
        final int channels = 2;
        final int bitsPerSample = 16;
        final int durationSec = 8;
        final int numSamples = sampleRate * durationSec;
        final int dataBytes = numSamples * channels * (bitsPerSample / 8);

        // 프리셋 분위기에 맞는 4마디(마디당 2초) 3화음 주파수(Hz) 진행표
        double[][] chordProgressions = switch (preset) {
            case ACOUSTIC_CALM -> new double[][] {
                    { 220.00, 261.63, 329.63 }, // Am
                    { 174.61, 220.00, 261.63 }, // F
                    { 261.63, 329.63, 392.00 }, // C
                    { 196.00, 246.94, 293.66 }  // G
            };
            case TRENDY_BEAT -> new double[][] {
                    { 293.66, 349.23, 440.00 }, // Dm
                    { 233.08, 293.66, 349.23 }, // Bb
                    { 261.63, 329.63, 392.00 }, // C
                    { 220.00, 261.63, 329.63 }  // Am
            };
            default -> new double[][] { // CAMPUS_BRIGHT
                    { 261.63, 329.63, 392.00 }, // C
                    { 196.00, 246.94, 293.66 }, // G
                    { 220.00, 261.63, 329.63 }, // Am
                    { 174.61, 220.00, 261.63 }  // F
            };
        };

        // 표준 RIFF/WAVE 44바이트 리틀엔디언 헤더 작성 (Format=1: 비압축 Linear PCM)
        ByteArrayOutputStream out = new ByteArrayOutputStream(44 + dataBytes);
        ByteBuffer header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        header.put(new byte[] { 'R', 'I', 'F', 'F' });
        header.putInt(36 + dataBytes);
        header.put(new byte[] { 'W', 'A', 'V', 'E' });
        header.put(new byte[] { 'f', 'm', 't', ' ' });
        header.putInt(16);
        header.putShort((short) 1); // PCM
        header.putShort((short) channels);
        header.putInt(sampleRate);
        header.putInt(sampleRate * channels * (bitsPerSample / 8));
        header.putShort((short) (channels * (bitsPerSample / 8)));
        header.putShort((short) bitsPerSample);
        header.put(new byte[] { 'd', 'a', 't', 'a' });
        header.putInt(dataBytes);
        out.writeBytes(header.array());

        int samplesPerBar = numSamples / chordProgressions.length;
        int fadeSamples = sampleRate / 4; // 루프 경계 클릭음 방지를 위한 앞뒤 0.25초 페이드 구간
        ByteBuffer pcm = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN);

        for (int i = 0; i < numSamples; i++) {
            double t = (double) i / sampleRate;
            int barIdx = Math.min(chordProgressions.length - 1, i / samplesPerBar);
            int barPos = i % samplesPerBar;
            // 마디 중간에서 부드럽게 부풀었다가 끝에서 가라앉는 사인 포락선
            double barEnv = Math.sin(Math.PI * ((double) barPos / samplesPerBar));
            double loopEnv = 1.0;
            if (i < fadeSamples) {
                loopEnv = (double) i / fadeSamples;
            } else if (i > numSamples - fadeSamples) {
                loopEnv = (double) (numSamples - i) / fadeSamples;
            }
            // TRENDY_BEAT는 2Hz(120BPM 느낌) 리듬 펄스를, 나머지는 0.5Hz 완만한 호흡감을 부여
            double pulse = preset == BgmPresetCode.TRENDY_BEAT
                    ? 0.72 + 0.28 * Math.sin(2.0 * Math.PI * 2.0 * t)
                    : 0.85 + 0.15 * Math.sin(2.0 * Math.PI * 0.5 * t);

            double[] notes = chordProgressions[barIdx];
            double sample = 0.0;
            for (double freq : notes) {
                // 기본음(0.22) + 한 옥타브 위 배음(0.05)을 합쳐 따뜻한 신스 패드 질감 생성
                sample += Math.sin(2.0 * Math.PI * freq * t) * 0.22;
                sample += Math.sin(2.0 * Math.PI * (freq * 2.0) * t) * 0.05;
            }
            // 최종 음량을 0.35 스케일로 억제하고 signed 16-bit 범위로 클램핑해 좌/우 채널에 동일 기록
            double value = sample * (0.45 + 0.55 * barEnv) * loopEnv * pulse * 0.35;
            short s16 = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, (int) Math.round(value * 32767.0)));
            pcm.putShort(s16);
            pcm.putShort(s16);
        }
        out.writeBytes(pcm.array());
        return out.toByteArray();
    }
}
