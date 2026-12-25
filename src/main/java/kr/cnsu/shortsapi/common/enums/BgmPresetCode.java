package kr.cnsu.shortsapi.common.enums;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Arrays;

/**
 * 영상 합성 시 배경음악(BGM) 트랙을 선택하는 프리셋 코드 열거형.
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>프론트엔드 제작 요청 폼에서 사용자가 선택하며, {@code VideoRequest}와 정책 설정({@code GenerationPolicy})에 저장됩니다.</li>
 *   <li>FFmpeg 오디오 믹싱 단계에서 각 프리셋 코드에 매핑된 로컬 BGM 음원 파일을 나레이션과 합성합니다.</li>
 *   <li>DB 저장 시 {@link kr.cnsu.shortsapi.common.enums.converter.BgmPresetCodeConverter}가 소문자 스네이크 코드를 자동 변환합니다.</li>
 * </ul>
 */
public enum BgmPresetCode {
    /** 밝고 경쾌한 캠퍼스 분위기 BGM (입학 홍보·학교생활 기본 추천) */
    CAMPUS_BRIGHT("campus_bright"),
    /** 차분하고 따뜻한 어쿠스틱 BGM (학과 소개·진로/장학 안내 등 정보 전달용) */
    ACOUSTIC_CALM("acoustic_calm"),
    /** 리듬감 있는 트렌디 비트 BGM (숏폼 후킹·행사/이벤트 홍보용) */
    TRENDY_BEAT("trendy_beat"),
    /** 배경음악 없음 (나레이션 음성만 단독 사용) */
    NONE("none");

    private final String code;

    BgmPresetCode(String code) {
        this.code = code;
    }

    /** API JSON 및 DB 컬럼에 저장되는 소문자 프리셋 코드를 반환합니다. */
    @JsonValue
    public String getCode() {
        return code;
    }

    /** 대소문자를 무시하고 문자열 코드를 {@link BgmPresetCode}로 파싱합니다. (레거시 {@code warm_piano} 별칭 하위 호환) */
    @JsonCreator
    public static BgmPresetCode from(String value) {
        if (value != null && "warm_piano".equalsIgnoreCase(value.trim())) {
            return ACOUSTIC_CALM;
        }
        return Arrays.stream(values())
                .filter(v -> v.code.equalsIgnoreCase(value))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unsupported bgmPreset: " + value));
    }
}