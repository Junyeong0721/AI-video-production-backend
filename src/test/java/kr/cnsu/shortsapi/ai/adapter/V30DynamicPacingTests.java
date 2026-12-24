package kr.cnsu.shortsapi.ai.adapter;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.VideoResolution;
import kr.cnsu.shortsapi.request.dto.ProposalSceneDto;
import org.junit.jupiter.api.Test;

/**
 * v3.0 가변 상업 TVCF 리듬(5초 메트로놈 탈출) &amp; 첫 2초 인물 훅 오프닝(speaker="A") 해금 단위 검증 ($0).
 */
class V30DynamicPacingTests {

    @Test
    void dynamicPacingAndFirst2sPersonHookUnlockInContinuousPrompt() {
        List<ProposalSceneDto> scenes15s = List.of(
                new ProposalSceneDto(1, 5, "00:00~00:05", "첫 2초 공감 훅", "#1B365D", null,
                        "등록금 0원, 진짜일까?",
                        "Medium close-up of a smiling young Korean female university student facing camera warmly in sunlit campus",
                        null, "A", null),
                new ProposalSceneDto(2, 5, "00:05~00:10", "실습실 체험", "#254E85", null,
                        "최신 실습실에서 실무를 키워요!",
                        "Slow dolly-in on the same young Korean female student coding in a modern lab",
                        null, "A", null),
                new ProposalSceneDto(3, 5, "00:10~00:15", "수시 초대", "#1F5B78", null,
                        "2027 수시, 지금 바로 지원하세요!",
                        "Warm golden hour campus walk, the student smiles and waves",
                        null, "A", null)
        );
        var cmd = new VideoGeneratorAdapter.ContinuousGenerationCommand(
                10L, 1, 1, 15, VideoResolution.P720, AspectRatioCode.LANDSCAPE_16_9,
                scenes15s, List.of(), Map.of(), null,
                "kling-native", true, true, true);

        String prompt = LiveVideoGeneratorAdapter.buildKling4ContinuousPrompt(cmd, List.of(), 15);
        assertThat(prompt).contains("Shot 1 (0-3s");
        assertThat(prompt).contains("Shot 2 (3-9s");
        assertThat(prompt).contains("Shot 3 (9-15s");
        assertThat(prompt).contains("Opening Hook");
        assertThat(prompt).contains("smiling young Korean female university student");
        assertThat(prompt).doesNotContain("empty campus scenery only");
        assertThat(prompt).contains("1 shot = 1 deliberate camera move");
        // v3.1.3: Kling 발음 전용 한국어 숫자 보정 ("2027"->"이천이십칠", "0원"->"영원") + 가슴 로고/자수 차단
        assertThat(prompt).contains("이천이십칠 수시");
        assertThat(prompt).contains("등록금 영원");
        assertThat(prompt).contains("ZERO chest logos, patches, name tags, or pocket embroidery");
    }

    @Test
    void campusNarratorOpeningStillEnforcesEmptyCampusGuardAndDynamicPacing() {
        List<ProposalSceneDto> scenes10s = List.of(
                new ProposalSceneDto(1, 5, "00:00~00:05", "캠퍼스 오프닝", "#1B365D", null,
                        "충남도립대 전액장학금!",
                        "Aerial drone shot over red-brick campus, a student with a backpack walking",
                        null, "NARRATOR", null),
                new ProposalSceneDto(2, 5, "00:05~00:10", "실습실", "#254E85", null,
                        "최신 실습실에서 꿈을 키워요!",
                        "Smiling female student in computer lab",
                        null, "A", null)
        );
        var cmd = new VideoGeneratorAdapter.ContinuousGenerationCommand(
                11L, 1, 1, 10, VideoResolution.P720, AspectRatioCode.LANDSCAPE_16_9,
                scenes10s, List.of(), Map.of(), null,
                "kling-native", true, false, true);

        String prompt = LiveVideoGeneratorAdapter.buildKling4ContinuousPrompt(cmd, List.of(), 10);
        assertThat(prompt).contains("Shot 1 (0-3.2s");
        assertThat(prompt).contains("Shot 2 (3.2-10s");
        assertThat(prompt).contains("empty campus scenery only");
    }
}
