package kr.cnsu.shortsapi.common.enums.converter;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;

/**
 * {@link AspectRatioCode} ↔ DB 코드('16:9', '9:16') 자동 변환.
 */
@Converter(autoApply = true)
public class AspectRatioCodeConverter implements AttributeConverter<AspectRatioCode, String> {

    @Override
    public String convertToDatabaseColumn(AspectRatioCode attribute) {
        return attribute == null ? null : attribute.getCode();
    }

    @Override
    public AspectRatioCode convertToEntityAttribute(String dbData) {
        return dbData == null ? null : AspectRatioCode.from(dbData);
    }
}
