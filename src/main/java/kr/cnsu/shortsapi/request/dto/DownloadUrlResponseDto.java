package kr.cnsu.shortsapi.request.dto;

/**
 * S06 검수실 영상 버전 MP4 다운로드 URL 발급 응답 DTO ({@code GET /api/v1/requests/{id}/versions/{version}/download}).
 *
 * <p>{@code MediaUrlSigner.DOWNLOAD_TTL_SECONDS}(10분) 만료 서명이 부착된 다운로드 링크와
 * 브라우저 저장 대화상자에 권장할 파일명을 함께 반환합니다.
 *
 * @param downloadUrl 10분 만료 HMAC 서명이 부착된 영상 다운로드 URL
 * @param filename    사용자에게 제안할 안전한 다운로드 파일명 (예: {@code "수시모집_홍보_v2.mp4"})
 */
public record DownloadUrlResponseDto(
        String downloadUrl,
        String filename
) {}