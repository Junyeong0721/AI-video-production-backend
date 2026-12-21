package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.common.enums.*;

/**
 * S03 Step 3 AI 시안(A/B/C 안 등) 생성 요청 DTO ({@code POST /api/v1/requests/{id}/proposals}).
 *
 * <p>Step 1~2에서 확정된 기획 정보, 선택한 문서 핵심 팩트, 프롬프트 보완 인터뷰 답변,
 * 첨부 사진의 역할/설명 정보를 LLM 기획 서비스에 전달해 컷별 스토리보드 시안을 생성합니다.
 *
 * @param title          영상 제목 (필수, 최대 160자)
 * @param dept           요청 학과/부서명 (필수, 최대 80자)
 * @param purpose        제작 목적 (최대 2,000자)
 * @param durationSec    목표 영상 길이(초, 필수)
 * @param resolution     출력 해상도 ({@link VideoResolution})
 * @param aspectRatio    화면 비율 ({@link AspectRatioCode})
 * @param bgmPreset      배경음악 프리셋 ({@link BgmPresetCode})
 * @param scriptMode     대본 작성 모드 ({@link ScriptMode}, 필수)
 * @param scriptText     직접 작성 대본 또는 보완 프롬프트 텍스트 (최대 2,000자)
 * @param selectedFacts  문서에서 선택 채택한 핵심 팩트 문장 목록 (최대 20개)
 * @param clarifyAnswers Step 2 프롬프트 인터뷰 질문 ID별 답변 목록 (최대 10개 질문)
 * @param photos         시안 컷에 매핑할 첨부 사진 목록 (최대 6장, 구버전 호출 시 null 가능)
 */
public record GenerateProposalsRequestDto(
        @NotBlank @Size(max = 160) String title,
        @NotBlank @Size(max = 80) String dept,
        @Size(max = 2000) String purpose,
        @NotNull Integer durationSec,
        VideoResolution resolution,
        AspectRatioCode aspectRatio,
        BgmPresetCode bgmPreset,
        @NotNull ScriptMode scriptMode,
        @Size(max = 2000) String scriptText,
        @Size(max = 20) List<@NotNull @Size(max = 200) String> selectedFacts,
        @Size(max = 10) Map<@NotBlank @Size(max = 64) String, @NotNull @Size(max = 10) List<@NotNull @Size(max = 200) String>> clarifyAnswers,
        @Size(max = 6) List<@NotNull @Valid RequestPhotoDto> photos
) {
    /** 기존 11-인자 호환 생성자 */
    public GenerateProposalsRequestDto(
            String title,
            String dept,
            String purpose,
            Integer durationSec,
            VideoResolution resolution,
            AspectRatioCode aspectRatio,
            BgmPresetCode bgmPreset,
            ScriptMode scriptMode,
            String scriptText,
            List<String> selectedFacts,
            Map<String, List<String>> clarifyAnswers
    ) {
        this(title, dept, purpose, durationSec, resolution, aspectRatio, bgmPreset,
                scriptMode, scriptText, selectedFacts, clarifyAnswers, null);
    }
}
