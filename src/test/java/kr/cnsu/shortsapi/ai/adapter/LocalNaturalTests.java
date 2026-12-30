package kr.cnsu.shortsapi.ai.adapter;

import static org.assertj.core.api.Assertions.assertThat;

import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import org.junit.jupiter.api.Test;

/**
 * 개별 컷 생성·부분 재촬영 시 명시 화자(A/B/NARRATOR) 보존,
 * 외부 성우·무음 컷의 무발화 지시, 동작 연속성 지시문 조합을 검증한다.
 */
class LocalNaturalTests {

    private String render(String speaker, boolean liveAudio) {
        return LiveVideoGeneratorAdapter.singleShotDirection(new VideoGeneratorAdapter.CutGenerationCommand(
                1L, 2, 1, 5, VideoResolution.P720, AspectRatioCode.LANDSCAPE_16_9,
                "Student at the lab desk, absorbed in the task.", "잘 됐어요!", null, "kling-native",
                liveAudio, null, null, null, false, true, null, speaker));
    }

    @Test
    void retainsFirstSpeakerOnRetake() {
        assertThat(render("A", true)).contains("잘 됐어요!", "lab desk").doesNotContain("off-screen narrator");
        assertThat(render("B", true)).contains("Speaker B", "잘 됐어요!", "eyeline").doesNotContain("off-screen narrator");
    }

    @Test
    void externalSpeechNeverRequestsSpokenWords() {
        assertThat(render("NARRATOR", false)).contains("Nobody speaks").doesNotContain("잘 됐어요!");
        assertThat(render("NARRATOR", true)).contains("off-screen narrator", "잘 됐어요!");
    }
}
