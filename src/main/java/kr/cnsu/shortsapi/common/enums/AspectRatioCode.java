package kr.cnsu.shortsapi.common.enums;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Arrays;

public enum AspectRatioCode {
    LANDSCAPE_16_9("16:9"),
    PORTRAIT_9_16("9:16");

    private final String code;

    AspectRatioCode(String code) {
        this.code = code;
    }

    @JsonValue
    public String getCode() {
        return code;
    }

    @JsonCreator
    public static AspectRatioCode from(String value) {
        return Arrays.stream(values())
                .filter(v -> v.code.equals(value))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported aspectRatio: " + value));
    }
}