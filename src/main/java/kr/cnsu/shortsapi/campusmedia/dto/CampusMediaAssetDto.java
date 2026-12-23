package kr.cnsu.shortsapi.campusmedia.dto;

import java.time.Instant;

/**
 * 충남도립대학교 공식 사진함({@code campus_media_assets}) 단건 응답 DTO.
 *
 * <p>{@code www.cnsu.ac.kr} 공식 포토갤러리·캠퍼스맵·기숙사·14개 학과 앨범에서 수집·정제한
 * 실제 캠퍼스 및 학과 실습실 사진을 스튜디오 사진함 모달 및 관리자 큐레이션 화면에 제공합니다.</p>
 */
public record CampusMediaAssetDto(
        String id,
        String scope,
        String deptSlug,
        String deptName,
        String title,
        String description,
        String sceneTag,
        String imageUrl,
        String thumbUrl,
        String sourcePageUrl,
        int width,
        int height,
        int qualityScore,
        boolean cleanRecommended,
        boolean hasBannerText,
        String sourceType,
        boolean active,
        Instant syncedAt
) {}
