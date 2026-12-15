package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record PresignUploadRequestDto(
        @NotBlank @Size(max = 255) String fileName,
        @NotBlank @Size(max = 100) String contentType,
        @Min(1) @Max(15 * 1024 * 1024) long sizeBytes,
        Boolean portraitConsentConfirmed
) {
    public PresignUploadRequestDto(String fileName, String contentType, long sizeBytes) {
        this(fileName, contentType, sizeBytes, null);
    }
}