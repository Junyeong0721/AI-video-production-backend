package kr.cnsu.shortsapi.common.enums.converter;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;

/**
 * JPA 전역 컨버터: {@link BgmPresetCode} ↔ DB 문자열 코드({@code 'campus_bright'}, {@code 'acoustic_calm'}, {@code 'trendy_beat'}, {@code 'none'}) 자동 변환.
 *
 * <p>시스템 내 역할 및 설계 이유:
 * <ul>
 *   <li>DB 스키마의 소문자 스네이크 코드 및 CHECK 제약조건과 Java enum 상수명 간의 불일치를 해소합니다.</li>
 *   <li>{@code autoApply = true} 설정으로 {@code VideoRequest}, {@code GenerationPolicy} 등 모든 엔티티 필드에 자동 적용됩니다.</li>
 * </ul>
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
