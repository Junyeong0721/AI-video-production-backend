package kr.cnsu.shortsapi.campusmedia.dto;

import java.util.List;

/**
 * S03 스튜디오 1클릭 "학과 추천 공식 DSLR 자동 담기" 응답 DTO (v5.0).
 *
 * @param deptName      정규화된 대상 학과명
 * @param items         추천 공식 사진 목록 (학과 공식 DSLR/보도자료 우선 + 학교 공식 항공 1장 조합)
 * @param deptMatchedCount 대상 학과 고유 공식 사진 매칭 건수
 * @param fallbackUsed  대상 학과 실사 사진이 부족해 캠퍼스 공식 전경/기숙사 사진으로 보완했는지 여부
 * @param notice        UI 배너 안내 문구 (예: 첨단기술융합학부처럼 홈페이지 실사 미등록 시 안내)
 */
public record CampusPhotoRecommendedResponseDto(
        String deptName,
        List<CampusMediaAssetDto> items,
        int deptMatchedCount,
        boolean fallbackUsed,
        String notice
) {}
