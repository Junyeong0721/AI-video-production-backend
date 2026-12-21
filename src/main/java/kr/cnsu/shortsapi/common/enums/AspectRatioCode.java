package kr.cnsu.shortsapi.common.enums;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Arrays;

/**
 * 생성할 쇼츠/홍보 영상의 화면 비율(Aspect Ratio) 코드 열거형.
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>제작 요청({@code VideoRequest})과 영상 생성 파이프라인(이미지 생성·FFmpeg 합성)에서 캔버스 비율을 결정합니다.</li>
 *   <li>DB 저장 시 {@link kr.cnsu.shortsapi.common.enums.converter.AspectRatioCodeConverter}가
 *       {@code "16:9"} / {@code "9:16"} 문자열 코드로 자동 변환합니다.</li>
 *   <li>JSON 직렬화/역직렬화 역시 enum 이름 대신 {@code "16:9"}, {@code "9:16"} 문자열을 사용합니다.</li>
 * </ul>
 */
public enum AspectRatioCode {
    /** 가로형 16:9 (유튜브 일반 영상·홈페이지 배너·TV/키오스크 가로 화면용) */
    LANDSCAPE_16_9("16:9"),
    /** 세로형 9:16 (유튜브 쇼츠·인스타그램 릴스·모바일 세로 쇼츠 기본 비율) */
    PORTRAIT_9_16("9:16");

    private final String code;

    AspectRatioCode(String code) {
        this.code = code;
    }

    /** API JSON 및 DB 컬럼에 기록되는 표준 비율 문자열({@code "16:9"} 또는 {@code "9:16"})을 반환합니다. */
    @JsonValue
    public String getCode() {
        return code;
    }

    /** API/DB 문자열 코드를 대응하는 {@link AspectRatioCode}로 변환합니다 (미지원 값은 {@link IllegalArgumentException}). */
    @JsonCreator
    public static AspectRatioCode from(String value) {
        return Arrays.stream(values())
                .filter(v -> v.code.equals(value))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported aspectRatio: " + value));
    }
}