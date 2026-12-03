package kr.cnsu.shortsapi.request.dto;

import java.util.List;

public record RequestDocumentDto(
        String id,
        String name,
        String sizeLabel,
        List<String> facts
) {}