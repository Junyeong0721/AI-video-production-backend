package kr.cnsu.shortsapi.common.enums;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Arrays;

/**
 * AI 기획 코칭(Clarify) 단계의 질문 진행 방식(단일 턴 vs 다중 턴) 열거형.
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>프론트엔드 스튜디오에서 사용자가 요청 구체화(Clarify) 모드를 선택할 때 전달되며,
 *       {@code VideoRequest} 및 {@code ClarifyService}의 LLM 프롬프트·대화 턴 제한 로직을 제어합니다.</li>
 *   <li>DB 저장 시 {@link kr.cnsu.shortsapi.common.enums.converter.ClarifyModeConverter}가
 *       {@code "single"} / {@code "multi"} 코드로 자동 변환합니다.</li>
 * </ul>
 */
public enum ClarifyMode {
    /** 단일 턴 모드: AI가 핵심 질문을 한 번에 모아서 묻고 답변 즉시 기획안(3안) 생성 단계로 이동 */
    SINGLE("single"),
    /** 다중 턴 모드: AI와 여러 차례 주고받으며 요청 의도·강조 포인트를 점진적으로 구체화 */
    MULTI("multi");

    private final String code;

    ClarifyMode(String code) {
        this.code = code;
    }

    /** API JSON 및 DB 컬럼에 저장되는 모드 코드({@code "single"} 또는 {@code "multi"})를 반환합니다. */
    @JsonValue
    public String getCode() {
        return code;
    }

    /** 대소문자를 무시하고 문자열 코드를 {@link ClarifyMode}로 파싱합니다. */
    @JsonCreator
    public static ClarifyMode from(String value) {
        return Arrays.stream(values())
                .filter(v -> v.code.equalsIgnoreCase(value))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported clarifyMode: " + value));
    }
}