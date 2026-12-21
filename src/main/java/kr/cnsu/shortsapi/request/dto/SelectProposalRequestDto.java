package kr.cnsu.shortsapi.request.dto;

import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.common.enums.VideoResolution;

/**
 * S03 Step 3 최종 시안 선택 및 영상 생성 착수 시 선택 옵션 덮어쓰기 요청 DTO
 * ({@code POST /api/v1/requests/{id}/proposals/{proposalId}/select}).
 *
 * <p>요청 본문 자체가 선택 사항({@code required = false})이며, 시안 확정 직전에 해상도·화면비·BGM만
 * 최종 조정하고 싶을 때 null이 아닌 필드만 반영하여 파이프라인을 시작합니다.
 *
 * @param resolution  최종 렌더링 해상도 덮어쓰기 값 (null이면 기존 설정 유지)
 * @param aspectRatio 최종 화면 비율 덮어쓰기 값 (null이면 기존 설정 유지)
 * @param bgmPreset   최종 배경음악 프리셋 덮어쓰기 값 (null이면 기존 설정 유지)
 */
public record SelectProposalRequestDto(
        VideoResolution resolution,
        AspectRatioCode aspectRatio,
        BgmPresetCode bgmPreset
) {}