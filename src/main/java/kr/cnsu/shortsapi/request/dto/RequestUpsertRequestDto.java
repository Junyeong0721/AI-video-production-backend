package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.common.enums.*;

/**
 * S03 영상 제작 요청 생성({@code POST /api/v1/requests}) 및 수정({@code PUT /api/v1/requests/{id}}) 공용 입력 DTO.
 */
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
        @Size(max = 50) String ttsVoice,
        @NotNull SubtitleStyleCode subtitleStyle,
        boolean showAiWatermark,
        @NotBlank @Size(max = 32) String desiredPublishDate,
        @Size(max = 5) List<@NotNull @Valid RequestDocumentDto> documents,
        @Size(max = 6) List<@NotNull @Valid RequestPhotoDto> photos,
        @Size(max = 3) List<@NotNull @Valid ProposalVariantDto> proposals,
        @Size(max = 64) String selectedProposalId,
        @Size(max = 12) Map<@NotBlank @Size(max = 64) String, @NotNull @Size(max = 10) List<@NotNull @Size(max = 200) String>> clarifyAnswers,
        @Size(max = 20) List<@NotNull @Size(max = 200) String> selectedFacts,
        RequestStatus status,
        Boolean includeEndingCard,
        TvcfTemplateCode tvcfTemplate,
        Map<String, Object> motionSpec,
        @Size(max = 40) String videoModel
) {
    /** 하위 호환용 23-인자 생성자 (영상 모델 미지정) */
    public RequestUpsertRequestDto(
            String title, String dept, String purpose, Integer durationSec,
            VideoResolution resolution, AspectRatioCode aspectRatio, BgmPresetCode bgmPreset,
            ScriptMode scriptMode, String scriptText, String ttsVoice,
            SubtitleStyleCode subtitleStyle, boolean showAiWatermark, String desiredPublishDate,
            List<RequestDocumentDto> documents, List<RequestPhotoDto> photos,
            List<ProposalVariantDto> proposals, String selectedProposalId,
            Map<String, List<String>> clarifyAnswers, List<String> selectedFacts,
            RequestStatus status, Boolean includeEndingCard,
            TvcfTemplateCode tvcfTemplate, Map<String, Object> motionSpec
    ) {
        this(title, dept, purpose, durationSec, resolution, aspectRatio, bgmPreset,
                scriptMode, scriptText, ttsVoice, subtitleStyle, showAiWatermark, desiredPublishDate,
                documents, photos, proposals, selectedProposalId, clarifyAnswers, selectedFacts,
                status, includeEndingCard, tvcfTemplate, motionSpec, null);
    }

    /** 하위 호환용 21-인자 생성자 (TVCF 템플릿·영상 모델 미지정) */
    public RequestUpsertRequestDto(
            String title, String dept, String purpose, Integer durationSec,
            VideoResolution resolution, AspectRatioCode aspectRatio, BgmPresetCode bgmPreset,
            ScriptMode scriptMode, String scriptText, String ttsVoice,
            SubtitleStyleCode subtitleStyle, boolean showAiWatermark, String desiredPublishDate,
            List<RequestDocumentDto> documents, List<RequestPhotoDto> photos,
            List<ProposalVariantDto> proposals, String selectedProposalId,
            Map<String, List<String>> clarifyAnswers, List<String> selectedFacts,
            RequestStatus status, Boolean includeEndingCard
    ) {
        this(title, dept, purpose, durationSec, resolution, aspectRatio, bgmPreset,
                scriptMode, scriptText, ttsVoice, subtitleStyle, showAiWatermark, desiredPublishDate,
                documents, photos, proposals, selectedProposalId, clarifyAnswers, selectedFacts,
                status, includeEndingCard, TvcfTemplateCode.NONE, null, null);
    }
}
