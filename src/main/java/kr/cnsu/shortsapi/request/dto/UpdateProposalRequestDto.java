package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

public record UpdateProposalRequestDto(
        @NotEmpty @Size(max = 12) List<@NotNull @Valid UpdateProposalSceneItemDto> scenes
) {}