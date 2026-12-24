package kr.cnsu.shortsapi.common.enums;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Arrays;

/**
 * v3.0 원패스 시네마 컬러 그레이딩 &amp; 35mm 미세 필름 텍스처 룩 프리셋 ($0 FFmpeg 로컬 마스터링).
 *
 * <p>AI 생성 영상의 컷 간 색감 이질감(야외 태양광 vs 실내 형광등 녹색끼)과 플라스틱 질감을 해소하기 위해
 * Remotion 모션그래픽·자막 오버레이 <b>직전</b>의 원본 영상 레이어({@code [0:v]})에만 선택적으로 적용합니다.
 * 클린 마스터({@code -raw.mp4})는 무보정 원본으로 유지되므로 검수실(S06)에서 색감 룩을 $0으로 무한 전환할 수 있습니다.</p>
 */
public enum CinemaColorLook {
    /** 색보정 미적용 (Kling 원본 색감 그대로) */
    NONE("none", "원본 색감", ""),

    /**
     * 클린 캠퍼스 브라이트 (기본 TVCF 추천):
     * 실내 형광등 녹색끼(Green Cast) 중화 + 한국 광고 피부톤 따뜻한 보정 + 미세 대비/채도 + 초미세 35mm 그레인.
     */
    CLEAN_CAMPUS(
            "clean_campus",
            "클린 캠퍼스 (TVCF 추천)",
            "colorbalance=rs=0.014:gs=-0.012:bs=-0.008:rm=0.020:gm=0.005:bm=-0.012:rh=0.018:gh=0.006:bh=-0.010,"
                    + "eq=contrast=1.045:saturation=1.07:gamma=1.02:brightness=0.008,"
                    + "noise=alls=3:allf=t+u"
    ),

    /**
     * 웜 골든 필름 (감성 캠퍼스·스토리형):
     * 청양 캠퍼스의 따뜻한 골든아워 감성 색감 + 부드러운 시네마 비네팅 + 35mm 필름 그레인.
     */
    WARM_GOLDEN(
            "warm_golden",
            "웜 골든 필름 (감성)",
            "colorbalance=rs=0.028:gs=0.004:bs=-0.030:rm=0.040:gm=0.014:bm=-0.035:rh=0.042:gh=0.015:bh=-0.026,"
                    + "eq=contrast=1.055:saturation=1.08:gamma=1.02,"
                    + "vignette=PI/6.5,"
                    + "noise=alls=4:allf=t+u"
    ),

    /**
     * 시네마 코닥 2383 (트레일러·살목지 톤):
     * 영화적 틸 쉐도우 / 웜 하이라이트 대비 + 묵직한 필름 비네팅 + 35mm 텍스처.
     */
    CINEMA_2383(
            "cinema_2383",
            "시네마 Kodak 2383 (트레일러)",
            "colorbalance=rs=-0.036:gs=-0.004:bs=0.042:rm=0.020:gm=0.004:bm=-0.016:rh=0.034:gh=0.012:bh=-0.022,"
                    + "eq=contrast=1.08:saturation=1.03:gamma=0.98,"
                    + "vignette=PI/5.2,"
                    + "noise=alls=5:allf=t+u"
    ),

    /**
     * 바이브런트 쇼츠 팝 (Z세대 릴스·네온팝):
     * 선명한 콘트라스트 + 생동감 있는 채도 리프트 + 깔끔한 스킨톤 보호 + 초미세 그레인.
     */
    VIBRANT_POP(
            "vibrant_pop",
            "바이브런트 팝 (쇼츠)",
            "colorbalance=rs=0.008:gs=-0.010:bs=0.010:rm=0.018:gm=0.008:bm=0.004:rh=0.020:gh=0.010:bh=-0.008,"
                    + "eq=contrast=1.065:saturation=1.13:gamma=1.02:brightness=0.008,"
                    + "noise=alls=2:allf=t+u"
    );

    private final String code;
    private final String labelKo;
    private final String ffmpegFilter;

    CinemaColorLook(String code, String labelKo, String ffmpegFilter) {
        this.code = code;
        this.labelKo = labelKo;
        this.ffmpegFilter = ffmpegFilter;
    }

    @JsonValue
    public String getCode() {
        return code;
    }

    public String getLabelKo() {
        return labelKo;
    }

    public String getFfmpegFilter() {
        return ffmpegFilter;
    }

    public boolean isActive() {
        return this != NONE && !ffmpegFilter.isBlank();
    }

    /** TVCF 템플릿 분위기에 가장 잘 어울리는 기본 시네마 컬러 룩을 자동 추천합니다. */
    public static CinemaColorLook defaultFor(TvcfTemplateCode template) {
        if (template == null) {
            return CLEAN_CAMPUS;
        }
        return switch (template) {
            case CINEMA_TRAILER -> CINEMA_2383;
            case NEON_POP, RELAY_GAME -> VIBRANT_POP;
            case STUDIO_FRAME -> CLEAN_CAMPUS;
            case NONE -> CLEAN_CAMPUS;
        };
    }

    @JsonCreator
    public static CinemaColorLook from(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String norm = value.trim();
        return Arrays.stream(values())
                .filter(v -> v.code.equalsIgnoreCase(norm) || v.name().equalsIgnoreCase(norm))
                .findFirst()
                .orElse(null);
    }
}
