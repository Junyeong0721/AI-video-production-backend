package kr.cnsu.shortsapi.request.dto;

import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.common.enums.VideoResolution;

public record SelectProposalRequestDto(
        VideoResolution resolution,
        AspectRatioCode aspectRatio,
        BgmPresetCode bgmPreset
) {}