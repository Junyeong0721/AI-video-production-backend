package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.NotNull;
import java.util.List;
import kr.cnsu.shortsapi.common.enums.RegenTarget;
import kr.cnsu.shortsapi.common.enums.VideoResolution;

public record PartialRegenRequestDto(
        @NotNull RegenTarget target,
        List<Integer> sceneNos,
        VideoResolution resolution,
        String comment
) {}