package kr.cnsu.shortsapi.request.dto;

public record DownloadUrlResponseDto(
        String downloadUrl,
        String filename
) {}