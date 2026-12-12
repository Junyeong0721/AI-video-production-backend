package kr.cnsu.shortsapi.ai.adapter;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * 자막만 나오고 아무도 말하지 않는 구간이 생기지 않도록,
 * Kling 요청 직전에 대사 지시를 현재 자막 대사로 맞추고 첫 1초부터 말하게 하는지 검증합니다.
 */
class KlingSpeechDirectiveTests {

    private static final String LLM_PROMPT_WITH_BROLL_AND_OLD_LINE =
            "Close-up of hands typing on a keyboard, then the camera pans up as she looks warmly into the camera "
                    + "and speaks clearly in Korean (young Korean female voice, bright and clear tone, standard Seoul accent): "
                    + "\"4090 그래픽카드로 최신 기술을 직접\", soft lighting, no text on screen";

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

    @Test
    void openingCutWithoutSpeakerGetsOffScreenNarration() {
        String out = LiveVideoGeneratorAdapter.syncSpeechDirective(
                "Aerial drone shot rising over the campus in golden hour", "저는 충남도립대학교 컴퓨터공학과 학생이에요",
                true, 1, "kling-native");

        assertThat(out).contains("off-screen narrator").contains("\"저는 충남도립대학교 컴퓨터공학과 학생이에요\"");
        assertThat(out).contains("from the very first second");
        assertThat(out).contains("Aerial drone shot rising over the campus");
    }

    @Test
    void leavesPromptAloneWhenCutIsNotSpoken() {
        String prompt = "Aerial drone shot rising over the campus";
        assertThat(LiveVideoGeneratorAdapter.syncSpeechDirective(prompt, "대사", false, 2, "kling-native")).isEqualTo(prompt);
        assertThat(LiveVideoGeneratorAdapter.syncSpeechDirective(prompt, "대사", true, 2, "tts")).isEqualTo(prompt);
        assertThat(LiveVideoGeneratorAdapter.syncSpeechDirective(prompt, "  ", true, 2, "kling-native")).isEqualTo(prompt);
    }
}
