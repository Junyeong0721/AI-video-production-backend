package kr.cnsu.shortsapi.common.enums;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Arrays;

/**
 * 최종 합성 MP4 영상의 출력 해상도 프리셋 열거형.
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>제작 요청({@code VideoRequest}) 및 시스템 정책({@code GenerationPolicy})에서 출력 화질을 지정하며,
 *       FFmpeg 합성 단계의 출력 픽셀 크기(세로 9:16 기준 720×1280 또는 1080×1920)를 결정합니다.</li>
 *   <li>DB 저장 시 {@link kr.cnsu.shortsapi.common.enums.converter.VideoResolutionConverter}가
 *       {@code "720p"} / {@code "1080p"} 문자열 코드로 자동 변환합니다.</li>
 * </ul>
 */
public enum VideoResolution {
    /** HD 720p (빠른 생성·저용량 미리보기 및 기본 쇼츠 출력용) */
    P720("720p"),
    /** Full HD 1080p (고화질 공식 배포·대형 화면 상영용) */
    P1080("1080p");

    private final String code;

    VideoResolution(String code) {
        this.code = code;
    }

    /** API JSON 및 DB 컬럼에 저장되는 표준 해상도 문자열({@code "720p"} 또는 {@code "1080p"})을 반환합니다. */
    @JsonValue
    public String getCode() {
        return code;
    }

    /** 대소문자를 무시하고 문자열 코드를 {@link VideoResolution}으로 변환합니다. */
    @JsonCreator
    public static VideoResolution from(String value) {
        return Arrays.stream(values())
                .filter(v -> v.code.equalsIgnoreCase(value))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported resolution: " + value));
    }
}