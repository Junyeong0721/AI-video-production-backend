package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;

/**
 * S03 Step 2 다중 턴 프롬프트 보완 인터뷰 요청 DTO ({@code POST /api/v1/requests/{id}/clarify}).
 *
 * <p>사용자가 Step 1에서 입력한 기본 기획 정보·첨부 문서·첨부 사진(역할/설명 포함)과
 * 이전 인터뷰 대화 이력을 함께 보내면, AI 코치가 10개 기획 체크리스트 슬롯을 채우고
 * 부족한 부분에 대한 후속 질문과 보완된 프롬프트 미리보기를 돌려줍니다 (v2.16 하위 호환 유지).
 *
 * @param title             영상 제목 (필수, 최대 160자)
 * @param dept              요청 학과/부서명 (필수, 최대 80자)
 * @param purpose           제작 목적 및 핵심 전달 메시지 (최대 2,000자)
 * @param durationSec       목표 영상 길이(초, 필수)
 * @param documentIds       Step 1에서 첨부한 입시 안내 문서 ID 목록 (최대 10건)
 * @param draftPrompt       사용자가 작성한 초안 프롬프트 또는 메모 (최대 2,000자)
 * @param aspectRatio       화면 비율 코드 (예: {@code "9:16"}, {@code "16:9"})
 * @param resolution        목표 해상도 문자열 (예: {@code "720p"}, {@code "1080p"})
 * @param bgmPreset         선택된 배경음악 프리셋 코드
 * @param subtitleStyle     선택된 자막 스타일 코드
 * @param photoCount        첨부 사진 개수 (0~6장)
 * @param autoFillRemaining 남은 미입력 슬롯을 AI가 자동 추론해 채울지 여부
 * @param currentSlots      지금까지 채워진 슬롯 맵 ({@code slotKey -> value}, 최대 20개)
 * @param conversation      이전 인터뷰 대화 턴 목록 (최대 16턴)
 * @param photos            첨부 사진 메타데이터 목록 (역할·장면 태그·설명 연동, 최대 6장)
 */
public record ClarifyRequestDto(
        @NotBlank @Size(max = 160) String title,
        @NotBlank @Size(max = 80) String dept,
        @Size(max = 2000) String purpose,
        @NotNull Integer durationSec,
        @Size(max = 10) List<@NotNull @Size(max = 64) String> documentIds,
        @Size(max = 2000) String draftPrompt,
        @Size(max = 16) String aspectRatio,
        @Size(max = 16) String resolution,
        @Size(max = 32) String bgmPreset,
        @Size(max = 32) String subtitleStyle,
        @Min(0) @Max(6) Integer photoCount,
        Boolean autoFillRemaining,
        @Size(max = 20) Map<@NotBlank @Size(max = 40) String, @Size(max = 400) String> currentSlots,
        @Size(max = 16) List<@NotNull @Valid PromptInterviewTurnDto> conversation,
        @Size(max = 6) List<@NotNull @Valid RequestPhotoDto> photos
) {
    /** 기존 14-인자 호환 생성자 */
    public ClarifyRequestDto(
            String title,
            String dept,
            String purpose,
            Integer durationSec,
            List<String> documentIds,
            String draftPrompt,
            String aspectRatio,
            String resolution,
            String bgmPreset,
            String subtitleStyle,
            Integer photoCount,
            Boolean autoFillRemaining,
            Map<String, String> currentSlots,
            List<PromptInterviewTurnDto> conversation
    ) {
        this(title, dept, purpose, durationSec, documentIds, draftPrompt, aspectRatio, resolution,
                bgmPreset, subtitleStyle, photoCount, autoFillRemaining, currentSlots, conversation, null);
    }
}
