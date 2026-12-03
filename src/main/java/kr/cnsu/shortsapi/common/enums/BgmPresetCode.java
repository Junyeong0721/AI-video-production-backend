package kr.cnsu.shortsapi.common.enums;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Arrays;

public enum BgmPresetCode {
    CAMPUS_BRIGHT("campus_bright"),
    ACOUSTIC_CALM("acoustic_calm"),
    TRENDY_BEAT("trendy_beat"),
    NONE("none");

    private final String code;

    BgmPresetCode(String code) {
        this.code = code;
    }

    @JsonValue
    public String getCode() {
        return code;
    }

    @JsonCreator
    public static BgmPresetCode from(String value) {
        return Arrays.stream(values())
                .filter(v -> v.code.equalsIgnoreCase(value))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported bgmPreset: " + value));
    }
}