package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * S03 Step 3 시안 장면(컷) 일괄 수정 요청 DTO
 * ({@code PATCH /api/v1/requests/{id}/proposals/{proposalId}}).
 *
 * <p>사용자가 AI가 만든 시안을 확정하기 전에 컷별 내레이션·영문 영상 프롬프트·매핑 사진을
 * 직접 다듬어 저장할 때 사용합니다.
 *
 * @param scenes 수정할 장면 항목 목록 (1~12컷, 각 항목 유효성 검증 필수)
 */
public record UpdateProposalRequestDto(
        @NotEmpty @Size(max = 12) List<@NotNull @Valid UpdateProposalSceneItemDto> scenes
) {}