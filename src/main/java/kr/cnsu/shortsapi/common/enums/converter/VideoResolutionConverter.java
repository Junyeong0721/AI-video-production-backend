package kr.cnsu.shortsapi.common.enums.converter;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import kr.cnsu.shortsapi.common.enums.VideoResolution;

/**
 * JPA 전역 컨버터: {@link VideoResolution} ↔ DB 문자열 코드({@code '720p'}, {@code '1080p'}) 자동 변환.
 *
 * <p>시스템 내 역할 및 설계 이유:
 * <ul>
 *   <li>Java 식별자 규칙상 enum 이름이 숫자로 시작할 수 없어({@code P720}/{@code P1080}),
 *       {@code V1__init.sql}의 {@code '720p'}/{@code '1080p'} CHECK 제약조건과 일치시키기 위해
 *       {@code @Enumerated(EnumType.STRING)} 대신 이 컨버터를 사용합니다.</li>
 *   <li>{@code autoApply = true}로 등록되어 모든 {@link VideoResolution} 엔티티 필드에 자동 적용됩니다.</li>
 * </ul>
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
