package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.common.enums.*;

public record GenerateProposalsRequestDto(
        @NotBlank @Size(max = 160) String title,
        @NotBlank @Size(max = 80) String dept,
        @Size(max = 2000) String purpose,
        @NotNull Integer durationSec,
        VideoResolution resolution,
        AspectRatioCode aspectRatio,
        BgmPresetCode bgmPreset,
        @NotNull ScriptMode scriptMode,
        @Size(max = 2000) String scriptText,
        @Size(max = 20) List<@NotNull @Size(max = 200) String> selectedFacts,
        @Size(max = 10) Map<@NotBlank @Size(max = 64) String, @NotNull @Size(max = 10) List<@NotNull @Size(max = 200) String>> clarifyAnswers,
        @Size(max = 6) List<@NotNull @Valid RequestPhotoDto> photos
) {
    /** 기존 11-인자 호환 생성자 */
    public GenerateProposalsRequestDto(
            String title,
            String dept,
            String purpose,
            Integer durationSec,
            VideoResolution resolution,
            AspectRatioCode aspectRatio,
            BgmPresetCode bgmPreset,
            ScriptMode scriptMode,
            String scriptText,
            List<String> selectedFacts,
            Map<String, List<String>> clarifyAnswers
    ) {
        this(title, dept, purpose, durationSec, resolution, aspectRatio, bgmPreset,
                scriptMode, scriptText, selectedFacts, clarifyAnswers, null);
    }
}
