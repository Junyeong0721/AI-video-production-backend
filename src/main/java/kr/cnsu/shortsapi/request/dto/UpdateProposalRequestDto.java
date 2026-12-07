package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.util.List;

public record UpdateProposalRequestDto(
        @NotEmpty List<@NotNull @Valid UpdateProposalSceneItemDto> scenes
) {}