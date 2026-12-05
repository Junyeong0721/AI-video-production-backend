package kr.cnsu.shortsapi.common.enums.converter;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import kr.cnsu.shortsapi.common.enums.ClarifyMode;

/**
 * {@link ClarifyMode} ↔ DB 코드('single', 'multi') 자동 변환.
 */
@Converter(autoApply = true)
public class ClarifyModeConverter implements AttributeConverter<ClarifyMode, String> {

    @Override
    public String convertToDatabaseColumn(ClarifyMode attribute) {
        return attribute == null ? null : attribute.getCode();
    }

    @Override
    public ClarifyMode convertToEntityAttribute(String dbData) {
        return dbData == null ? null : ClarifyMode.from(dbData);
    }
}
