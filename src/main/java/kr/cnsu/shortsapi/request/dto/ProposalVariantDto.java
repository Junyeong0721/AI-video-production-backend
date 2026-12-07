package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import kr.cnsu.shortsapi.common.enums.ProposalCode;

public record ProposalVariantDto(
        @Size(max = 64) String id,
        ProposalCode code,
        @Size(max = 120) String name,
        @Size(max = 200) String tone,
        @Size(max = 12) List<@NotNull @Valid ProposalSceneDto> scenes
) {}
