package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

public record PresignUploadRequestDto(
        @NotBlank String fileName,
        @NotBlank String contentType,
        @Min(1) @Max(15 * 1024 * 1024) long sizeBytes,
        Boolean portraitConsentConfirmed
) {
    public PresignUploadRequestDto(String fileName, String contentType, long sizeBytes) {
        this(fileName, contentType, sizeBytes, null);
    }
}