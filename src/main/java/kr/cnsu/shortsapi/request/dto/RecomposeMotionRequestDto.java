package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.common.enums.SubtitleStyleCode;
import kr.cnsu.shortsapi.common.enums.TvcfTemplateCode;

/**
 * S06 검수실 $0 통합 리마스터(자막·방송 성우 재녹음·모션 타이틀·색보정·1080p·엔딩카드·AI BGM) 요청 DTO (v7.0).
 *
 * <p>Kling API를 다시 호출하지 않고 저장된 클린 마스터({@code *-raw.mp4}) 및
 * 인물 알파 매트({@code *-matte.mp4}) 위에서 수정된 자막 큐·방송 성우 보이스오버 재녹음($0)·
 * 모션 타이틀·엔딩카드 문구·색보정·MusicGen 사이드체인 BGM을 무료($0) 원자적 재합성합니다.</p>
 */
public record RecomposeMotionRequestDto(
        TvcfTemplateCode tvcfTemplate,
        Map<String, Object> motionSpec,
        SubtitleStyleCode subtitleStyle,
        Boolean includeEndingCard,
        Boolean sfxEnabled,
        Boolean refreshMatte,
        BgmPresetCode bgmPreset,
        @Size(max = 30) List<@NotNull @Valid SubtitleCueDto> cues,
        Boolean autoAlignTiming,
        Map<String, String> endingCard,
        Boolean foleyEnabled,
        Boolean reRecordVoiceover,
        String ttsVoice
) {
    public RecomposeMotionRequestDto(
            TvcfTemplateCode tvcfTemplate,
            Map<String, Object> motionSpec,
            SubtitleStyleCode subtitleStyle,
            Boolean includeEndingCard,
            Boolean sfxEnabled
    ) {
        this(tvcfTemplate, motionSpec, subtitleStyle, includeEndingCard, sfxEnabled, false, null, null, false, null, null, false, null);
    }

    public RecomposeMotionRequestDto(
            TvcfTemplateCode tvcfTemplate,
            Map<String, Object> motionSpec,
            SubtitleStyleCode subtitleStyle,
            Boolean includeEndingCard,
            Boolean sfxEnabled,
            Boolean refreshMatte
    ) {
        this(tvcfTemplate, motionSpec, subtitleStyle, includeEndingCard, sfxEnabled, refreshMatte, null, null, false, null, null, false, null);
    }

    public RecomposeMotionRequestDto(
            TvcfTemplateCode tvcfTemplate,
            Map<String, Object> motionSpec,
            SubtitleStyleCode subtitleStyle,
            Boolean includeEndingCard,
            Boolean sfxEnabled,
            Boolean refreshMatte,
            BgmPresetCode bgmPreset
    ) {
        this(tvcfTemplate, motionSpec, subtitleStyle, includeEndingCard, sfxEnabled, refreshMatte, bgmPreset, null, false, null, null, false, null);
    }

    public RecomposeMotionRequestDto(
            TvcfTemplateCode tvcfTemplate,
            Map<String, Object> motionSpec,
            SubtitleStyleCode subtitleStyle,
            Boolean includeEndingCard,
            Boolean sfxEnabled,
            Boolean refreshMatte,
            BgmPresetCode bgmPreset,
            List<SubtitleCueDto> cues,
            Boolean autoAlignTiming,
            Map<String, String> endingCard,
            Boolean foleyEnabled
    ) {
        this(tvcfTemplate, motionSpec, subtitleStyle, includeEndingCard, sfxEnabled, refreshMatte, bgmPreset,
                cues, autoAlignTiming, endingCard, foleyEnabled, false, null);
    }
}
