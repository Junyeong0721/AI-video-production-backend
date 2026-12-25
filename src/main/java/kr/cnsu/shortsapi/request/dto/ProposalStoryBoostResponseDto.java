package kr.cnsu.shortsapi.request.dto;

/**
 * v6.0 Step 3 결제 전 $0 1클릭 대상급 스토리 자동 강화 응답 DTO.
 * 강화된 시안(컷별 대본·영문 연출·L-Cut·사진)과 강화 전/후 Pre-Flight 심사 점수를 함께 반환합니다.
 */
public record ProposalStoryBoostResponseDto(
        ProposalVariantDto proposal,
        ProposalAppealAuditResponseDto beforeAudit,
        ProposalAppealAuditResponseDto afterAudit
) {}
