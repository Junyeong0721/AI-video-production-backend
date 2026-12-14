package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import kr.cnsu.shortsapi.common.enums.SubtitleStyleCode;

/**
 * S06 검수실 $0 자막 교정·스타일 전환(자막 없음 포함)·음성 싱크 자동 정렬·공식 엔딩카드 토글 요청 DTO (v2.19).
 */
public record UpdateSubtitlesRequestDto(
        @NotEmpty @Size(max = 30) List<@NotNull @Valid SubtitleCueDto> cues,
        SubtitleStyleCode subtitleStyle,
        Boolean autoAlignTiming,
        Boolean includeEndingCard
) {
    public UpdateSubtitlesRequestDto(List<SubtitleCueDto> cues) {
        this(cues, null, null, null);
    }

    public UpdateSubtitlesRequestDto(List<SubtitleCueDto> cues, SubtitleStyleCode subtitleStyle, Boolean autoAlignTiming) {
        this(cues, subtitleStyle, autoAlignTiming, null);
    }
}