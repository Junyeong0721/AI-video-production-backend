package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import java.util.List;

public record UpdateProposalRequestDto(
        @NotEmpty List<@Valid UpdateProposalSceneItemDto> scenes
) {}