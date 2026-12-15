package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.common.enums.*;

public record RequestUpsertRequestDto(
        @NotBlank @Size(max = 160) String title,
        @NotBlank @Size(max = 80) String dept,
        @Size(max = 2000) String purpose,
        @NotNull Integer durationSec,
        VideoResolution resolution,
        AspectRatioCode aspectRatio,
        BgmPresetCode bgmPreset,
        @NotNull ScriptMode scriptMode,
        @Size(max = 2000) String scriptText,
        @NotBlank @Size(max = 50) String ttsVoice,
        @NotNull SubtitleStyleCode subtitleStyle,
        boolean showAiWatermark,
        @NotBlank @Size(max = 32) String desiredPublishDate,
        @Size(max = 5) List<@NotNull @Valid RequestDocumentDto> documents,
        @Size(max = 6) List<@NotNull @Valid RequestPhotoDto> photos,
        @Size(max = 3) List<@NotNull @Valid ProposalVariantDto> proposals,
        @Size(max = 64) String selectedProposalId,
        @Size(max = 10) Map<@NotBlank @Size(max = 64) String, @NotNull @Size(max = 10) List<@NotNull @Size(max = 200) String>> clarifyAnswers,
        @Size(max = 20) List<@NotNull @Size(max = 200) String> selectedFacts,
        RequestStatus status,
        Boolean includeEndingCard
) {}