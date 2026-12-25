package kr.cnsu.shortsapi.campusmedia.dto;

import java.util.List;

/**
 * 충남도립대학교 14개 학과 스토리텔링 DNA 응답 DTO (v5.0).
 * S03 스튜디오에서 학과 선택 시 고3 공감 훅·반전 포인트·공식 팩트·진로 선망·실습복 아크를 1클릭 채우기로 노출합니다.
 */
public record DepartmentDnaResponseDto(
        String deptName,
        String teenHookKo,
        String misconceptionTwistKo,
        String careerPayoffKo,
        String verifiedDeptFactKo,
        String universityKillerFactsKo,
        String practiceAttireArcNote,
        String suggestedTitle,
        String suggestedPurpose,
        String suggestedScript
) {}
