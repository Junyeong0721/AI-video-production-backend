package kr.cnsu.shortsapi.request.dto;

import java.util.Map;

public record PresignUploadResponseDto(
        String uploadUrl,
        String publicUrl,
        String fileKey,
        Map<String, String> headers
) {}