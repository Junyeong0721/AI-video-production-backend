package kr.cnsu.shortsapi.common.enums.converter;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;

/**
 * {@link BgmPresetCode} ↔ DB 코드('campus_bright', 'acoustic_calm', 'trendy_beat', 'none') 자동 변환.
 */
@Converter(autoApply = true)
public class BgmPresetCodeConverter implements AttributeConverter<BgmPresetCode, String> {

    @Override
    public String convertToDatabaseColumn(BgmPresetCode attribute) {
        return attribute == null ? null : attribute.getCode();
    }

    @Override
    public BgmPresetCode convertToEntityAttribute(String dbData) {
        return dbData == null ? null : BgmPresetCode.from(dbData);
    }
}
