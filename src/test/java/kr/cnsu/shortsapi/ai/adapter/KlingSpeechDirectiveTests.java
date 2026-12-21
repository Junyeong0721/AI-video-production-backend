package kr.cnsu.shortsapi.ai.adapter;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * Kling 네이티브 음성 생성 시 "자막만 화면에 뜨고 아무도 말하지 않는 침묵 구간"을 방지하기 위해,
 * {@link LiveVideoGeneratorAdapter#syncSpeechDirective}가 Kling 호출 직전에 프롬프트의 대사 지시를
 * 최신 자막 대사로 동기화하고 첫 1초부터 발화하도록 강제하는지 검증하는 순수 단위 테스트.
 *
 * <p><b>검증 대상 계약</b>: 화자 컷의 단일 연속 샷/즉시 발화 보정, 1컷 오프닝 오프스크린 내레이션 보정,
 * 비발화 컷 및 TTS 모드에서의 프롬프트 원형 보존.
 * <p><b>유료 API 격리 ($0)</b>: 네트워크나 스프링 컨텍스트 없이 정적 순수 함수만 직접 호출하므로 외부 과금이 0원입니다.
 */
class KlingSpeechDirectiveTests {

    /**
     * LLM이 잘못 만들어 낸 회귀 샘플 프롬프트:
     * 초반 B-roll(손 클로즈업 → 카메라 팬업) 때문에 발화가 지연되고, 사용자가 수정하기 전 구버전 대사가 남아 있는 상태.
     */
    private static final String LLM_PROMPT_WITH_BROLL_AND_OLD_LINE =
            "Close-up of hands typing on a keyboard, then the camera pans up as she looks warmly into the camera "
                    + "and speaks clearly in Korean (young Korean female voice, bright and clear tone, standard Seoul accent): "
                    + "\"4090 그래픽카드로 최신 기술을 직접\", soft lighting, no text on screen";

    /**
     * 화자가 직접 말하는 컷(kling-native)에서 구버전 대사와 지연 B-roll을 교체해
     * 단일 연속 샷("One continuous shot with no cutaways")으로 첫 1초부터 최신 자막 대사를 말하게 하는지 검증한다.
     *
     * <p>불변 조건: 구버전 대사는 완전히 제거되고, 최신 대사는 정확히 1회만 포함되며,
     * 기존 화자 음색 지시와 조명 등 후속 비주얼 묘사보다 앞쪽에 배치되어야 한다.
     */
    @Test
    void talkingCutSpeaksCurrentLineFromFirstSecondInOneContinuousShot() {
        String out = LiveVideoGeneratorAdapter.syncSpeechDirective(
                LLM_PROMPT_WITH_BROLL_AND_OLD_LINE, "RTX 4090 컴퓨터로 직접 실습해요", true, 3, "kling-native");

        assertThat(out).contains("One continuous shot with no cutaways");
        assertThat(out).contains("from the very first second");
        assertThat(out).doesNotContain("4090 그래픽카드로 최신 기술을 직접");
        assertThat(out.split("RTX 4090 컴퓨터로 직접 실습해요", -1)).hasSize(2); // 대사는 정확히 한 번
        assertThat(out).contains("young Korean female voice, bright and clear tone, standard Seoul accent");
        assertThat(out.indexOf("RTX 4090 컴퓨터로 직접 실습해요")).isLessThan(out.indexOf("soft lighting"));
    }

    /**
     * 인물이 등장하지 않는 1컷 캠퍼스 항공 오프닝에 대사가 있는 경우,
     * 억지로 화면 안에 화자를 넣지 않고 "off-screen narrator" 지시로 첫 1초부터 내레이션을 입히면서
     * 원래 캠퍼스 항공 샷 묘사는 그대로 유지하는지 검증한다.
     */
    @Test
    void openingCutWithoutSpeakerGetsOffScreenNarration() {
        String out = LiveVideoGeneratorAdapter.syncSpeechDirective(
                "Aerial drone shot rising over the campus in golden hour", "저는 충남도립대학교 컴퓨터공학과 학생이에요",
                true, 1, "kling-native");

        assertThat(out).contains("off-screen narrator").contains("\"저는 충남도립대학교 컴퓨터공학과 학생이에요\"");
        assertThat(out).contains("from the very first second");
        assertThat(out).contains("Aerial drone shot rising over the campus");
    }

    /**
     * 발화 비활성 컷({@code spoken=false}), 외부 TTS 음성 모드({@code audioMode="tts"}),
     * 또는 공백 대사인 경우에는 원본 비주얼 프롬프트를 한 글자도 변형하지 않고 그대로 반환하는지 검증한다.
     */
    @Test
    void leavesPromptAloneWhenCutIsNotSpoken() {
        String prompt = "Aerial drone shot rising over the campus";
        assertThat(LiveVideoGeneratorAdapter.syncSpeechDirective(prompt, "대사", false, 2, "kling-native")).isEqualTo(prompt);
        assertThat(LiveVideoGeneratorAdapter.syncSpeechDirective(prompt, "대사", true, 2, "tts")).isEqualTo(prompt);
        assertThat(LiveVideoGeneratorAdapter.syncSpeechDirective(prompt, "  ", true, 2, "kling-native")).isEqualTo(prompt);
    }
}
