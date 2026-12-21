package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import kr.cnsu.shortsapi.common.enums.SubtitleStyleCode;

/**
 * S06 검수실 $0 자막 교정 · 스타일 전환 · 음성 싱크 자동 정렬 · 공식 엔딩카드 토글 요청 DTO
 * ({@code PATCH /api/v1/requests/{id}/versions/{version}/subtitles}, v2.19).
 *
 * <p>유료 AI 모델(LLM/영상/TTS)을 재호출하지 않고, 보관된 워터마크/자막 미부착 클린 마스터
 * ({@code *-raw.mp4}) 위에 수정된 자막·스타일·엔딩카드만 FFmpeg로 즉시 재합성하는 $0 편집 요청입니다.
 *
 * @param cues              교정된 자막 타임코드 목록 (1~30개, 각 항목 유효성 검증 필수)
 * @param subtitleStyle     변경할 자막 스타일 ({@link SubtitleStyleCode}, 자막 없음 포함, null이면 기존 스타일 유지)
 * @param autoAlignTiming   음성(TTS) 발화 길이에 맞춰 자막 타임코드를 자동 재정렬할지 여부
 * @param includeEndingCard 영상 말미 충남도립대학교 공식 엔딩카드 삽입 토글 (null이면 기존 설정 유지)
 */
public record UpdateSubtitlesRequestDto(
        @NotEmpty @Size(max = 30) List<@NotNull @Valid SubtitleCueDto> cues,
        SubtitleStyleCode subtitleStyle,
        Boolean autoAlignTiming,
        Boolean includeEndingCard
) {
    /** 하위 호환용 1-인자 생성자 (자막 문구/타임코드만 교정) */
    public UpdateSubtitlesRequestDto(List<SubtitleCueDto> cues) {
        this(cues, null, null, null);
    }

    /** 하위 호환용 3-인자 생성자 (엔딩카드 토글 미지정) */
    public UpdateSubtitlesRequestDto(List<SubtitleCueDto> cues, SubtitleStyleCode subtitleStyle, Boolean autoAlignTiming) {
        this(cues, subtitleStyle, autoAlignTiming, null);
    }
}