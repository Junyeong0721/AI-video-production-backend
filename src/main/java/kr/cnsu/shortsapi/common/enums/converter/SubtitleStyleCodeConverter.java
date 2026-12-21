package kr.cnsu.shortsapi.common.enums.converter;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import kr.cnsu.shortsapi.common.enums.SubtitleStyleCode;

/**
 * JPA 전역 컨버터: {@link SubtitleStyleCode} ↔ DB 문자열 코드({@code 'clean_white'}, {@code 'highlight_yellow'}, {@code 'navy_bar'}) 자동 변환.
 *
 * <p>시스템 내 역할 및 설계 이유:
 * <ul>
 *   <li>{@code V1__init.sql}의 {@code subtitle_style} CHECK 제약조건이 {@code 'none'}을 허용하지 않으므로,
 *       DB 저장 시 {@link SubtitleStyleCode#toDbColumnCode()}를 호출해 {@code NONE}은 {@code 'clean_white'}로 기록하고
 *       실제 자막 없음 여부는 {@code clarify_answers_json._subtitleMode}에서 복원합니다.</li>
 *   <li>{@code autoApply = true} 설정으로 {@code VideoRequest}, {@code GenerationPolicy} 등의 자막 스타일 필드에 자동 적용됩니다.</li>
 * </ul>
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
