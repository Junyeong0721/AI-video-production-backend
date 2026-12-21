package kr.cnsu.shortsapi.common.exception;

import org.springframework.http.HttpStatus;

/**
 * 백엔드 비즈니스 규칙 위반·권한 부족·리소스 미존재 등 의도된 업무 예외 클래스.
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>서비스/컨트롤러/역직렬화기({@link kr.cnsu.shortsapi.common.config.JacksonNullByteGuardConfig} 포함)가
 *       클라이언트에 명확한 HTTP 상태 코드와 한국어 안내 메시지를 전달할 때 던집니다.</li>
 *   <li>{@link GlobalExceptionHandler#handleApi}가 이 예외를 가로채
 *       {@code { "code": "...", "message": "...", "fieldErrors": null }} 형식의
 *       {@link kr.cnsu.shortsapi.common.dto.ErrorResponseDto}로 변환해 프론트엔드({@code apiFetch})에 응답합니다.</li>
 * </ul>
 */
public class ApiException extends RuntimeException {

    /** 클라이언트에 내려줄 HTTP 상태 코드 (예: 400, 403, 404, 409) */
    private final HttpStatus status;
    /** 프론트엔드 분기 처리 및 로그 추적에 사용하는 대문자 스네이크 에러 코드 */
    private final String code;

    /**
     * HTTP 상태 코드, 에러 코드, 사용자 안내 메시지로 업무 예외를 생성합니다.
     */
    public ApiException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    /** 응답에 사용할 HTTP 상태 코드를 반환합니다. */
    public HttpStatus getStatus() {
        return status;
    }

    /** 기계 판독용 에러 코드를 반환합니다. */
    public String getCode() {
        return code;
    }
}
