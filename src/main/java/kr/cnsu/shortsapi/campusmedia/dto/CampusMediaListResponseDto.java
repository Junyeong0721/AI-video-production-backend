package kr.cnsu.shortsapi.campusmedia.dto;

import java.time.Instant;
import java.util.List;

/**
 * 충남도립대학교 공식 사진함 목록·탭별 집계 응답 DTO.
 *
 * <p>프론트엔드 {@code [전체 보기] | [학교 전체] | [학과별 보기]} 탭과 14개 학과 칩의 건수를
 * 한 번의 API 호출로 제공합니다.</p>
 */
public record CampusMediaListResponseDto(
        List<CampusMediaAssetDto> items,
        int totalCount,
        int universityCount,
        int departmentCount,
        List<DepartmentCountDto> departmentCounts,
        Instant lastSyncedAt
) {
    /** 학과별 공식 사진 보유 건수 요약. */
    public record DepartmentCountDto(
            String slug,
            String name,
            int count
    ) {}
}
