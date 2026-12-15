package kr.cnsu.shortsapi.common.enums;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Arrays;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

public enum SubtitleStyleCode {
    CLEAN_WHITE("clean_white"),
    HIGHLIGHT_YELLOW("highlight_yellow"),
    NAVY_BAR("navy_bar"),
    /** 자막 없이 생성/재합성 (V1 CHECK 제약 호환을 위해 DB 컬럼은 clean_white 유지 + clarify_answers_json._subtitleMode 저장) */
    NONE("none");

    public static final String CLARIFY_SUBTITLE_MODE_KEY = "_subtitleMode";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final String code;

    SubtitleStyleCode(String code) {
        this.code = code;
    }

    @JsonValue
    public String getCode() {
        return code;
    }

    /** V1__init.sql subtitle_style CHECK 제약('clean_white','highlight_yellow','navy_bar') 호환 DB 코드 */
    public String toDbColumnCode() {
        return this == NONE ? CLEAN_WHITE.code : this.code;
    }

    /** DB 컬럼값과 clarify_answers_json 최상위 내부 메타(_subtitleMode)를 JSON 구조 파싱으로 안전 복원합니다. */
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

    @JsonCreator
    public static SubtitleStyleCode from(String value) {
        return Arrays.stream(values())
                .filter(v -> v.code.equalsIgnoreCase(value))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported subtitleStyle: " + value));
    }
}