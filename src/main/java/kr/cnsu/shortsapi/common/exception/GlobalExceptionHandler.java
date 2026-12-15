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
 * 모든 API 오류를 프론트엔드 apiFetch가 읽는 {@code { code, message, fieldErrors }} 형식으로 맞춥니다.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ErrorResponseDto> handleApi(ApiException e) {
        return ResponseEntity.status(e.getStatus())
                .body(ErrorResponseDto.of(e.getCode(), e.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponseDto> handleValidation(MethodArgumentNotValidException e) {
        Map<String, String> fieldErrors = new LinkedHashMap<>();
        for (FieldError error : e.getBindingResult().getFieldErrors()) {
            fieldErrors.putIfAbsent(error.getField(), error.getDefaultMessage());
        }
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new ErrorResponseDto("VALIDATION_FAILED", "입력값을 다시 확인해 주세요.", fieldErrors));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResponseDto> handleUnreadable(HttpMessageNotReadableException e) {
        ApiException apiCause = findApiExceptionCause(e);
        if (apiCause != null) {
            return handleApi(apiCause);
        }
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ErrorResponseDto.of("BAD_REQUEST", "요청 형식이 올바르지 않습니다."));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ErrorResponseDto> handleTypeMismatch(MethodArgumentTypeMismatchException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ErrorResponseDto.of("BAD_REQUEST", "요청 파라미터 형식이 올바르지 않습니다."));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ErrorResponseDto> handleNotFound(NoResourceFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(ErrorResponseDto.of("NOT_FOUND", "요청하신 API 경로를 찾을 수 없습니다."));
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ErrorResponseDto> handleMethodNotAllowed(HttpRequestMethodNotSupportedException e) {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .body(ErrorResponseDto.of("METHOD_NOT_ALLOWED", "지원하지 않는 HTTP 요청 방식입니다."));
    }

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

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ErrorResponseDto> handleUnsupportedMediaType(HttpMediaTypeNotSupportedException e) {
        return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
                .body(ErrorResponseDto.of("UNSUPPORTED_MEDIA_TYPE", "지원하지 않는 Content-Type 형식입니다."));
    }

    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    public ResponseEntity<ErrorResponseDto> handleNotAcceptable(HttpMediaTypeNotAcceptableException e) {
        return ResponseEntity.status(HttpStatus.NOT_ACCEPTABLE)
                .body(ErrorResponseDto.of("NOT_ACCEPTABLE", "요청하신 응답 형식을 제공할 수 없습니다."));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ErrorResponseDto> handleMaxUploadSize(MaxUploadSizeExceededException e) {
        return ResponseEntity.status(HttpStatus.valueOf(413))
                .body(ErrorResponseDto.of("FILE_TOO_LARGE", "업로드 가능한 최대 파일 크기(20MB)를 초과했습니다."));
    }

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

    @ExceptionHandler(AsyncRequestNotUsableException.class)
    public void handleClientAbort(AsyncRequestNotUsableException e) {
        log.debug("Client aborted streaming response: {}", e.getMessage());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponseDto> handleUnexpected(
            Exception e,
            jakarta.servlet.http.HttpServletResponse response
    ) {
        if (e instanceof AccessDeniedException ade) {
            throw ade;
        }
        if (e instanceof AuthenticationException ae) {
            throw ae;
        }
        if ((response != null && response.isCommitted()) || isServletClientAbort(e)) {
            log.debug("Ignoring exception on committed/aborted response: {}", e.getMessage());
            return null;
        }
        if (isPostgresInvalidCharacterSqlState(e)) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(ErrorResponseDto.of("INVALID_CHARACTER", "입력값에 허용되지 않는 제어 문자가 포함되어 있습니다."));
        }
        log.error("Unhandled API exception", e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ErrorResponseDto.of("INTERNAL_SERVER_ERROR", "서버 내부 오류가 발생했습니다. 잠시 후 다시 시도해 주세요."));
    }

    private static ApiException findApiExceptionCause(Throwable e) {
        Throwable cur = e;
        for (int depth = 0; cur != null && depth < 10; depth++, cur = cur.getCause()) {
            if (cur instanceof ApiException api) {
                return api;
            }
        }
        return null;
    }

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
