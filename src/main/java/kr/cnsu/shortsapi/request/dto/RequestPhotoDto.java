package kr.cnsu.shortsapi.request.dto;

import kr.cnsu.shortsapi.common.enums.PhotoRole;

public record RequestPhotoDto(
        String id,
        String name,
        String color,
        String imageUrl,
        PhotoRole role
) {}