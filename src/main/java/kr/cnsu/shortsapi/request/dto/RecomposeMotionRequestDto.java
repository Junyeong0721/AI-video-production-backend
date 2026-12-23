package kr.cnsu.shortsapi.request.dto;

import java.util.Map;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.common.enums.SubtitleStyleCode;
import kr.cnsu.shortsapi.common.enums.TvcfTemplateCode;

/**
 * S06 검수실 $0 TVCF 모션 타이포그래피 · 자막 · 효과음 · AI 맞춤 BGM 즉시 재합성 요청 DTO.
 *
 * <p>Kling API를 다시 호출하지 않고 저장된 클린 마스터({@code *-raw.mp4}) 및
 * 인물 알파 매트({@code *-matte.mp4})에 새 TVCF 모션 오버레이·타이포 카피·자막 프리셋·SFX·MusicGen 사이드체인 BGM만
 * 약 10~20초 만에 무료($0)로 재합성합니다.</p>
 */
public record RecomposeMotionRequestDto(
        TvcfTemplateCode tvcfTemplate,
        Map<String, Object> motionSpec,
        SubtitleStyleCode subtitleStyle,
        Boolean includeEndingCard,
        Boolean sfxEnabled,
        Boolean refreshMatte,
        BgmPresetCode bgmPreset
) {
    public RecomposeMotionRequestDto(
            TvcfTemplateCode tvcfTemplate,
            Map<String, Object> motionSpec,
            SubtitleStyleCode subtitleStyle,
            Boolean includeEndingCard,
            Boolean sfxEnabled
    ) {
        this(tvcfTemplate, motionSpec, subtitleStyle, includeEndingCard, sfxEnabled, false, null);
    }

    public RecomposeMotionRequestDto(
            TvcfTemplateCode tvcfTemplate,
            Map<String, Object> motionSpec,
            SubtitleStyleCode subtitleStyle,
            Boolean includeEndingCard,
            Boolean sfxEnabled,
            Boolean refreshMatte
    ) {
        this(tvcfTemplate, motionSpec, subtitleStyle, includeEndingCard, sfxEnabled, refreshMatte, null);
    }
}
