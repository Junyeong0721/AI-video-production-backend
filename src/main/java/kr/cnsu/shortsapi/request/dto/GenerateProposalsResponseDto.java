package kr.cnsu.shortsapi.request.dto;

import java.math.BigDecimal;
import java.util.List;
import kr.cnsu.shortsapi.common.enums.RequestStatus;

/**
 * S03 Step 3 AI 시안 생성 완료 응답 DTO ({@code POST /api/v1/requests/{id}/proposals}).
 *
 * <p>생성된 다중 시안 목록과 갱신된 요청 상태, 이번 시안 기획 단계에서 발생한 LLM 비용을 반환합니다.
 *
 * @param status            시안 생성 완료 후 전이된 요청 상태 ({@link RequestStatus})
 * @param proposals         생성된 시안 변형(A/B/C 안 등) 및 컷별 스토리보드 목록
 * @param generationCostUsd 이번 시안 생성 호출에서 발생한 AI API 비용(USD)
 */
public record GenerateProposalsResponseDto(
        RequestStatus status,
        List<ProposalVariantDto> proposals,
        BigDecimal generationCostUsd
) {}