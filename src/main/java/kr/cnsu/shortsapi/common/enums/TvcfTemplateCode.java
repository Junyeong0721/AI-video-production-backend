package kr.cnsu.shortsapi.common.enums;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Arrays;

/**
 * UNICON TVCF 제안서(A·B·C안) 및 '살목지' 시네마 예고편 기반 모션 그래픽·키네틱 타이포그래피 템플릿 열거형.
 *
 * <p>Remotion 모션 렌더러({@code remotion-worker}) + RTX 4070 인물 분리({@code rvm-worker}) +
 * 방송 효과음({@code SfxLibraryService})과 결합되어 {@code klingai.com} 단독으로는 불가능한
 * TVCF급 3레이어 합성([배경] → [인물 뒤 거대 한글 타이포] → [전경 인물] → [전면 타이틀·프레임·자막])을 수행합니다.
 */
public enum TvcfTemplateCode {
    /** 일반 시네마/다큐 (모션 타이포 오버레이 없음 — 고품질 .ASS 자막만 합성) */
    NONE("none"),
    /** TVCF A안 · 네온 팝 임팩트 (인물 뒤 거대 기울기 한글 타이포 + 플로팅 0원 배지 + 팝 SFX) */
    NEON_POP("neon_pop"),
    /** TVCF B안 · 스튜디오 라운드 프레임 (브랜드 컬러 둥근 프레임 + 머리 뒤 볼드 타이포 + 형광 언더라인) */
    STUDIO_FRAME("studio_frame"),
    /** TVCF C안 · 릴레이 생존게임 (고속 비트 전환 + 3D 그라데이션 아웃라인 모션 타이틀 + 게임 SFX) */
    RELAY_GAME("relay_game"),
    /** 시네마 D안 · 살목지 시네마 예고편 (2.39:1 시네마틱 레터박스 + 명조 챕터 타이틀 + 저음 임팩트 SFX) */
    CINEMA_TRAILER("cinema_trailer");

    private final String code;

    TvcfTemplateCode(String code) {
        this.code = code;
    }

    @JsonValue
    public String getCode() {
        return code;
    }

    /** 인물 뒤 레이어(Subject-Behind-Text) 알파 매팅이 효과를 발휘하는 템플릿인지 반환합니다. */
    public boolean usesBehindSubjectLayer() {
        return this == NEON_POP || this == STUDIO_FRAME;
    }

    @JsonCreator
    public static TvcfTemplateCode from(String value) {
        if (value == null || value.isBlank()) {
            return NONE;
        }
        return Arrays.stream(values())
                .filter(v -> v.code.equalsIgnoreCase(value.trim()))
                .findFirst()
                .orElse(NONE);
    }
}
