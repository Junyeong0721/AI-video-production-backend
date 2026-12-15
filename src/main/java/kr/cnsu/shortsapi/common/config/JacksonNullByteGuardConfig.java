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
 * 전역 UTF-8 NUL 바이트(\u0000) 차단 Jackson 3 커스터마이저 (v2.26).
 * PostgreSQL TEXT/VARCHAR/JSONB는 NUL 문자를 허용하지 않아(SQLState 22021/22P05)
 * 역직렬화 진입점에서 일괄 차단하여 500 장애 대신 400 INVALID_CHARACTER로 응답합니다.
 */
@Configuration
public class JacksonNullByteGuardConfig {

    private static final String NULL_BYTE_MSG = "입력값에 허용되지 않는 제어 문자(NUL)가 포함되어 있습니다.";

    @Bean
    public JsonMapperBuilderCustomizer rejectNullByteStringsCustomizer() {
        SimpleModule module = new SimpleModule("CnsuNullByteGuardModule");
        module.addDeserializer(String.class, new NullByteRejectingStringDeserializer());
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

    private static final class NullByteRejectingStringDeserializer extends StringDeserializer {

        @Override
        public String deserialize(JsonParser p, DeserializationContext ctxt) {
            String value = super.deserialize(p, ctxt);
            if (value != null && value.indexOf('\u0000') >= 0) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CHARACTER", NULL_BYTE_MSG);
            }
            return value;
        }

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
