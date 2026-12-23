package kr.cnsu.shortsapi.campusmedia.dto;

import java.util.List;

/**
 * 관리자 전용 {@code www.cnsu.ac.kr} 공식 사진 동기화 요청 DTO.
 *
 * @param scopes          동기화 범위 목록 ({@code UNIVERSITY}, {@code DEPARTMENT}; 생략 시 둘 다 실행)
 * @param deptSlug        특정 학과 슬러그만 부분 동기화할 때 지정 (예: {@code "computer"}, 생략 시 14개 학과 전체)
 * @param maxPostsPerDept 학과 앨범당 최신 게시글 수집 상한 (기본 6, 범위 1~25)
 * @param maxGalleryPages 대학 홍보 포토갤러리 수집 페이지 수 (기본 3, 범위 1~5)
 */
public record CampusMediaSyncRequestDto(
        List<String> scopes,
        String deptSlug,
        Integer maxPostsPerDept,
        Integer maxGalleryPages
) {}
