package kr.cnsu.shortsapi.campusmedia.dto;

import java.util.List;

/**
 * {@code www.cnsu.ac.kr} 공식 사진 동기화 실행 결과 요약 DTO.
 */
public record CampusMediaSyncResultDto(
        int importedCount,
        int updatedCount,
        int skippedLowResOrPoster,
        int rejectedExternalOrCnu,
        int failedCount,
        List<String> departmentsSynced,
        String summary
) {}
