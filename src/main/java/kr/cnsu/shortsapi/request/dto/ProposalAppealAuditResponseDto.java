package kr.cnsu.shortsapi.request.dto;

import java.util.List;

/**
 * v6.0 Step 3 결제 전 $0 Pre-Flight 수험생·공모전 심사위원 스토리 사전 진단 응답 DTO.
 */
public record ProposalAppealAuditResponseDto(
        String proposalId,
        String model,
        int appealScore,
        String grade,
        int hookPower,
        int storyEmotion,
        int visualAction,
        int enrollDesire,
        int schoolIdentity,
        int lcutActionCount,
        int totalSceneCount,
        boolean wardrobeLocked,
        List<String> brochureWarnings,
        String teenReaction,
        String judgeVerdict,
        List<String> topImprovements
) {}
