package kr.cnsu.shortsapi.request.dto;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.common.enums.*;

/**
 * 영상 제작 요청 전체 상세·목록 응답 DTO.
 */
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
        boolean includeEndingCard,
        TvcfTemplateCode tvcfTemplate,
        Map<String, Object> motionSpec,
        String videoModel
) {
    /** 하위 호환용 35-인자 생성자 (영상 모델 기본값 kling-4.0) */
    public ContentRequestResponseDto(
            Long id, String title, String dept, String requesterName, Long requesterId,
            String purpose, int durationSec, VideoResolution resolution, AspectRatioCode aspectRatio,
            BgmPresetCode bgmPreset, ScriptMode scriptMode, String scriptText, String ttsVoice,
            SubtitleStyleCode subtitleStyle, boolean showAiWatermark, String desiredPublishDate,
            RequestStatus status, int currentVersion, BigDecimal totalCostUsd, String thumbColor,
            String thumbImageUrl, String createdAt, String updatedAt,
            List<RequestDocumentDto> documents, List<RequestPhotoDto> photos,
            List<ProposalVariantDto> proposals, String selectedProposalId,
            Map<String, List<String>> clarifyAnswers, List<String> selectedFacts,
            List<StepStateDto> steps, List<VideoVersionDto> versions,
            List<ReviewEntryDto> reviews, boolean includeEndingCard,
            TvcfTemplateCode tvcfTemplate, Map<String, Object> motionSpec
    ) {
        this(id, title, dept, requesterName, requesterId, purpose, durationSec, resolution, aspectRatio,
                bgmPreset, scriptMode, scriptText, ttsVoice, subtitleStyle, showAiWatermark, desiredPublishDate,
                status, currentVersion, totalCostUsd, thumbColor, thumbImageUrl, createdAt, updatedAt,
                documents, photos, proposals, selectedProposalId, clarifyAnswers, selectedFacts,
                steps, versions, reviews, includeEndingCard, tvcfTemplate, motionSpec, "kling-4.0");
    }

    /** 하위 호환용 33-인자 생성자 */
    public ContentRequestResponseDto(
            Long id, String title, String dept, String requesterName, Long requesterId,
            String purpose, int durationSec, VideoResolution resolution, AspectRatioCode aspectRatio,
            BgmPresetCode bgmPreset, ScriptMode scriptMode, String scriptText, String ttsVoice,
            SubtitleStyleCode subtitleStyle, boolean showAiWatermark, String desiredPublishDate,
            RequestStatus status, int currentVersion, BigDecimal totalCostUsd, String thumbColor,
            String thumbImageUrl, String createdAt, String updatedAt,
            List<RequestDocumentDto> documents, List<RequestPhotoDto> photos,
            List<ProposalVariantDto> proposals, String selectedProposalId,
            Map<String, List<String>> clarifyAnswers, List<String> selectedFacts,
            List<StepStateDto> steps, List<VideoVersionDto> versions,
            List<ReviewEntryDto> reviews, boolean includeEndingCard
    ) {
        this(id, title, dept, requesterName, requesterId, purpose, durationSec, resolution, aspectRatio,
                bgmPreset, scriptMode, scriptText, ttsVoice, subtitleStyle, showAiWatermark, desiredPublishDate,
                status, currentVersion, totalCostUsd, thumbColor, thumbImageUrl, createdAt, updatedAt,
                documents, photos, proposals, selectedProposalId, clarifyAnswers, selectedFacts,
                steps, versions, reviews, includeEndingCard, TvcfTemplateCode.NONE, Map.of(), "kling-4.0");
    }
}
