package kr.cnsu.shortsapi.common.enums.converter;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import kr.cnsu.shortsapi.common.enums.SubtitleStyleCode;

/**
 * {@link SubtitleStyleCode} ↔ DB 코드('clean_white', 'highlight_yellow', 'navy_bar') 자동 변환.
 */
@Converter(autoApply = true)
public class SubtitleStyleCodeConverter implements AttributeConverter<SubtitleStyleCode, String> {

    @Override
    public String convertToDatabaseColumn(SubtitleStyleCode attribute) {
        return attribute == null ? null : attribute.toDbColumnCode();
    }

    @Override
    public SubtitleStyleCode convertToEntityAttribute(String dbData) {
        return dbData == null ? null : SubtitleStyleCode.from(dbData);
    }
}
