package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import kr.cnsu.shortsapi.common.enums.RegenTarget;
import kr.cnsu.shortsapi.common.enums.VideoResolution;

public record PartialRegenRequestDto(
        @NotNull RegenTarget target,
        @Size(max = 12) List<@NotNull Integer> sceneNos,
        VideoResolution resolution,
        @Size(max = 2000) String comment
) {}