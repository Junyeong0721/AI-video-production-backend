package kr.cnsu.shortsapi.request.dto;

import java.util.List;
import kr.cnsu.shortsapi.common.enums.ProposalCode;

public record ProposalVariantDto(
        String id,
        ProposalCode code,
        String name,
        String tone,
        List<ProposalSceneDto> scenes
) {}