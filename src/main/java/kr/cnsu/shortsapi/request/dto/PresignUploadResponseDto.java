package kr.cnsu.shortsapi.request.dto;

import java.util.Map;

/**
 * 사진 Presigned 업로드 URL 발급 응답 DTO ({@code POST /api/v1/uploads/presign}).
 *
 * <p>브라우저는 {@code uploadUrl}에 {@code headers}를 실어 {@code PUT}으로 이미지 바이너리를 전송한 뒤,
 * 업로드가 성공하면 {@code publicUrl}(HMAC 서명 포함 미리보기 URL)과 {@code fileKey}를 요청 폼에 바인딩합니다.
 * S3/R2 Presigned PUT 규격과 동일한 계약으로 설계되어 백엔드 스토리지 교체 시 프론트 수정이 불필요합니다.
 *
 * @param uploadUrl 바이너리를 {@code PUT} 전송할 1회용 업로드 엔드포인트 URL (10분 만료)
 * @param publicUrl 업로드 완료 후 포털에서 미리보기할 서명된 접근 URL ({@code /api/v1/files/photos/...?exp=...&sig=...})
 * @param fileKey   내부 스토리지 관리 키 (예: {@code "photos/<uuid>.jpg"})
 * @param headers   {@code PUT} 업로드 시 클라이언트가 반드시 포함해야 할 HTTP 헤더 맵 (예: {@code Content-Type})
 */
public record PresignUploadResponseDto(
        String uploadUrl,
        String publicUrl,
        String fileKey,
        Map<String, String> headers
) {}