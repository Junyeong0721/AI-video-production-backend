package kr.cnsu.shortsapi.ai.service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.storage.service.MediaStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 저작권 프리($0) 방송·TVCF 효과음(SFX) 합성·캐시 라이브러리 서비스 (v2.0).
 *
 * <p>외부 유료 음원 없이 FFmpeg 내장 오디오 신시사이저({@code anoisesrc}/{@code aevalsrc} + 대역필터/엔벨로프)로
 * 6종의 방송급 효과음({@code whoosh}, {@code pop}, {@code impact_sub}, {@code riser}, {@code chime}, {@code shutter})을
 * 스토리지 {@code sfx/} 폴더에 1회 합성·캐시하여 TVCF 타이틀·장면 전환 시점에 정확히 믹싱합니다.</p>
 */
@Service
public class SfxLibraryService {

    private static final Logger log = LoggerFactory.getLogger(SfxLibraryService.class);

    public enum SfxType {
        WHOOSH("whoosh", "anoisesrc=color=pink:d=0.42:a=0.45,highpass=f=320,lowpass=f=2800,afade=t=in:st=0:d=0.14,afade=t=out:st=0.20:d=0.22"),
        POP("pop", "aevalsrc='0.55*sin(2*PI*(180+620*exp(-22*t))*t)*exp(-18*t)':s=44100:d=0.20"),
        IMPACT_SUB("impact_sub", "aevalsrc='0.75*sin(2*PI*(115*exp(-4.5*t)+36)*t)*exp(-4.2*t)':s=44100:d=0.75,lowpass=f=260"),
        RISER("riser", "anoisesrc=color=pink:d=0.65:a=0.32,highpass=f=260,lowpass=f=2200,afade=t=in:st=0:d=0.52:curve=qsin,afade=t=out:st=0.52:d=0.13:curve=qsin"),
        CHIME("chime", "aevalsrc='(0.28*sin(2*PI*523.25*t)+0.24*sin(2*PI*659.25*t)+0.22*sin(2*PI*783.99*t)+0.16*sin(2*PI*987.77*t)+0.14*sin(2*PI*1046.5*t))*(1-exp(-28*t))*exp(-1.55*t)':s=44100:d=2.20,lowpass=f=4800,afade=t=out:st=1.75:d=0.45"),
        SHUTTER("shutter", "anoisesrc=color=white:d=0.14:a=0.55,bandpass=f=2600:width_type=q:w=2.0,afade=t=out:st=0.03:d=0.11");

        private final String code;
        private final String filterGraph;

        SfxType(String code, String filterGraph) {
            this.code = code;
            this.filterGraph = filterGraph;
        }

        public String code() {
            return code;
        }

        public String filterGraph() {
            return filterGraph;
        }

        public static SfxType fromCode(String raw) {
            if (raw == null || raw.isBlank()) {
                return WHOOSH;
            }
            String norm = raw.trim().toLowerCase(Locale.ROOT);
            for (SfxType t : values()) {
                if (t.code.equals(norm) || t.name().equalsIgnoreCase(norm)) {
                    return t;
                }
            }
            return WHOOSH;
        }
    }

    private final AiPipelineProperties aiProperties;
    private final MediaStorageService storageService;

    public SfxLibraryService(AiPipelineProperties aiProperties, MediaStorageService storageService) {
        this.aiProperties = aiProperties;
        this.storageService = storageService;
    }

    /** 지정한 효과음 WAV 파일 경로를 반환합니다(없으면 FFmpeg로 1회 합성 후 캐시). 실패 시 {@code null}. */
    public Path resolveSfxWav(SfxType type) {
        if (type == null || aiProperties == null || aiProperties.getTvcf() == null || !aiProperties.getTvcf().isSfxEnabled()) {
            return null;
        }
        Path sfxDir = storageService.rootDirectory().resolve("sfx");
        String verTag = (type == SfxType.RISER) ? "-v3.wav" : "-v2.wav";
        Path wavPath = sfxDir.resolve(type.code() + verTag);
        synchronized (type) {
            Path tmpWav = sfxDir.resolve(type.code() + verTag + "." + java.util.UUID.randomUUID().toString().substring(0, 8) + ".tmp.wav");
            Process p = null;
            try {
                if (Files.isRegularFile(wavPath) && Files.size(wavPath) > 512L) {
                    return wavPath;
                }
                Files.createDirectories(sfxDir);
                String bin = (aiProperties.getFfmpeg() != null && aiProperties.getFfmpeg().getBinary() != null
                        && !aiProperties.getFfmpeg().getBinary().isBlank())
                        ? aiProperties.getFfmpeg().getBinary().trim() : "ffmpeg";
                List<String> cmd = List.of(
                        bin, "-nostdin", "-hide_banner", "-y",
                        "-f", "lavfi", "-i", type.filterGraph(),
                        "-ar", "44100", "-ac", "2", "-c:a", "pcm_s16le",
                        tmpWav.toString()
                );
                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.redirectErrorStream(true);
                pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
                p = pb.start();
                try {
                    p.getOutputStream().close();
                } catch (Exception ignored) {
                }
                boolean finished = p.waitFor(12, TimeUnit.SECONDS);
                if (!finished) {
                    p.destroyForcibly();
                }
                boolean ok = finished && p.exitValue() == 0;
                if (ok && Files.isRegularFile(tmpWav) && Files.size(tmpWav) > 512L) {
                    try {
                        Files.move(tmpWav, wavPath, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    } catch (java.nio.file.AtomicMoveNotSupportedException ex) {
                        Files.move(tmpWav, wavPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                    return wavPath;
                }
                Files.deleteIfExists(tmpWav);
            } catch (InterruptedException e) {
                if (p != null) p.destroyForcibly();
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                log.debug("SFX synth skipped for {}: {}", type.code(), e.getMessage());
            } finally {
                try {
                    Files.deleteIfExists(tmpWav);
                } catch (Exception ignored) {
                }
            }
        }
        return null;
    }

    /** 사용 가능한 전체 6종 효과음 목록 메타데이터(프론트/API 참고용). */
    public static Map<String, String> catalog() {
        return Map.of(
                "whoosh", "전환 휙(Whoosh)",
                "pop", "키워드 팝(Pop)",
                "impact_sub", "임팩트 베이스(Sub Hit)",
                "riser", "텐션 라이저(Riser)",
                "chime", "엔딩 브랜드 차임(Chime)",
                "shutter", "카메라 셔터(Shutter)"
        );
    }
}
