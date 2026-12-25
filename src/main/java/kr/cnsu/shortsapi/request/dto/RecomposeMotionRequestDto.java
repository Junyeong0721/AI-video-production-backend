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
 * S06 검수실 $0 통합 리마스터(자막·TVCF 모션 타이포·색보정·1080p CAS·엔딩카드·AI BGM·Foley) 요청 DTO (v5.0).
 *
 * <p>Kling API를 다시 호출하지 않고 저장된 클린 마스터({@code *-raw.mp4}) 및
 * 인물 알파 매트({@code *-matte.mp4}) 위에서 수정된 자막 큐·거대 헤드라인·엔딩카드 문구·색보정·1080p CAS·
 * MusicGen 사이드체인 BGM·MMAudio Foley를 단일 패스로 약 10~20초 만에 무료($0) 원자적 재합성합니다.</p>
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
        Boolean foleyEnabled
) {
    public RecomposeMotionRequestDto(
            TvcfTemplateCode tvcfTemplate,
            Map<String, Object> motionSpec,
            SubtitleStyleCode subtitleStyle,
            Boolean includeEndingCard,
            Boolean sfxEnabled
    ) {
        this(tvcfTemplate, motionSpec, subtitleStyle, includeEndingCard, sfxEnabled, false, null, null, false, null, null);
    }

    public RecomposeMotionRequestDto(
            TvcfTemplateCode tvcfTemplate,
            Map<String, Object> motionSpec,
            SubtitleStyleCode subtitleStyle,
            Boolean includeEndingCard,
            Boolean sfxEnabled,
            Boolean refreshMatte
    ) {
        this(tvcfTemplate, motionSpec, subtitleStyle, includeEndingCard, sfxEnabled, refreshMatte, null, null, false, null, null);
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
        this(tvcfTemplate, motionSpec, subtitleStyle, includeEndingCard, sfxEnabled, refreshMatte, bgmPreset, null, false, null, null);
    }
}
