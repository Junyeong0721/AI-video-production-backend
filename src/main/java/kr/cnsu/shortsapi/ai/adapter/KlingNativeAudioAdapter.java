package kr.cnsu.shortsapi.ai.adapter;

import java.math.BigDecimal;
import java.util.Locale;
import org.springframework.stereotype.Component;

/**
 * Kling 4.0 네이티브 한국어 음성·립싱크 패스스루 어댑터 ($0.00).
 *
 * <p>실제 한국어 발화 및 오디오는 Kling 4.0 영상 생성 단계에서 영상과 함께 네이티브로 생성되므로,
 * 이 어댑터는 외부 TTS 호출 없이 비용 {@code $0.0000}의 상태 기록만 수행합니다.
 */
@Component("klingNativeAudioAdapter")
public class KlingNativeAudioAdapter implements TtsSynthesizerAdapter {

    @Override
    public TtsResult synthesize(TtsCommand command) {
        String voiceLabel = describeVoiceProfile(command.ttsVoice());
        return new TtsResult(
                null,
                null,
                command.targetDurationSec(),
                BigDecimal.ZERO.setScale(4),
                "Kling 네이티브 한국어 음성 모드 (" + voiceLabel + " · 약 " + command.targetDurationSec() + "초)"
        );
    }

    public static String describeVoiceProfile(String ttsVoice) {
        String code = ttsVoice == null ? "" : ttsVoice.trim().toLowerCase(Locale.ROOT);
        return switch (code) {
            case "supertonic_f1" -> "방송 성우 · 밝은 여성 (추천)";
            case "supertonic_f2" -> "방송 성우 · 차분한 여성";
            case "supertonic_f3" -> "방송 성우 · 또렷한 여성 아나운서";
            case "supertonic_m1" -> "방송 성우 · 신뢰감 남성";
            case "supertonic_m2" -> "방송 성우 · 에너제틱 남성";
            case "kling_native" -> "영상 인물 직접 말하기(립싱크)";
            case "ko_male_trust" -> "신뢰감 있는 한국어 남성 음성";
            case "ko_female_anchor" -> "또렷한 한국어 여성 아나운서 음성";
            case "ko_female_calm" -> "차분하고 따뜻한 한국어 여성 음성";
            case "ko_female_bright" -> "밝은 톤의 경쾌한 한국어 여성 음성";
            default -> "자연스러운 Kling 네이티브 한국어 음성";
        };
    }
}
