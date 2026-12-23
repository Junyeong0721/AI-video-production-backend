package kr.cnsu.shortsapi.common.enums;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Arrays;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 시네마·TVCF 자막(.ASS v4+ / FFmpeg 번인)의 시각적 스타일 프리셋 열거형 (9종 + 하위 호환 별칭 2종).
 *
 * <p>V13 마이그레이션으로 DB CHECK 제약이 9종 신규 시네마/TVCF 프리셋과 기존 {@code clean_white}/{@code navy_bar}를
 * 모두 허용하도록 확장되었습니다.
 */
public enum SubtitleStyleCode {
    /** 시네마 화이트 (기본값 · '살목지'/넷플릭스 스타일: Pretendard SemiBold + 소프트 블러 섀도우, 박스 없음) */
    CINEMA_WHITE("cinema_white"),
    /** 시네마 명조 (영화 예고편·감성 다큐: GowunBatang Bold 세리프 + 딥 섀도우 + 넓은 자간) */
    CINEMA_SERIF("cinema_serif"),
    /** 하단 그라데이션 (밝은 야외 캠퍼스용: 박스 없이 하단 18% 자연 암전 비네팅 + Pretendard SemiBold 화이트) */
    CINEMA_GRADIENT("cinema_gradient"),
    /** 글래스 캡슐 (모던 유튜브·브이로그: ASS 벡터 둥근 반투명 다크 캡슐 + Pretendard Medium 화이트) */
    GLASS_PILL("glass_pill"),
    /** 충남 블루 배지 (공식 홍보: 둥근 네이비 글래스 + 좌측 스카이블루 액센트 바 + Pretendard SemiBold) */
    CNSU_BADGE("cnsu_badge"),
    /** 쇼츠 키워드 강조 (9:16 숏폼: 굵은 디스플레이 폰트 + 핵심 숫자/키워드 골드 옐로 인라인 강조 + 팝인) */
    SHORTS_POP("shorts_pop"),
    /** 옐로 포인트 박스 (고대비 시인성: 둥근 웜 옐로 캡슐 + 다크 네이비 Pretendard Bold) */
    HIGHLIGHT_YELLOW("highlight_yellow"),
    /** 2인 대화 듀얼 톤 (화자 구분: 화자 A 블루 팁 / 화자 B 민트·앰버 팁 + 소형 화자 라벨) */
    DUAL_SPEAKER("dual_speaker"),
    /** 자막 없음 (클린 피드 · AI 기본법 표기만 정책에 따라 유지) */
    NONE("none"),

    /** 하위 호환 별칭 — 기존 DB/클라이언트 {@code clean_white} 요청 시 {@link #CINEMA_WHITE}와 동일 렌더링 */
    CLEAN_WHITE("clean_white"),
    /** 하위 호환 별칭 — 기존 DB/클라이언트 {@code navy_bar} 요청 시 {@link #CNSU_BADGE}와 동일 렌더링 */
    NAVY_BAR("navy_bar");

    /** 구버전(V1~V12) {@code clarify_answers_json} 내부 자막 없음 메타 키 (기존 행 역호환 읽기용) */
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

    /** V13 확장 CHECK 제약에 직접 저장 가능한 DB 컬럼 코드를 반환합니다. */
    public String toDbColumnCode() {
        return this.code;
    }

    /** 레거시 별칭({@code clean_white}, {@code navy_bar})을 표준 시네마 프리셋으로 정규화합니다. */
    public SubtitleStyleCode canonical() {
        return switch (this) {
            case CLEAN_WHITE -> CINEMA_WHITE;
            case NAVY_BAR -> CNSU_BADGE;
            default -> this;
        };
    }

    /** DB 컬럼값과 구버전 {@code clarify_answers_json._subtitleMode} 메타를 안전하게 복원합니다. */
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
        return dbCode == null || dbCode.isBlank() ? CINEMA_WHITE : from(dbCode);
    }

    @JsonCreator
    public static SubtitleStyleCode from(String value) {
        if (value == null || value.isBlank()) {
            return CINEMA_WHITE;
        }
        return Arrays.stream(values())
                .filter(v -> v.code.equalsIgnoreCase(value.trim()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported subtitleStyle: " + value));
    }
}
