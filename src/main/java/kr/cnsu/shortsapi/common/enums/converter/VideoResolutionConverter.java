package kr.cnsu.shortsapi.common.enums.converter;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import kr.cnsu.shortsapi.common.enums.VideoResolution;

/**
 * {@link VideoResolution} ↔ DB 코드('720p', '1080p') 자동 변환.
 * V1__init.sql의 CHECK 제약조건과 일치시키기 위해 @Enumerated(EnumType.STRING) 대신 사용합니다.
 */
@Converter(autoApply = true)
public class VideoResolutionConverter implements AttributeConverter<VideoResolution, String> {

    @Override
    public String convertToDatabaseColumn(VideoResolution attribute) {
        return attribute == null ? null : attribute.getCode();
    }

    @Override
    public VideoResolution convertToEntityAttribute(String dbData) {
        return dbData == null ? null : VideoResolution.from(dbData);
    }
}
