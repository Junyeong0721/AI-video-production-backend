package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.common.enums.*;

public record GenerateProposalsRequestDto(
        @NotBlank String title,
        @NotBlank String dept,
        String purpose,
        @NotNull Integer durationSec,
        VideoResolution resolution,
        AspectRatioCode aspectRatio,
        BgmPresetCode bgmPreset,
        @NotNull ScriptMode scriptMode,
        String scriptText,
        List<String> selectedFacts,
        Map<String, List<String>> clarifyAnswers
) {}