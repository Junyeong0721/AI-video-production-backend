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
 * 3종 BGM 프리셋(campus_bright / acoustic_calm / trendy_beat) 실오디오 경로 해석기.
 * 1) APP_BGM_DIR 외부 디렉터리에 학교 커스텀 {code}.mp3 또는 {code}.wav가 있으면 우선 사용합니다.
 * 2) 미지정 시 uploads/bgm/{code}.wav에 저작권 프리 8초 앰비언트 루프를 자동 생성·캐시해
 *    FFmpeg -stream_loop -1 덕킹 믹싱(volume=0.22)에 바로 투입합니다.
 */
@Service
@RequiredArgsConstructor
public class BgmAssetResolver {

    private static final Logger log = LoggerFactory.getLogger(BgmAssetResolver.class);
    private static final List<BgmPresetCode> ACTIVE_PRESETS = List.of(
            BgmPresetCode.CAMPUS_BRIGHT,
            BgmPresetCode.ACOUSTIC_CALM,
            BgmPresetCode.TRENDY_BEAT
    );

    private final AiPipelineProperties aiProperties;
    private final MediaStorageService storageService;
    private final java.util.concurrent.ConcurrentHashMap<String, Object> presetLocks = new java.util.concurrent.ConcurrentHashMap<>();

    public Path resolve(BgmPresetCode preset) {
        if (preset == null || preset == BgmPresetCode.NONE) {
            return null;
        }
        String code = preset.getCode();

        // 1) 외부 커스텀 BGM 디렉터리 확인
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

        // 2) 관리 스토리지(uploads/bgm/{code}.wav) 캐시 확인 또는 저작권 프리 루프 생성 (프리셋별 동기화 — QA10 P2-2)
        String storageKey = "bgm/" + code + ".wav";
        Object lock = presetLocks.computeIfAbsent(code, k -> new Object());
        synchronized (lock) {
            try {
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

    /** S08 시스템 진단용: 즉시 사용 가능한 BGM 프리셋 개수 (최대 3) */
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

    /** 8초 44.1kHz 스테레오 16-bit PCM 부드러운 앰비언트 코드 루프 WAV 생성 (저작권 100% 무관) */
    static byte[] synthesizeAmbientLoopWav(BgmPresetCode preset) {
        final int sampleRate = 22050;
        final int channels = 2;
        final int bitsPerSample = 16;
        final int durationSec = 8;
        final int numSamples = sampleRate * durationSec;
        final int dataBytes = numSamples * channels * (bitsPerSample / 8);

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
        int fadeSamples = sampleRate / 4; // 0.25s seamless loop crossfade
        ByteBuffer pcm = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN);

        for (int i = 0; i < numSamples; i++) {
            double t = (double) i / sampleRate;
            int barIdx = Math.min(chordProgressions.length - 1, i / samplesPerBar);
            int barPos = i % samplesPerBar;
            double barEnv = Math.sin(Math.PI * ((double) barPos / samplesPerBar));
            double loopEnv = 1.0;
            if (i < fadeSamples) {
                loopEnv = (double) i / fadeSamples;
            } else if (i > numSamples - fadeSamples) {
                loopEnv = (double) (numSamples - i) / fadeSamples;
            }
            double pulse = preset == BgmPresetCode.TRENDY_BEAT
                    ? 0.72 + 0.28 * Math.sin(2.0 * Math.PI * 2.0 * t)
                    : 0.85 + 0.15 * Math.sin(2.0 * Math.PI * 0.5 * t);

            double[] notes = chordProgressions[barIdx];
            double sample = 0.0;
            for (double freq : notes) {
                sample += Math.sin(2.0 * Math.PI * freq * t) * 0.22;
                sample += Math.sin(2.0 * Math.PI * (freq * 2.0) * t) * 0.05;
            }
            double value = sample * (0.45 + 0.55 * barEnv) * loopEnv * pulse * 0.35;
            short s16 = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, (int) Math.round(value * 32767.0)));
            pcm.putShort(s16);
            pcm.putShort(s16);
        }
        out.writeBytes(pcm.array());
        return out.toByteArray();
    }
}
