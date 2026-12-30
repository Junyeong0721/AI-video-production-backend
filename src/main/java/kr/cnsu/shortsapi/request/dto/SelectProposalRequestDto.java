package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.Size;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.common.enums.VideoResolution;

/**
 * S03 Step 3 최종 시안 선택 및 영상 생성 착수 시 선택 옵션 덮어쓰기 요청 DTO
 * ({@code POST /api/v1/requests/{id}/proposals/{proposalId}/select}).
 *
 * @param resolution  최종 렌더링 해상도 덮어쓰기 값 (null이면 기존 설정 유지)
 * @param aspectRatio 최종 화면 비율 덮어쓰기 값 (null이면 기존 설정 유지)
 * @param bgmPreset   최종 배경음악 프리셋 덮어쓰기 값 (null이면 기존 설정 유지)
 * @param videoModel  최종 영상 AI 모델 덮어쓰기 값 (null이면 기존 설정 유지)
 */
public record SelectProposalRequestDto(
        VideoResolution resolution,
        AspectRatioCode aspectRatio,
        BgmPresetCode bgmPreset,
        @Size(max = 40) String videoModel
) {
    /** 기존 3-인자 호환 생성자 */
    public SelectProposalRequestDto(
            VideoResolution resolution,
            AspectRatioCode aspectRatio,
            BgmPresetCode bgmPreset
    ) {
        this(resolution, aspectRatio, bgmPreset, null);
    }
}