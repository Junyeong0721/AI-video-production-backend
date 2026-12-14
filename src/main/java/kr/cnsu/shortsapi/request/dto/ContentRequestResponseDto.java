package kr.cnsu.shortsapi.request.dto;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.common.enums.*;

public record ContentRequestResponseDto(
        Long id,
        String title,
        String dept,
        String requesterName,
        Long requesterId,
        String purpose,
        int durationSec,
        VideoResolution resolution,
        AspectRatioCode aspectRatio,
        BgmPresetCode bgmPreset,
        ScriptMode scriptMode,
        String scriptText,
        String ttsVoice,
        SubtitleStyleCode subtitleStyle,
        boolean showAiWatermark,
        String desiredPublishDate,
        RequestStatus status,
        int currentVersion,
        BigDecimal totalCostUsd,
        String thumbColor,
        String thumbImageUrl,
        String createdAt,
        String updatedAt,
        List<RequestDocumentDto> documents,
        List<RequestPhotoDto> photos,
        List<ProposalVariantDto> proposals,
        String selectedProposalId,
        Map<String, List<String>> clarifyAnswers,
        List<String> selectedFacts,
        List<StepStateDto> steps,
        List<VideoVersionDto> versions,
        List<ReviewEntryDto> reviews,
        boolean includeEndingCard
) {}