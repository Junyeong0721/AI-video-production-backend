package kr.cnsu.shortsapi.ai.adapter;

import java.math.BigDecimal;
import java.util.Locale;
import org.springframework.stereotype.Component;

/**
 * Kling 네이티브 한국어 음성 · 립싱크 통합 어댑터 (v2.13).
 * - 별도 외부 유료 TTS(Google Cloud TTS 등)를 호출하지 않고,
 *   사용자가 고른 음성 톤(ttsVoice)을 Kling 4.0 네이티브 오디오 지시문으로 전달합니다. ($0.00)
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
                "Kling 네이티브 한국어 음성 설정 완료 (" + voiceLabel + " · 약 "
                        + command.targetDurationSec() + "초 · 외부 TTS 미사용)"
        );
    }

    public static String describeVoiceProfile(String ttsVoice) {
        String code = ttsVoice == null ? "" : ttsVoice.trim().toLowerCase(Locale.ROOT);
        return switch (code) {
            case "ko_male_trust" -> "신뢰감 있는 한국어 남성 음성";
            case "ko_female_anchor" -> "또렷하고 신뢰감 있는 한국어 여성 아나운서 음성";
            case "ko_female_calm" -> "차분하고 따뜻한 한국어 여성 음성";
            default -> "밝고 또렷한 한국어 여성 음성";
        };
    }

    public static String toEnglishVoiceDirective(String ttsVoice) {
        String code = ttsVoice == null ? "" : ttsVoice.trim().toLowerCase(Locale.ROOT);
        return switch (code) {
            case "ko_male_trust" -> "young Korean male voice, warm and trustworthy tenor, standard Seoul accent";
            case "ko_female_anchor" -> "clear and poised Korean female news anchor voice, articulate standard Seoul accent";
            case "ko_female_calm" -> "calm and warm Korean female voice, clear articulation, standard Seoul accent";
            default -> "bright and clear young Korean female voice, energetic friendly tone, standard Seoul accent";
        };
    }
}
