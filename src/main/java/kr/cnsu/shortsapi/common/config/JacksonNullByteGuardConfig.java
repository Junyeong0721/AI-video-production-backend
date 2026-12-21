package kr.cnsu.shortsapi.common.config;

import kr.cnsu.shortsapi.common.exception.ApiException;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.KeyDeserializer;
import tools.jackson.databind.deser.jdk.StringDeserializer;
import tools.jackson.databind.jsontype.TypeDeserializer;
import tools.jackson.databind.module.SimpleModule;

/**
 * 전역 UTF-8 NUL 바이트({@code \u0000}) 차단 Jackson 3 커스터마이저 (v2.26).
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>Spring Boot가 자동 구성하는 Jackson {@code ObjectMapper}/{@code JsonMapper}에 커스텀 모듈을 등록해
 *       모든 REST 컨트롤러의 JSON 요청 본문(문자열 값 및 Map 키)에 일괄 적용됩니다.</li>
 *   <li>예외 발생 시 {@link kr.cnsu.shortsapi.common.exception.GlobalExceptionHandler}가
 *       {@code HttpMessageNotReadableException} 내부의 {@link ApiException}을 언래핑해
 *       HTTP {@code 400 INVALID_CHARACTER}로 응답합니다.</li>
 * </ul>
 *
 * <p>설계 이유:
 * <ul>
 *   <li>PostgreSQL의 {@code TEXT}/{@code VARCHAR}/{@code JSONB} 컬럼은 NUL 문자를 저장할 수 없어
 *       DB 저장 시점에 {@code SQLState 22021/22P05}(500 서버 오류)를 발생시킵니다.</li>
 *   <li>요청 역직렬화 진입점에서 일괄 차단함으로써 DB 오류를 사전에 방지하고 일관된 400 검증 응답을 보장합니다.</li>
 * </ul>
 */
@Configuration
public class JacksonNullByteGuardConfig {

    private static final String NULL_BYTE_MSG = "입력값에 허용되지 않는 제어 문자(NUL)가 포함되어 있습니다.";

    /**
     * JSON 문자열 값({@code String})과 객체 키({@code Map<String, ?>}) 모두에서 NUL 바이트를 거부하는 Jackson 모듈을 등록합니다.
     */
    @Bean
    public JsonMapperBuilderCustomizer rejectNullByteStringsCustomizer() {
        SimpleModule module = new SimpleModule("CnsuNullByteGuardModule");
        module.addDeserializer(String.class, new NullByteRejectingStringDeserializer());
        // JSONB 컬럼 등에 저장되는 Map 키에 NUL 바이트가 섞여 들어오는 우회 경로까지 함께 차단
        module.addKeyDeserializer(String.class, new KeyDeserializer() {
            @Override
            public Object deserializeKey(String key, DeserializationContext ctxt) {
                if (key != null && key.indexOf('\u0000') >= 0) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CHARACTER", NULL_BYTE_MSG);
                }
                return key;
            }
        });
        return builder -> builder.addModule(module);
    }

    /** 기본 {@link StringDeserializer}를 감싸 NUL 문자 포함 여부를 검사하는 커스텀 역직렬화기 */
    private static final class NullByteRejectingStringDeserializer extends StringDeserializer {

        @Override
        public String deserialize(JsonParser p, DeserializationContext ctxt) {
            String value = super.deserialize(p, ctxt);
            if (value != null && value.indexOf('\u0000') >= 0) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CHARACTER", NULL_BYTE_MSG);
            }
            return value;
        }

        /** 다형성 타입 정보({@code TypeDeserializer})와 함께 역직렬화되는 문자열 경로도 동일하게 차단합니다. */
        @Override
        public String deserializeWithType(JsonParser p, DeserializationContext ctxt, TypeDeserializer typeDeserializer) {
            String value = super.deserializeWithType(p, ctxt, typeDeserializer);
            if (value != null && value.indexOf('\u0000') >= 0) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CHARACTER", NULL_BYTE_MSG);
            }
            return value;
        }
    }
}
