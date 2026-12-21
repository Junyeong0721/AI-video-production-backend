package kr.cnsu.shortsapi.common.exception;

import java.util.LinkedHashMap;
import java.util.Map;
import kr.cnsu.shortsapi.common.dto.ErrorResponseDto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * 전역 REST API 예외 처리기({@code @RestControllerAdvice}).
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>모든 컨트롤러에서 발생하는 비즈니스·검증·HTTP 규약·DB 제약·미처리 예외를 가로채
 *       프론트엔드 {@code apiFetch}가 일관되게 파싱하는 {@link ErrorResponseDto}({@code { code, message, fieldErrors }})로 변환합니다.</li>
 *   <li>내부 스택 트레이스나 SQL 오류 메시지가 외부 클라이언트에 노출되지 않도록 안전한 한국어 메시지로 치환합니다.</li>
 * </ul>
 *
 * <p>핵심 처리 규칙:
 * <ul>
 *   <li>Jackson 역직렬화 중 {@link kr.cnsu.shortsapi.common.config.JacksonNullByteGuardConfig}가 던진
 *       {@link ApiException}이 {@link HttpMessageNotReadableException}으로 감싸져 들어오면 원인 체인을 언래핑해 원래 에러 코드(400 {@code INVALID_CHARACTER})를 보존합니다.</li>
 *   <li>Spring Security의 {@link AccessDeniedException}/{@link AuthenticationException}은
 *       {@code Exception.class} 핸들러가 500으로 삼키지 않고 반드시 재던짐(rethrow)하여 Security 필터 체인의 401/403 핸들러로 넘깁니다.</li>
 *   <li>영상 스트리밍 중 브라우저가 연결을 끊은 경우({@code ClientAbortException}, {@code AsyncRequestNotUsableException}, 응답 이미 커밋됨)는
 *       정상적인 플레이어 동작이므로 에러 로그 없이 조용히 무시합니다.</li>
 * </ul>
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    // ==========================================================================
    // 1. 의도된 비즈니스 오류 및 입력값(@Valid) 검증 오류
    // ==========================================================================

    /** 서비스 계층에서 명시적으로 발생시킨 {@link ApiException}을 지정된 HTTP 상태·코드·메시지로 응답합니다. */
    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ErrorResponseDto> handleApi(ApiException e) {
        return ResponseEntity.status(e.getStatus())
                .body(ErrorResponseDto.of(e.getCode(), e.getMessage()));
    }

    /** {@code @Valid} DTO 바인딩 검증 실패 시 필드별 첫 번째 오류 메시지를 모아 {@code 400 VALIDATION_FAILED}로 응답합니다. */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponseDto> handleValidation(MethodArgumentNotValidException e) {
        Map<String, String> fieldErrors = new LinkedHashMap<>();
        for (FieldError error : e.getBindingResult().getFieldErrors()) {
            // 동일 필드에 여러 제약 위반이 있어도 첫 번째 대표 메시지만 유지해 UI 흔들림 방지
            fieldErrors.putIfAbsent(error.getField(), error.getDefaultMessage());
        }
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new ErrorResponseDto("VALIDATION_FAILED", "입력값을 다시 확인해 주세요.", fieldErrors));
    }

    // ==========================================================================
    // 2. HTTP 요청 형식·파라미터·라우팅·미디어 타입·업로드 크기 오류 (4xx)
    // ==========================================================================

    /**
     * JSON 파싱 실패 처리.
     * NUL 바이트 차단기({@code JacksonNullByteGuardConfig})가 던진 {@link ApiException}이 원인으로 감싸져 있으면
     * 일반 {@code BAD_REQUEST} 대신 원래의 {@code INVALID_CHARACTER} 응답을 그대로 반환합니다.
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResponseDto> handleUnreadable(HttpMessageNotReadableException e) {
        ApiException apiCause = findApiExceptionCause(e);
        if (apiCause != null) {
            return handleApi(apiCause);
        }
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ErrorResponseDto.of("BAD_REQUEST", "요청 형식이 올바르지 않습니다."));
    }

    /** 경로 변수나 쿼리 파라미터의 타입 변환 실패(예: 숫자 ID 자리에 문자열 입력) 시 400을 반환합니다. */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ErrorResponseDto> handleTypeMismatch(MethodArgumentTypeMismatchException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ErrorResponseDto.of("BAD_REQUEST", "요청 파라미터 형식이 올바르지 않습니다."));
    }

    /** 매핑되지 않은 API 엔드포인트 또는 정적 리소스 요청 시 404를 반환합니다. */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ErrorResponseDto> handleNotFound(NoResourceFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(ErrorResponseDto.of("NOT_FOUND", "요청하신 API 경로를 찾을 수 없습니다."));
    }

    /** 지원하지 않는 HTTP 메서드(예: POST 전용 경로에 GET 호출) 요청 시 405를 반환합니다. */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ErrorResponseDto> handleMethodNotAllowed(HttpRequestMethodNotSupportedException e) {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .body(ErrorResponseDto.of("METHOD_NOT_ALLOWED", "지원하지 않는 HTTP 요청 방식입니다."));
    }

    /** 필수 쿼리 파라미터·멀티파트 파트 누락 및 메서드 파라미터 제약 위반 시 400을 반환합니다. */
    @ExceptionHandler({
            MissingServletRequestPartException.class,
            MissingServletRequestParameterException.class,
            MultipartException.class,
            org.springframework.web.bind.ServletRequestBindingException.class,
            jakarta.validation.ConstraintViolationException.class,
            org.springframework.web.method.annotation.HandlerMethodValidationException.class
    })
    public ResponseEntity<ErrorResponseDto> handleMissingPartOrParam(Exception e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ErrorResponseDto.of("BAD_REQUEST", "필수 요청 파라미터 또는 입력 형식이 올바르지 않습니다."));
    }

    /** 지원하지 않는 요청 Content-Type 헤더 시 415를 반환합니다. */
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ErrorResponseDto> handleUnsupportedMediaType(HttpMediaTypeNotSupportedException e) {
        return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
                .body(ErrorResponseDto.of("UNSUPPORTED_MEDIA_TYPE", "지원하지 않는 Content-Type 형식입니다."));
    }

    /** 클라이언트의 Accept 헤더에 맞는 응답 미디어 타입을 생성할 수 없을 때 406을 반환합니다. */
    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    public ResponseEntity<ErrorResponseDto> handleNotAcceptable(HttpMediaTypeNotAcceptableException e) {
        return ResponseEntity.status(HttpStatus.NOT_ACCEPTABLE)
                .body(ErrorResponseDto.of("NOT_ACCEPTABLE", "요청하신 응답 형식을 제공할 수 없습니다."));
    }

    /** 멀티파트 업로드 크기가 Spring 설정 상한(20MB)을 초과하면 413 Payload Too Large를 반환합니다. */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ErrorResponseDto> handleMaxUploadSize(MaxUploadSizeExceededException e) {
        return ResponseEntity.status(HttpStatus.valueOf(413))
                .body(ErrorResponseDto.of("FILE_TOO_LARGE", "업로드 가능한 최대 파일 크기(20MB)를 초과했습니다."));
    }

    // ==========================================================================
    // 3. 데이터베이스 제약 위반 · 스트리밍 중단 · 최후 폴백 예외 처리
    // ==========================================================================

    /**
     * DB 무결성 제약 위반(유니크 중복·FK/CHECK 위배) 처리.
     * 쿼리 파라미터 등 JSON 역직렬화를 거치지 않은 경로로 유입된 NUL 바이트가 PostgreSQL에서 거부된 경우(SQLState 22021/22P05)는
     * 409 CONFLICT 대신 400 {@code INVALID_CHARACTER}로 정확히 분류합니다.
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ErrorResponseDto> handleDataIntegrity(DataIntegrityViolationException e) {
        if (isPostgresInvalidCharacterSqlState(e)) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(ErrorResponseDto.of("INVALID_CHARACTER", "입력값에 허용되지 않는 제어 문자가 포함되어 있습니다."));
        }
        log.warn("Data integrity violation", e);
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(ErrorResponseDto.of("CONFLICT", "데이터 제약 조건에 위배되어 요청을 처리할 수 없습니다."));
    }

    /** 브라우저가 영상 스트리밍/다운로드 도중 연결을 끊어 발생한 비동기 전송 불가 예외는 정상 상황으로 간주해 조용히 무시합니다. */
    @ExceptionHandler(AsyncRequestNotUsableException.class)
    public void handleClientAbort(AsyncRequestNotUsableException e) {
        log.debug("Client aborted streaming response: {}", e.getMessage());
    }

    /**
     * 위 핸들러에 걸리지 않은 모든 미처리 예외의 최후 방어선.
     * Spring Security 예외는 500으로 덮어쓰지 않고 재던짐하며, 이미 커밋된 스트리밍 응답이나 클라이언트 중단 예외도 무시합니다.
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponseDto> handleUnexpected(
            Exception e,
            jakarta.servlet.http.HttpServletResponse response
    ) {
        // @PreAuthorize 등 메서드 보안 예외는 Security의 403/401 핸들러가 처리하도록 그대로 위임
        if (e instanceof AccessDeniedException ade) {
            throw ade;
        }
        if (e instanceof AuthenticationException ae) {
            throw ae;
        }
        // 영상 Range 전송 도중 사용자가 탭을 닫거나 시크바를 옮긴 경우(응답 커밋 후 연결 종료) JSON 에러 재작성 불가
        if ((response != null && response.isCommitted()) || isServletClientAbort(e)) {
            log.debug("Ignoring exception on committed/aborted response: {}", e.getMessage());
            return null;
        }
        // DataIntegrityViolationException 이외의 래퍼로 올라온 PostgreSQL NUL 문자 오류도 400으로 흡수
        if (isPostgresInvalidCharacterSqlState(e)) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(ErrorResponseDto.of("INVALID_CHARACTER", "입력값에 허용되지 않는 제어 문자가 포함되어 있습니다."));
        }
        log.error("Unhandled API exception", e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ErrorResponseDto.of("INTERNAL_SERVER_ERROR", "서버 내부 오류가 발생했습니다. 잠시 후 다시 시도해 주세요."));
    }

    // ==========================================================================
    // 4. 원인 예외 체인 탐색 헬퍼 (순환 참조 방지를 위해 깊이 상한 제한)
    // ==========================================================================

    /** 예외 원인 체인(최대 깊이 10)을 따라가며 내부에 감싸진 {@link ApiException}을 찾아 반환합니다. */
    private static ApiException findApiExceptionCause(Throwable e) {
        Throwable cur = e;
        for (int depth = 0; cur != null && depth < 10; depth++, cur = cur.getCause()) {
            if (cur instanceof ApiException api) {
                return api;
            }
        }
        return null;
    }

    /** PostgreSQL 인코딩/문자 오류 코드({@code 22021}: character_not_in_repertoire, {@code 22P05}: untranslatable_character) 여부를 검사합니다. */
    private static boolean isPostgresInvalidCharacterSqlState(Throwable e) {
        Throwable cur = e;
        for (int depth = 0; cur != null && depth < 10; depth++, cur = cur.getCause()) {
            if (cur instanceof java.sql.SQLException sqlEx) {
                String state = sqlEx.getSQLState();
                if ("22021".equals(state) || "22P05".equals(state)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Tomcat/Servlet 스트리밍 연결 중단 예외({@code ClientAbortException}, {@code AsyncRequestNotUsableException}) 여부를 클래스명으로 판별합니다. */
    private static boolean isServletClientAbort(Throwable e) {
        Throwable cur = e;
        for (int depth = 0; cur != null && depth < 6; depth++, cur = cur.getCause()) {
            String name = cur.getClass().getSimpleName();
            if ("ClientAbortException".equals(name) || "AsyncRequestNotUsableException".equals(name)) {
                return true;
            }
        }
        return false;
    }
}
