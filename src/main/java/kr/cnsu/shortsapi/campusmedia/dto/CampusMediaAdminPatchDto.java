package kr.cnsu.shortsapi.campusmedia.dto;

import jakarta.validation.constraints.Size;

/**
 * 관리자 공식 사진 큐레이션(제목·설명·장면 태그·추천 여부·활성화) 수정 요청 DTO.
 */
public record CampusMediaAdminPatchDto(
        @Size(max = 200) String title,
        @Size(max = 500) String description,
        @Size(max = 32) String sceneTag,
        Boolean cleanRecommended,
        Boolean hasBannerText,
        Boolean active
) {}
