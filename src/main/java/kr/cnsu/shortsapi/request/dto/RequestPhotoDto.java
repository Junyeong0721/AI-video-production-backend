package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.Size;
import kr.cnsu.shortsapi.common.enums.PhotoRole;

public record RequestPhotoDto(
        @Size(max = 64) String id,
        @Size(max = 255) String name,
        @Size(max = 16) String color,
        @Size(max = 2048) String imageUrl,
        PhotoRole role,
        @Size(max = 40) String sceneTag,
        @Size(max = 300) String description
) {
    /** 기존 5-인자 호환 생성자 */
    public RequestPhotoDto(
            String id,
            String name,
            String color,
            String imageUrl,
            PhotoRole role
    ) {
        this(id, name, color, imageUrl, role, null, null);
    }
}
