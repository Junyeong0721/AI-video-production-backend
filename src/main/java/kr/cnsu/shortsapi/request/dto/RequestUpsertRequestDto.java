package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.common.enums.*;

public record RequestUpsertRequestDto(
        @NotBlank @Size(max = 160) String title,
        @NotBlank @Size(max = 80) String dept,
        String purpose,
        @NotNull Integer durationSec,
        VideoResolution resolution,
        AspectRatioCode aspectRatio,
        BgmPresetCode bgmPreset,
        @NotNull ScriptMode scriptMode,
        String scriptText,
        @NotBlank String ttsVoice,
        @NotNull SubtitleStyleCode subtitleStyle,
        boolean showAiWatermark,
        @NotBlank String desiredPublishDate,
        List<RequestDocumentDto> documents,
        List<RequestPhotoDto> photos,
        List<ProposalVariantDto> proposals,
        String selectedProposalId,
        Map<String, List<String>> clarifyAnswers,
        List<String> selectedFacts,
        RequestStatus status
) {}