package kr.cnsu.shortsapi.common.enums;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Arrays;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 영상 자막(ASS/FFmpeg 번인)의 시각적 스타일 프리셋 열거형.
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>프론트엔드 제작 요청 폼 및 자막 편집기에서 사용자가 선택하며, FFmpeg 자막 렌더링 필터의
 *       폰트 색상·외곽선·배경 박스 스타일을 결정합니다.</li>
 *   <li>DB 저장 시 {@link kr.cnsu.shortsapi.common.enums.converter.SubtitleStyleCodeConverter}가
 *       {@link #toDbColumnCode()}를 사용해 {@code V1__init.sql}의 CHECK 제약조건과 호환되는 값을 기록합니다.</li>
 * </ul>
 *
 * <p>주의사항 ({@link #NONE} 호환 전략):
 * <ul>
 *   <li>초기 마이그레이션({@code V1__init.sql})의 CHECK 제약이 {@code clean_white}, {@code highlight_yellow},
 *       {@code navy_bar} 3종만 허용하므로, 자막 없음({@link #NONE})은 DB 컬럼에 {@code clean_white}를 유지하고
 *       {@code clarify_answers_json}의 {@code _subtitleMode="none"} 메타 키에 별도 기록해 복원합니다.</li>
 * </ul>
 */
public enum SubtitleStyleCode {
    /** 깔끔한 흰색 글씨 + 어두운 외곽선 기본 자막 스타일 */
    CLEAN_WHITE("clean_white"),
    /** 핵심 키워드를 강조하기 좋은 노란색 하이라이트 자막 스타일 */
    HIGHLIGHT_YELLOW("highlight_yellow"),
    /** 가독성을 높인 네이비 배경 바 + 흰색 글씨 자막 스타일 */
    NAVY_BAR("navy_bar"),
    /** 자막 없이 생성/재합성 (V1 CHECK 제약 호환을 위해 DB 컬럼은 clean_white 유지 + clarify_answers_json._subtitleMode 저장) */
    NONE("none");

    /** {@code clarify_answers_json} 내부에 자막 없음 모드({@code "none"})를 보관하는 예약 메타 키 */
    public static final String CLARIFY_SUBTITLE_MODE_KEY = "_subtitleMode";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final String code;

    SubtitleStyleCode(String code) {
        this.code = code;
    }

    /** API JSON 응답/요청에서 사용하는 표준 스타일 코드를 반환합니다. */
    @JsonValue
    public String getCode() {
        return code;
    }

    /** V1__init.sql subtitle_style CHECK 제약('clean_white','highlight_yellow','navy_bar') 호환 DB 코드 */
    public String toDbColumnCode() {
        return this == NONE ? CLEAN_WHITE.code : this.code;
    }

    /**
     * DB 컬럼값과 {@code clarify_answers_json} 최상위 내부 메타({@code _subtitleMode})를 JSON 구조 파싱으로 안전 복원합니다.
     *
     * <p>{@code _subtitleMode}가 문자열 {@code "none"}이거나 배열 요소에 {@code "none"}이 포함되면
     * DB 컬럼값({@code clean_white})보다 우선하여 {@link #NONE}으로 복원합니다.
     */
    public static SubtitleStyleCode fromDbWithClarifyJson(String dbCode, String clarifyAnswersJson) {
        if (clarifyAnswersJson != null && !clarifyAnswersJson.isBlank()) {
            try {
                JsonNode root = JSON.readTree(clarifyAnswersJson);
                if (root != null && root.isObject()) {
                    JsonNode modeNode = root.get(CLARIFY_SUBTITLE_MODE_KEY);
                    if (modeNode != null) {
                        if (modeNode.isTextual() && "none".equalsIgnoreCase(modeNode.asText())) {
                            return NONE;
                        }
                        if (modeNode.isArray()) {
                            for (JsonNode item : modeNode) {
                                if (item != null && item.isTextual() && "none".equalsIgnoreCase(item.asText())) {
                                    return NONE;
                                }
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
                // 손상된 JSON이면 DB 컬럼값 기준으로 안전 폴백
            }
        }
        return dbCode == null || dbCode.isBlank() ? CLEAN_WHITE : from(dbCode);
    }

    /** 대소문자를 무시하고 문자열 코드를 {@link SubtitleStyleCode}로 변환합니다. */
    @JsonCreator
    public static SubtitleStyleCode from(String value) {
        return Arrays.stream(values())
                .filter(v -> v.code.equalsIgnoreCase(value))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported subtitleStyle: " + value));
    }
}