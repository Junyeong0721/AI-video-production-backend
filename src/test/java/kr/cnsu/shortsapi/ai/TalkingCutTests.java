package kr.cnsu.shortsapi.ai;

import static org.assertj.core.api.Assertions.assertThat;

import kr.cnsu.shortsapi.ai.worker.PipelineJobWorker;
import org.junit.jupiter.api.Test;

/**
 * {@link PipelineJobWorker#isTalkingCut}이 발화 영상(말하는 영상)에서 1번 오프닝 컷까지 포함해 모든 컷의 음성을
 * 활성화하여, "자막은 나오는데 목소리가 없는 컷"이 생기지 않도록 보장하는지 검증하는 순수 단위 테스트.
 *
 * <p><b>검증 대상 계약</b>: 발화 영상 여부에 따른 컷별 음성 활성화 규칙과 비발화 영상에서의 명시적 대사 예외 허용.
 * <p><b>유료 API 격리 ($0)</b>: 정적 순수 판별 메서드만 호출하므로 외부 API나 DB 연동 없이 0원으로 실행됩니다.
 */
class TalkingCutTests {

    /**
     * 말하는 영상({@code talkingVideo=true})에서는 1번 캠퍼스 드론 오프닝과 일반 컷 모두 음성을 켜고,
     * 비발화 영상({@code talkingVideo=false})에서는 기본 무음이되 프롬프트에 명시적 발화 지시가 있는 컷만 예외적으로 음성을 켜는지 검증한다.
     */
    @Test
    void everyCutKeepsItsVoiceInTalkingVideoIncludingOpening() {
        assertThat(PipelineJobWorker.isTalkingCut(true, 1, "Aerial drone shot over campus")).isTrue();
        assertThat(PipelineJobWorker.isTalkingCut(true, 4, "Student in dorm room")).isTrue();
        assertThat(PipelineJobWorker.isTalkingCut(false, 2, "Aerial drone shot over campus")).isFalse();
        assertThat(PipelineJobWorker.isTalkingCut(false, 2, "she speaks clearly in Korean: \"안녕하세요!\"")).isTrue();
    }
}
