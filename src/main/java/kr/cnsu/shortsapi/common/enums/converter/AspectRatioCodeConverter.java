package kr.cnsu.shortsapi.common.enums.converter;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;

/**
 * JPA 전역 컨버터: {@link AspectRatioCode} ↔ DB 문자열 코드({@code '16:9'}, {@code '9:16'}) 자동 변환.
 *
 * <p>시스템 내 역할 및 설계 이유:
 * <ul>
 *   <li>PostgreSQL 테이블({@code video_requests} 등)의 CHECK 제약조건이 Java enum 상수명({@code PORTRAIT_9_16})이 아니라
 *       표준 비율 문자열({@code '9:16'})을 사용하므로 {@code @Enumerated(EnumType.STRING)} 대신 이 컨버터를 사용합니다.</li>
 *   <li>{@code autoApply = true}로 등록되어 모든 엔티티의 {@link AspectRatioCode} 필드에 별도 {@code @Convert} 없이 자동 적용됩니다.</li>
 * </ul>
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
