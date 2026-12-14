package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.common.enums.RegenTarget;
import kr.cnsu.shortsapi.common.enums.VideoResolution;

/**
 * S06 검수실 5초 구간별 부분 재생성 및 1차→2차 텍스트 지시 기반 연속 수정 요청 DTO (v2.18).
 * - revisionPrompt 지정 + sceneNos 공란 시: 직전 1차 영상의 주인공 외형(@ref_char)을 자동 고정한 채
 *   로컬 LLM이 시나리오·연출을 텍스트 수정 지시에 맞게 고쳐 v2 연속 멀티샷을 생성합니다.
 */
public record PartialRegenRequestDto(
        @NotNull RegenTarget target,
        @Size(max = 12) List<@NotNull Integer> sceneNos,
        VideoResolution resolution,
        @Size(max = 2000) String comment,
        @Size(max = 12) Map<Integer, @Size(max = 1000) String> cutPrompts,
        @Size(max = 2000) String revisionPrompt,
        Boolean keepProtagonist
) {
    public PartialRegenRequestDto(
            RegenTarget target,
            List<Integer> sceneNos,
            VideoResolution resolution,
            String comment
    ) {
        this(target, sceneNos, resolution, comment, null, null, null);
    }

    public PartialRegenRequestDto(
            RegenTarget target,
            List<Integer> sceneNos,
            VideoResolution resolution,
            String comment,
            Map<Integer, String> cutPrompts
    ) {
        this(target, sceneNos, resolution, comment, cutPrompts, null, null);
    }
}