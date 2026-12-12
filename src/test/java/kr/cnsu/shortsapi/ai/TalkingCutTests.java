package kr.cnsu.shortsapi.ai;

import static org.assertj.core.api.Assertions.assertThat;

import kr.cnsu.shortsapi.ai.worker.PipelineJobWorker;
import org.junit.jupiter.api.Test;

/** 말하는 영상이면 1컷도 소리(내레이션)를 살려서, 자막만 나오고 목소리가 없는 컷이 생기지 않게 합니다. */
class TalkingCutTests {

    @Test
    void everyCutKeepsItsVoiceInTalkingVideoIncludingOpening() {
        assertThat(PipelineJobWorker.isTalkingCut(true, 1, "Aerial drone shot over campus")).isTrue();
        assertThat(PipelineJobWorker.isTalkingCut(true, 4, "Student in dorm room")).isTrue();
        assertThat(PipelineJobWorker.isTalkingCut(false, 2, "Aerial drone shot over campus")).isFalse();
        assertThat(PipelineJobWorker.isTalkingCut(false, 2, "she speaks clearly in Korean: \"안녕하세요!\"")).isTrue();
    }
}
