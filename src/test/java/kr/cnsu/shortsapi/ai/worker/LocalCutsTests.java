package kr.cnsu.shortsapi.ai.worker;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 연속 영상 분할 시 탐지된 시각 전환점 목록의 개수·순서·최소 간격·유한값 검증을 테스트한다.
 */
class LocalCutsTests {

    @Test
    void rejectMissingOutOfOrderAndInvalidTiming() {
        assertThat(PipelineJobWorker.validCuts(List.of(3.0, 8.0, 13.5, 19.5, 25.0), 6, 30.0)).isTrue();
        assertThat(PipelineJobWorker.validCuts(List.of(3.0, 8.0), 6, 30.0)).isFalse();
        assertThat(PipelineJobWorker.validCuts(List.of(8.0, 3.0), 3, 15.0)).isFalse();
        assertThat(PipelineJobWorker.validCuts(List.of(3.0, 15.0), 3, 15.0)).isFalse();
        assertThat(PipelineJobWorker.validCuts(List.of(3.0, Double.NaN), 3, 15.0)).isFalse();
    }
}
