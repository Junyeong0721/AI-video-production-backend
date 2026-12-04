package kr.cnsu.shortsapi.common.exception;

import org.springframework.http.HttpStatus;

/**
 * 프론트엔드가 그대로 보여줄 수 있는 업무 오류.
 * 응답 본문은 {@code { "code": "...", "message": "..." }} 형식으로 내려갑니다.
 */
public class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;

    public ApiException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getCode() {
        return code;
    }
}
