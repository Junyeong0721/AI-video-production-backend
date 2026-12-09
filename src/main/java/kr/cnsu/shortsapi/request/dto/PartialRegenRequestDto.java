package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.common.enums.RegenTarget;
import kr.cnsu.shortsapi.common.enums.VideoResolution;

public record PartialRegenRequestDto(
        @NotNull RegenTarget target,
        @Size(max = 12) List<@NotNull Integer> sceneNos,
        VideoResolution resolution,
        @Size(max = 2000) String comment,
        @Size(max = 12) Map<Integer, @Size(max = 1000) String> cutPrompts
) {
    public PartialRegenRequestDto(
            RegenTarget target,
            List<Integer> sceneNos,
            VideoResolution resolution,
            String comment
    ) {
        this(target, sceneNos, resolution, comment, null);
    }
}