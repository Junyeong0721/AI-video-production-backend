package kr.cnsu.shortsapi.ai.adapter;

import java.math.BigDecimal;
import java.util.Locale;
import org.springframework.stereotype.Component;

/**
 * Kling 4.0 네이티브 한국어 음성 · 립싱크 통합 어댑터 (v2.13).
 *
 * <h3>Google TTS 대체 배경 및 파이프라인 역할</h3>
 * <ul>
 *   <li>초기 설계에서는 별도 외부 유료 TTS(Google Cloud TTS 등)로 음성 파일을 먼저 합성한 뒤 영상에 덮어씌우는 구조였으나,
 *       발화 타이밍 어긋남·립싱크 부자연스러움·추가 과금 문제를 해소하기 위해 Kling 4.0 네이티브 오디오로 단일화했습니다.</li>
 *   <li>이 어댑터는 기존 {@link TtsSynthesizerAdapter} 인터페이스를 호환 유지하면서 외부 TTS API 호출 없이
 *       비용 {@code $0.0000}으로 통과(No-Op)하고, 사용자가 선택한 음성 코드({@code ttsVoice})를
 *       한국어 안내 라벨 및 Kling 영문 발화 지시문으로 변환하는 역할을 담당합니다.</li>
 * </ul>
 *
 * <h3>연결 구성요소</h3>
 * 영상 제작 파이프라인 오케스트레이터에서 {@code klingNativeAudioAdapter} 빈으로 호출되며,
 * 실제 한국어 발화 생성은 {@link ScriptPlannerAdapter}가 구성한 영문 프롬프트를 통해 Kling 영상 생성 단계에서 함께 수행됩니다.
 */
@Component("klingNativeAudioAdapter")
public class KlingNativeAudioAdapter implements TtsSynthesizerAdapter {

    /**
     * 외부 TTS 호출 없이 Kling 네이티브 음성 설정 완료 결과($0.00)를 즉시 반환합니다.
     *
     * <p>오디오 파일 경로/URL은 의도적으로 {@code null}로 두어, 후속 FFmpeg 조립 단계가 별도 TTS 트랙을
     * 합성하지 않고 Kling 영상 자체에 포함된 네이티브 오디오 트랙을 그대로 유지하도록 유도합니다.</p>
     */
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

    /**
     * 내부 음성 코드({@code ko_male_trust}, {@code ko_female_anchor} 등)를
     * 진행 로그·관리자 UI 표시에 적합한 자연스러운 한국어 설명 문자열로 변환합니다.
     */
    public static String describeVoiceProfile(String ttsVoice) {
        String code = ttsVoice == null ? "" : ttsVoice.trim().toLowerCase(Locale.ROOT);
        return switch (code) {
            case "ko_male_trust" -> "신뢰감 있는 한국어 남성 음성";
            case "ko_female_anchor" -> "또렷하고 신뢰감 있는 한국어 여성 아나운서 음성";
            case "ko_female_calm" -> "차분하고 따뜻한 한국어 여성 음성";
            default -> "밝고 또렷한 한국어 여성 음성";
        };
    }

    /**
     * 내부 음성 코드를 Kling 4.0 네이티브 오디오 프롬프트에 삽입할 영문 음색·억양 지시문으로 변환합니다.
     * 알 수 없거나 비어 있는 코드가 들어오면 기본 밝은 한국어 여성 음성 프로필로 안전 폴백합니다.
     */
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
