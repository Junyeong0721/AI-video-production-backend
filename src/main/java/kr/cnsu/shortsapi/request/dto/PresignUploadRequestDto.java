package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 사진 Presigned 업로드 URL 발급 요청 DTO ({@code POST /api/v1/uploads/presign}).
 *
 * <p>S03 제작 요청 화면에서 캠퍼스·학과 사진을 올리기 직전 {@code UploadController.presign}으로 전송됩니다.
 * 실제 파일 크기는 스토리지 서비스에서 사진 정책(10MB 이하)으로 한 번 더 엄격하게 검증하며,
 * {@code portraitConsentConfirmed}가 {@code true}가 아니면 초상권·저작권 보호 정책에 따라 발급이 거절됩니다.
 *
 * @param fileName                 업로드할 원본 파일명 (필수, 최대 255자, 감사 로그 기록용)
 * @param contentType              파일 MIME 타입 (필수, 최대 100자, {@code image/jpeg}, {@code image/png}, {@code image/webp}만 허용)
 * @param sizeBytes                업로드할 파일 크기(바이트, 1B ~ 15MB DTO 검증 + 서비스 10MB 상한 적용)
 * @param portraitConsentConfirmed 초상권·저작권 사용 동의 체크 여부 ({@code true} 필수)
 */
public record PresignUploadRequestDto(
        @NotBlank @Size(max = 255) String fileName,
        @NotBlank @Size(max = 100) String contentType,
        @Min(1) @Max(15 * 1024 * 1024) long sizeBytes,
        Boolean portraitConsentConfirmed
) {
    /** 하위 호환/테스트용 3-인자 생성자 (초상권 동의 미지정 → {@code null}) */
    public PresignUploadRequestDto(String fileName, String contentType, long sizeBytes) {
        this(fileName, contentType, sizeBytes, null);
    }
}