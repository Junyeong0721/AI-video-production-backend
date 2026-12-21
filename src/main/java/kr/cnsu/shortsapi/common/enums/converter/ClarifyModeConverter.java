package kr.cnsu.shortsapi.common.enums.converter;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import kr.cnsu.shortsapi.common.enums.ClarifyMode;

/**
 * JPA 전역 컨버터: {@link ClarifyMode} ↔ DB 문자열 코드({@code 'single'}, {@code 'multi'}) 자동 변환.
 *
 * <p>시스템 내 역할 및 설계 이유:
 * <ul>
 *   <li>{@code video_requests.clarify_mode} 컬럼의 소문자 CHECK 제약조건과 Java enum을 일관되게 매핑합니다.</li>
 *   <li>{@code autoApply = true}로 전역 등록되어 엔티티에 별도 {@code @Convert} 선언 없이 자동 변환됩니다.</li>
 * </ul>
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
