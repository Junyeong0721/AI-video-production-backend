package kr.cnsu.shortsapi.request.dto;

public record DownloadUrlResponse(
        String downloadUrl,
        String filename
) {}