package kr.cnsu.shortsapi.ai.service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import kr.cnsu.shortsapi.ai.config.AiPipelineProperties;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.SubtitleStyleCode;
import kr.cnsu.shortsapi.request.dto.SubtitleCueDto;
import kr.cnsu.shortsapi.storage.service.MediaStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

/**
 * 방송·영화·TVCF급 ASS v4+ 자막 생성 및 내장 한글 시네마 폰트 관리 서비스 (v2.0).
 *
 * <p>기존 {@code .SRT + force_style}(Malgun Gothic + BorderStyle=4 각진 박스)을 완전히 대체하여,
 * 명시적 좌표계({@code PlayResX=1920, PlayResY=1080} 또는 9:16 {@code 1080×1920} 쇼츠 세이프존)와
 * 내장 SIL OFL 한글 폰트({@code Pretendard}, {@code Gowun Batang}, {@code Black Han Sans})로
 * <b>9종 시네마/TVCF 자막 프리셋</b>을 픽셀 정밀 렌더링합니다.</p>
 *
 * <ul>
 *   <li>{@code cinema_white} (기본): 넷플릭스·살목지급 순백 Pretendard + 얇은 암색 외곽선·소프트 드롭섀도</li>
 *   <li>{@code cinema_serif}: 살목지·브랜드 다큐용 고운바탕(Gowun Batang) 명조 + 넓은 자간·부드러운 페이드</li>
 *   <li>{@code cinema_gradient}: 하단 풀폭 다크 시네마 그라데이션 스크림 + 선명한 화이트 자막</li>
 *   <li>{@code glass_pill}: Apple TV+ 감성 반투명 다크 글래스 둥근 필(\p1 벡터) + 미세 화이트 림</li>
 *   <li>{@code cnsu_badge}: 충남도립대 공식 네이비 둥근 카드 + 스카이블루 좌측 포인트 바</li>
 *   <li>{@code shorts_pop}: 쇼츠·릴스 고임팩트 Black Han Sans + 스프링 팝 애니메이션 + 핵심 숫자/키워드 골드 강조</li>
 *   <li>{@code highlight_yellow}: 둥근 골드 옐로 필(\p1 벡터) + 딥 차콜 네이비 볼드 텍스트</li>
 *   <li>{@code dual_speaker}: 2인 대화·인터뷰 전용 화자 컬러 뱃지(수험생 스카이블루 / 선배 에메랄드) + 대사</li>
 *   <li>{@code none}: 자막 미삽입</li>
 * </ul>
 */
@Service
public class SubtitleAssGeneratorService {

    private static final Logger log = LoggerFactory.getLogger(SubtitleAssGeneratorService.class);

    /** 클래스패스(/fonts/)에 내장된 SIL OFL 한글 시네마·TVCF 폰트 6종 */
    static final List<String> BUNDLED_FONT_FILES = List.of(
            "Pretendard-Medium.otf",
            "Pretendard-SemiBold.otf",
            "Pretendard-Bold.otf",
            "Pretendard-Black.otf",
            "GowunBatang-Bold.ttf",
            "BlackHanSans-Regular.ttf"
    );

    /** shorts_pop 프리셋에서 자동으로 골드(#FDE047) 강조 처리할 핵심 입시·혜택 키워드 및 숫자+단위 패턴 */
    private static final Pattern POP_KEYWORD_PATTERN = Pattern.compile(
            "(전액\\s*장학금|등록금\\s*0원|충남도립대학교?|신축\\s*기숙사|국공립|전액\\s*무료|수시\\s*모집|정시\\s*모집|\\d+(?:[.,]\\d+)?\\s*(?:%|원|만원|명|학년도|년|초|위|관|개|호))");

    private final AiPipelineProperties aiProperties;
    private final MediaStorageService storageService;
    private volatile Path cachedFontsDir;

    public SubtitleAssGeneratorService(AiPipelineProperties aiProperties, MediaStorageService storageService) {
        this.aiProperties = aiProperties;
        this.storageService = storageService;
    }

    /**
     * FFmpeg {@code ass=filename='...':fontsdir='...'}에 전달할 내장 한글 폰트 디렉터리를 준비·반환합니다.
     *
     * <p>1순위: {@code app.ai.ffmpeg.font-dir}(Docker {@code /app/fonts})에 폰트 파일이 이미 있으면 그대로 사용.<br>
     * 2순위: 클래스패스 {@code /fonts/*.otf|ttf}를 스토리지 루트 하위 {@code fonts/}에 1회 원자 추출해 Windows/Linux 무관하게 보장.</p>
     */
    public Path resolveFontsDir() {
        Path existing = cachedFontsDir;
        if (existing != null && hasAnyBundledFont(existing)) {
            return existing;
        }
        synchronized (this) {
            if (cachedFontsDir != null && hasAnyBundledFont(cachedFontsDir)) {
                return cachedFontsDir;
            }
            String configuredDir = aiProperties != null && aiProperties.getFfmpeg() != null
                    ? aiProperties.getFfmpeg().getFontDir() : null;
            if (configuredDir != null && !configuredDir.isBlank()) {
                try {
                    Path dir = Path.of(configuredDir.trim());
                    if (hasAnyBundledFont(dir)) {
                        cachedFontsDir = dir;
                        return dir;
                    }
                } catch (Exception ignored) {
                }
            }
            Path targetDir = (storageService != null && storageService.rootDirectory() != null)
                    ? storageService.rootDirectory().resolve("fonts")
                    : Path.of(System.getProperty("java.io.tmpdir"), "cnsu-shorts-fonts");
            try {
                Files.createDirectories(targetDir);
                for (String fontFile : BUNDLED_FONT_FILES) {
                    Path dest = targetDir.resolve(fontFile);
                    if (Files.isRegularFile(dest) && Files.size(dest) > 10_000L) {
                        continue;
                    }
                    ClassPathResource res = new ClassPathResource("fonts/" + fontFile);
                    if (res.exists()) {
                        try (InputStream in = res.getInputStream()) {
                            Files.copy(in, dest, StandardCopyOption.REPLACE_EXISTING);
                        }
                    }
                }
                if (hasAnyBundledFont(targetDir)) {
                    cachedFontsDir = targetDir;
                    return targetDir;
                }
            } catch (Exception e) {
                log.warn("Failed to extract bundled Korean fonts to {}: {}", targetDir, e.getMessage());
            }
            return null;
        }
    }

    /** 워터마크·엔딩카드 {@code drawtext}용 내장 Pretendard-SemiBold 경로를 우선 반환합니다. */
    public Path resolvePrimaryDrawtextFont() {
        Path dir = resolveFontsDir();
        if (dir != null) {
            for (String candidate : List.of("Pretendard-SemiBold.otf", "Pretendard-Bold.otf", "Pretendard-Medium.otf")) {
                Path p = dir.resolve(candidate);
                if (Files.isRegularFile(p)) {
                    return p;
                }
            }
        }
        return null;
    }

    private static boolean hasAnyBundledFont(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return false;
        }
        return Files.isRegularFile(dir.resolve("Pretendard-SemiBold.otf"))
                || Files.isRegularFile(dir.resolve("Pretendard-Bold.otf"))
                || Files.isRegularFile(dir.resolve("GowunBatang-Bold.ttf"));
    }

    /** 자막 큐와 스타일·화면비를 기반으로 완전한 UTF-8 ASS v4+ 파일을 저장합니다. */
    public Path writeAssFile(
            Path target,
            List<SubtitleCueDto> cues,
            SubtitleStyleCode style,
            AspectRatioCode aspectRatio
    ) throws IOException {
        Files.createDirectories(target.getParent());
        String content = renderAss(cues, style, aspectRatio);
        Files.writeString(target, content, StandardCharsets.UTF_8);
        return target;
    }

    /**
     * 9종 시네마/TVCF 스타일 중 하나를 선택해 {@code [Script Info] / [V4+ Styles] / [Events]} 전체 ASS 문서를 생성합니다.
     */
    public String renderAss(
            List<SubtitleCueDto> cues,
            SubtitleStyleCode style,
            AspectRatioCode aspectRatio
    ) {
        SubtitleStyleCode canonical = (style == null ? SubtitleStyleCode.CINEMA_WHITE : style).canonical();
        if (canonical == SubtitleStyleCode.NONE || cues == null || cues.isEmpty()) {
            return "";
        }

        boolean portrait = aspectRatio == AspectRatioCode.PORTRAIT_9_16;
        int playResX = portrait ? 1080 : 1920;
        int playResY = portrait ? 1920 : 1080;
        // v4.1.2 9:16 YouTube Shorts & Instagram Reels 크로스플랫폼 대칭 중앙 세이프존(1080×1920):
        // 좌우 대칭 176px(중앙 x=540px 완벽 정렬 + 우측 버튼 열 회피) · 하단 450px(채널명·구독 바 완벽 회피)!
        int marginL = portrait ? 176 : 140;
        int marginR = portrait ? 176 : 140;
        int marginV = portrait ? 450 : 72;
        int centerX = playResX / 2;
        int maxLineChars = portrait ? 11 : 22;

        StringBuilder sb = new StringBuilder(4096);
        sb.append("[Script Info]\n");
        sb.append("ScriptType: v4.00+\n");
        sb.append("WrapStyle: 2\n");
        sb.append("ScaledBorderAndShadow: yes\n");
        sb.append("YCbCr Matrix: TV.709\n");
        sb.append("PlayResX: ").append(playResX).append('\n');
        sb.append("PlayResY: ").append(playResY).append("\n\n");

        sb.append("[V4+ Styles]\n");
        sb.append("Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, ")
                .append("Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n");

        int baseFontSize = switch (canonical) {
            case CINEMA_SERIF -> portrait ? 54 : 58;
            case SHORTS_POP -> portrait ? 64 : 68;
            case HIGHLIGHT_YELLOW -> portrait ? 50 : 54;
            case GLASS_PILL, CNSU_BADGE -> portrait ? 48 : 52;
            case DUAL_SPEAKER -> portrait ? 48 : 52;
            default -> portrait ? 54 : 58;
        };

        appendStyleDefinitions(sb, canonical, baseFontSize, marginL, marginR, marginV);

        sb.append("\n[Events]\n");
        sb.append("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n");

        // 비겹침·유효 큐 정리
        List<NormalizedCue> normalized = normalizeCues(cues);
        for (int i = 0; i < normalized.size(); i++) {
            NormalizedCue cur = normalized.get(i);
            double start = cur.startSec();
            double end = cur.endSec();
            if (i + 1 < normalized.size()) {
                double nextStart = normalized.get(i + 1).startSec();
                if (nextStart >= start + 0.1 - 1e-6 && end > nextStart) {
                    end = nextStart;
                }
            }
            String startTs = formatAssTimestamp(start);
            String endTs = formatAssTimestamp(end);
            List<String> lines = wrapKoreanLines(cur.cleanText(), maxLineChars);
            if (lines.isEmpty()) {
                continue;
            }
            appendStyledDialogueEvents(
                    sb, canonical, startTs, endTs, lines, cur.speaker(),
                    playResX, playResY, centerX, marginV, baseFontSize, portrait);
        }
        return sb.toString();
    }

    private static void appendStyleDefinitions(
            StringBuilder sb,
            SubtitleStyleCode canonical,
            int fontSize,
            int marginL,
            int marginR,
            int marginV
    ) {
        // ASS 컬러 표기: &HAABBGGRR (00=불투명, FF=투명)
        switch (canonical) {
            case CINEMA_WHITE -> sb.append(String.format(Locale.US,
                    "Style: Main,Pretendard SemiBold,%d,&H00FFFFFF,&H00FFFFFF,&H38101010,&H88000000,-1,0,0,0,100,100,0.8,0,1,2.6,2.2,2,%d,%d,%d,1\n",
                    fontSize, marginL, marginR, marginV));
            case CINEMA_SERIF -> sb.append(String.format(Locale.US,
                    "Style: Main,Gowun Batang,%d,&H00F8FAFC,&H00F8FAFC,&H48121418,&H90000000,-1,0,0,0,100,100,3.0,0,1,2.2,2.4,2,%d,%d,%d,1\n",
                    fontSize, marginL, marginR, marginV));
            case CINEMA_GRADIENT -> {
                sb.append("Style: Bg,Pretendard,%d,&H00000000,&H00000000,&HFF000000,&HFF000000,0,0,0,0,100,100,0,0,1,0,0,7,0,0,0,1\n".formatted(fontSize));
                sb.append(String.format(Locale.US,
                        "Style: Main,Pretendard SemiBold,%d,&H00FFFFFF,&H00FFFFFF,&H500C1018,&H99000000,-1,0,0,0,100,100,0.8,0,1,2.0,1.6,2,%d,%d,%d,1\n",
                        fontSize, marginL, marginR, marginV));
            }
            case GLASS_PILL -> {
                sb.append("Style: Bg,Pretendard,%d,&H3624170F,&H3624170F,&HD2FFFFFF,&HFF000000,0,0,0,0,100,100,0,0,1,1.5,0,7,0,0,0,1\n".formatted(fontSize));
                sb.append(String.format(Locale.US,
                        "Style: Main,Pretendard SemiBold,%d,&H00FFFFFF,&H00FFFFFF,&H660A0F18,&HAA000000,-1,0,0,0,100,100,0.6,0,1,1.0,1.0,5,%d,%d,%d,1\n",
                        fontSize, marginL, marginR, marginV));
            }
            case CNSU_BADGE -> {
                sb.append("Style: Bg,Pretendard,%d,&H1444270F,&H1444270F,&HBBF8BD38,&HFF000000,0,0,0,0,100,100,0,0,1,1.2,0,7,0,0,0,1\n".formatted(fontSize));
                sb.append("Style: Accent,Pretendard,%d,&H00F8BD38,&H00F8BD38,&HFF000000,&HFF000000,0,0,0,0,100,100,0,0,1,0,0,7,0,0,0,1\n".formatted(fontSize));
                sb.append(String.format(Locale.US,
                        "Style: Main,Pretendard Bold,%d,&H00FFFFFF,&H00FFFFFF,&H66081222,&HAA000000,-1,0,0,0,100,100,0.5,0,1,1.0,1.0,5,%d,%d,%d,1\n",
                        fontSize, marginL, marginR, marginV));
            }
            case SHORTS_POP -> sb.append(String.format(Locale.US,
                    "Style: Main,Black Han Sans,%d,&H00FFFFFF,&H0047E0FD,&H00120F0A,&H70000000,0,0,0,0,100,100,1.0,0,1,5.2,3.4,2,%d,%d,%d,1\n",
                    fontSize, marginL, marginR, marginV));
            case HIGHLIGHT_YELLOW -> {
                sb.append("Style: Bg,Pretendard,%d,&H0015CCFA,&H0015CCFA,&HFF000000,&H88000000,0,0,0,0,100,100,0,0,1,0,3.0,7,0,0,0,1\n".formatted(fontSize));
                sb.append(String.format(Locale.US,
                        "Style: Main,Pretendard Bold,%d,&H00271811,&H00271811,&HFF000000,&HFF000000,-1,0,0,0,100,100,0.4,0,1,0,0,5,%d,%d,%d,1\n",
                        fontSize, marginL, marginR, marginV));
            }
            case DUAL_SPEAKER -> {
                sb.append("Style: Bg,Pretendard,%d,&H281E140B,&H281E140B,&HD8FFFFFF,&HFF000000,0,0,0,0,100,100,0,0,1,1.2,0,7,0,0,0,1\n".formatted(fontSize));
                sb.append("Style: BadgeA,Pretendard Bold,%d,&H00FFFFFF,&H00FFFFFF,&HFF000000,&HFF000000,-1,0,0,0,100,100,0.4,0,1,0,0,5,0,0,0,1\n"
                        .formatted(Math.max(26, (int) Math.round(fontSize * 0.62))));
                sb.append("Style: BadgeB,Pretendard Bold,%d,&H00FFFFFF,&H00FFFFFF,&HFF000000,&HFF000000,-1,0,0,0,100,100,0.4,0,1,0,0,5,0,0,0,1\n"
                        .formatted(Math.max(26, (int) Math.round(fontSize * 0.62))));
                sb.append(String.format(Locale.US,
                        "Style: Main,Pretendard SemiBold,%d,&H00FFFFFF,&H00FFFFFF,&H550A0E16,&H88000000,-1,0,0,0,100,100,0.5,0,1,1.4,1.2,5,%d,%d,%d,1\n",
                        fontSize, marginL, marginR, marginV));
            }
            default -> sb.append(String.format(Locale.US,
                    "Style: Main,Pretendard SemiBold,%d,&H00FFFFFF,&H00FFFFFF,&H38101010,&H88000000,-1,0,0,0,100,100,0.8,0,1,2.6,2.2,2,%d,%d,%d,1\n",
                    fontSize, marginL, marginR, marginV));
        }
    }

    private static void appendStyledDialogueEvents(
            StringBuilder sb,
            SubtitleStyleCode canonical,
            String startTs,
            String endTs,
            List<String> lines,
            String speaker,
            int playResX,
            int playResY,
            int centerX,
            int marginV,
            int fontSize,
            boolean portrait
    ) {
        String joined = String.join("\\N", lines);
        int lineCount = lines.size();
        int maxTextWidthPx = estimateMaxLineWidthPx(lines, fontSize, canonical == SubtitleStyleCode.CINEMA_SERIF ? 3.0 : 0.8);
        int lineHeightPx = (int) Math.round(fontSize * 1.34);
        int textBlockH = lineHeightPx * lineCount;

        switch (canonical) {
            case CINEMA_WHITE -> sb.append("Dialogue: 1,").append(startTs).append(',').append(endTs)
                    .append(",Main,,0,0,0,,{\\fad(100,80)}").append(joined).append('\n');

            case CINEMA_SERIF -> sb.append("Dialogue: 1,").append(startTs).append(',').append(endTs)
                    .append(",Main,,0,0,0,,{\\fad(160,120)}").append(joined).append('\n');

            case CINEMA_GRADIENT -> {
                // v6.1: 9:16 세로에서는 StudioFrame 하단 안전 경계(bottomInset=405px @ 1080x1920)와 정확히 정렬해 하단 프레임 밖 비침 제거
                int scrimBottom = portrait ? (playResY - 405) : playResY;
                int scrimLeft = portrait ? 45 : 0;
                int scrimW = playResX - scrimLeft * 2;
                int scrimTop = Math.max(0, Math.min(scrimBottom - 96, playResY - marginV - textBlockH - 56));
                int bands = 4;
                int bandH = Math.max(20, (scrimBottom - scrimTop) / bands);
                String[] bandAlphas = { "DF", "B8", "8E", "68" };
                for (int b = 0; b < bands; b++) {
                    int y0 = scrimTop + b * bandH;
                    int y1 = (b == bands - 1) ? scrimBottom : (y0 + bandH + 2);
                    sb.append("Dialogue: 0,").append(startTs).append(',').append(endTs)
                            .append(",Bg,,0,0,0,,{\\an7\\pos(").append(scrimLeft).append(',').append(y0)
                            .append(")\\1c&H000000&\\1a&H").append(bandAlphas[b])
                            .append("&\\fad(120,100)\\p1}m 0 0 l ")
                            .append(scrimW).append(" 0 l ").append(scrimW).append(' ').append(y1 - y0)
                            .append(" l 0 ").append(y1 - y0).append("{\\p0}\n");
                }
                sb.append("Dialogue: 1,").append(startTs).append(',').append(endTs)
                        .append(",Main,,0,0,0,,{\\fad(110,90)}").append(joined).append('\n');
            }

            case GLASS_PILL -> {
                int padX = portrait ? 38 : 44;
                int padY = portrait ? 20 : 22;
                int boxW = Math.min(playResX - 80, maxTextWidthPx + padX * 2);
                int boxH = textBlockH + padY * 2;
                int radius = Math.min(28, boxH / 2);
                int boxX = clampBoxX(centerX - boxW / 2, boxW, playResX);
                int boxY = Math.max(40, playResY - marginV - boxH);
                int textCx = boxX + boxW / 2;
                int textCy = boxY + boxH / 2;
                sb.append("Dialogue: 0,").append(startTs).append(',').append(endTs)
                        .append(",Bg,,0,0,0,,{\\an7\\pos(").append(boxX).append(',').append(boxY)
                        .append(")\\fad(100,80)\\p1}").append(roundedRectDrawing(boxW, boxH, radius)).append("{\\p0}\n");
                sb.append("Dialogue: 1,").append(startTs).append(',').append(endTs)
                        .append(",Main,,0,0,0,,{\\an5\\pos(").append(textCx).append(',').append(textCy)
                        .append(")\\fad(100,80)}").append(joined).append('\n');
            }

            case CNSU_BADGE -> {
                int stripeW = 10;
                int padLeft = 36;
                int padRight = 38;
                int padY = portrait ? 20 : 22;
                int boxW = Math.min(playResX - 80, maxTextWidthPx + stripeW + padLeft + padRight);
                int boxH = textBlockH + padY * 2;
                int radius = 16;
                int boxX = clampBoxX(centerX - boxW / 2, boxW, playResX);
                int boxY = Math.max(40, playResY - marginV - boxH);
                int textCx = boxX + stripeW + (boxW - stripeW) / 2;
                int textCy = boxY + boxH / 2;
                // 네이비 카드(Layer 0)
                sb.append("Dialogue: 0,").append(startTs).append(',').append(endTs)
                        .append(",Bg,,0,0,0,,{\\an7\\pos(").append(boxX).append(',').append(boxY)
                        .append(")\\fad(100,80)\\p1}").append(roundedRectDrawing(boxW, boxH, radius)).append("{\\p0}\n");
                // 스카이블루 좌측 브랜드 포인트 바(Layer 1)
                int barH = Math.max(24, boxH - 22);
                int barX = boxX + 12;
                int barY = boxY + (boxH - barH) / 2;
                sb.append("Dialogue: 1,").append(startTs).append(',').append(endTs)
                        .append(",Accent,,0,0,0,,{\\an7\\pos(").append(barX).append(',').append(barY)
                        .append(")\\fad(100,80)\\p1}").append(roundedRectDrawing(stripeW, barH, 5)).append("{\\p0}\n");
                // 텍스트(Layer 2)
                sb.append("Dialogue: 2,").append(startTs).append(',').append(endTs)
                        .append(",Main,,0,0,0,,{\\an5\\pos(").append(textCx).append(',').append(textCy)
                        .append(")\\fad(100,80)}").append(joined).append('\n');
            }

            case SHORTS_POP -> {
                String highlighted = highlightPopKeywords(joined);
                sb.append("Dialogue: 1,").append(startTs).append(',').append(endTs)
                        .append(",Main,,0,0,0,,{\\fad(60,70)\\fscx90\\fscy90\\t(0,110,\\fscx104\\fscy104)\\t(110,190,\\fscx100\\fscy100)}")
                        .append(highlighted).append('\n');
            }

            case HIGHLIGHT_YELLOW -> {
                int padX = portrait ? 34 : 40;
                int padY = portrait ? 18 : 20;
                int boxW = Math.min(playResX - 80, maxTextWidthPx + padX * 2);
                int boxH = textBlockH + padY * 2;
                int radius = Math.min(20, boxH / 3);
                int boxX = clampBoxX(centerX - boxW / 2, boxW, playResX);
                int boxY = Math.max(40, playResY - marginV - boxH);
                int textCx = boxX + boxW / 2;
                int textCy = boxY + boxH / 2;
                sb.append("Dialogue: 0,").append(startTs).append(',').append(endTs)
                        .append(",Bg,,0,0,0,,{\\an7\\pos(").append(boxX).append(',').append(boxY)
                        .append(")\\fad(90,70)\\p1}").append(roundedRectDrawing(boxW, boxH, radius)).append("{\\p0}\n");
                sb.append("Dialogue: 1,").append(startTs).append(',').append(endTs)
                        .append(",Main,,0,0,0,,{\\an5\\pos(").append(textCx).append(',').append(textCy)
                        .append(")\\fad(90,70)}").append(joined).append('\n');
            }

            case DUAL_SPEAKER -> {
                int padX = portrait ? 34 : 40;
                int padY = portrait ? 18 : 20;
                int boxW = Math.min(playResX - 80, maxTextWidthPx + padX * 2);
                int boxH = textBlockH + padY * 2;
                int radius = 20;
                int boxX = clampBoxX(centerX - boxW / 2, boxW, playResX);
                int boxY = Math.max(100, playResY - marginV - boxH);
                int textCx = boxX + boxW / 2;
                int textCy = boxY + boxH / 2;

                // 다크 반투명 대사 카드(Layer 0)
                sb.append("Dialogue: 0,").append(startTs).append(',').append(endTs)
                        .append(",Bg,,0,0,0,,{\\an7\\pos(").append(boxX).append(',').append(boxY)
                        .append(")\\fad(100,80)\\p1}").append(roundedRectDrawing(boxW, boxH, radius)).append("{\\p0}\n");

                // 화자 라벨이 있으면 카드 상단에 컬러 뱃지(수험생=#0284C7 스카이블루 / 선배·교수님=#059669 에메랄드) 표시
                if (speaker != null && !speaker.isBlank()) {
                    String safeSpeaker = sanitizeAssText(speaker);
                    boolean isSecond = safeSpeaker.contains("선배") || safeSpeaker.contains("교수")
                            || safeSpeaker.contains("재학생") || safeSpeaker.contains("B");
                    String badgeFillBgr = isSecond ? "&H00699605&" : "&H00C78402&";
                    int badgeFontSize = Math.max(26, (int) Math.round(fontSize * 0.62));
                    int badgeW = Math.max(110, estimateLineWidthPx(safeSpeaker, badgeFontSize, 0.4) + 38);
                    int badgeH = badgeFontSize + 18;
                    int badgeX = boxX + 20;
                    int badgeY = Math.max(20, boxY - badgeH + 6);
                    sb.append("Dialogue: 1,").append(startTs).append(',').append(endTs)
                            .append(",Bg,,0,0,0,,{\\an7\\pos(").append(badgeX).append(',').append(badgeY)
                            .append(")\\1c").append(badgeFillBgr).append("\\1a&H00&\\bord0\\fad(100,80)\\p1}")
                            .append(roundedRectDrawing(badgeW, badgeH, badgeH / 2)).append("{\\p0}\n");
                    sb.append("Dialogue: 2,").append(startTs).append(',').append(endTs)
                            .append(isSecond ? ",BadgeB" : ",BadgeA").append(",,0,0,0,,{\\an5\\pos(")
                            .append(badgeX + badgeW / 2).append(',').append(badgeY + badgeH / 2)
                            .append(")\\fad(100,80)}").append(safeSpeaker).append('\n');
                }
                sb.append("Dialogue: 2,").append(startTs).append(',').append(endTs)
                        .append(",Main,,0,0,0,,{\\an5\\pos(").append(textCx).append(',').append(textCy)
                        .append(")\\fad(100,80)}").append(joined).append('\n');
            }
            default -> sb.append("Dialogue: 1,").append(startTs).append(',').append(endTs)
                    .append(",Main,,0,0,0,,{\\fad(100,80)}").append(joined).append('\n');
        }
    }

    /** ASS 벡터 드로잉({\p1}) 베지에 곡선으로 둥근 모서리 사각형(width × height, 모서리 반경 r)을 생성합니다. */
    static String roundedRectDrawing(int w, int h, int r) {
        int rr = Math.max(0, Math.min(r, Math.min(w, h) / 2));
        if (rr == 0) {
            return "m 0 0 l " + w + " 0 l " + w + " " + h + " l 0 " + h;
        }
        int c = (int) Math.round(rr * 0.5523);
        int x1 = w - rr;
        int y1 = h - rr;
        return new StringBuilder(160)
                .append("m ").append(rr).append(" 0 ")
                .append("l ").append(x1).append(" 0 ")
                .append("b ").append(x1 + c).append(" 0 ").append(w).append(' ').append(rr - c).append(' ').append(w).append(' ').append(rr).append(' ')
                .append("l ").append(w).append(' ').append(y1).append(' ')
                .append("b ").append(w).append(' ').append(y1 + c).append(' ').append(x1 + c).append(' ').append(h).append(' ').append(x1).append(' ').append(h).append(' ')
                .append("l ").append(rr).append(' ').append(h).append(' ')
                .append("b ").append(rr - c).append(' ').append(h).append(" 0 ").append(y1 + c).append(" 0 ").append(y1).append(' ')
                .append("l 0 ").append(rr).append(' ')
                .append("b 0 ").append(rr - c).append(' ').append(rr - c).append(" 0 ").append(rr).append(" 0")
                .toString();
    }

    /** {@code shorts_pop} 스타일에서 숫자·핵심 입시 키워드에 골드(#FDE047 = &H0047E0FD&) 인라인 강조 태그를 적용합니다. */
    static String highlightPopKeywords(String escapedAssText) {
        if (escapedAssText == null || escapedAssText.isBlank()) {
            return "";
        }
        Matcher m = POP_KEYWORD_PATTERN.matcher(escapedAssText);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            String token = m.group(1);
            m.appendReplacement(out, Matcher.quoteReplacement("{\\1c&H0047E0FD&}" + token + "{\\1c&H00FFFFFF&}"));
        }
        m.appendTail(out);
        return out.toString();
    }

    /** 한글(0.98em)·영문/숫자(0.60em)·공백(0.32em) 가중치로 ASS PlayRes 픽셀 폭을 정밀 추정합니다. */
    static int estimateMaxLineWidthPx(List<String> lines, int fontSize, double spacingPx) {
        int max = 0;
        for (String line : lines) {
            max = Math.max(max, estimateLineWidthPx(line, fontSize, spacingPx));
        }
        return max;
    }

    static int estimateLineWidthPx(String line, int fontSize, double spacingPx) {
        if (line == null || line.isEmpty()) {
            return 0;
        }
        double em = 0.0;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch == ' ') {
                em += 0.32;
            } else if (ch < 128) {
                em += 0.60;
            } else {
                em += 0.98;
            }
        }
        double total = em * fontSize + Math.max(0, line.length() - 1) * spacingPx;
        return (int) Math.ceil(total);
    }

    private static int clampBoxX(int desiredX, int boxW, int playResX) {
        int minX = 32;
        int maxX = Math.max(minX, playResX - boxW - 32);
        return Math.max(minX, Math.min(desiredX, maxX));
    }

    /** ASS 오버라이드 태그 인젝션({...}, <...>, \)을 완전 제거합니다. */
    public static String sanitizeAssText(String raw) {
        if (raw == null) {
            return "";
        }
        return raw
                .replaceAll("\\{[^}]*\\}", "")
                .replaceAll("<[^>]*>", "")
                .replaceAll("[<>{}\\\\]", "")
                .replaceAll("[\\r\\n\\t\\u3000\\u00A0]+", " ")
                .replaceAll("\\s{2,}", " ")
                .trim();
    }

    /**
     * 화면비별 권장 글자 수(16:9 22자 / 9:16 11자)를 기준으로 한국어 구두점·의미 어절 경계를 존중해 균등 2줄 분할합니다 (v7.1).
     *
     * <p>단순 중앙 거리만 보던 기존 분할에서 발생하던 {@code "한 / 번에!"}, {@code "2027 / 수시"} 같은 어색한 분절을
     * 구두점 우선 가산점 + 1글자 관형사/부사 고아 금지 + 연도·숫자·핵심 고유명사 결합 페널티로 차단합니다.</p>
     */
    public static List<String> wrapKoreanLines(String cleanText, int maxLineChars) {
        if (cleanText == null || cleanText.isBlank()) {
            return List.of();
        }
        String s = cleanText.trim();
        if (s.length() <= maxLineChars) {
            return List.of(s);
        }
        int len = s.length();
        double mid = len / 2.0;
        int bestSplit = -1;
        double bestScore = Double.POSITIVE_INFINITY;

        for (int i = 1; i < len - 1; i++) {
            if (s.charAt(i) != ' ') {
                continue;
            }
            String l1 = s.substring(0, i).trim();
            String l2 = s.substring(i + 1).trim();
            if (l1.isEmpty() || l2.isEmpty()) {
                continue;
            }

            double score = Math.abs(i - mid);

            // 1) 구두점(, ! ? · :) 직후 분할 강력 우대 (자연스러운 호흡 지점)
            char prevCh = l1.charAt(l1.length() - 1);
            boolean afterPunct = prevCh == ',' || prevCh == '!' || prevCh == '?' || prevCh == '·' || prevCh == ':';
            double ratio = (double) l1.length() / len;
            if (afterPunct && ratio >= 0.28 && ratio <= 0.72) {
                score -= 11.0;
            }

            // 2) 너무 짧은 고아 줄(1~3자) 방지 및 권장 폭 과도 초과 억제
            int minLine = Math.min(l1.length(), l2.length());
            if (minLine < 4) {
                score += (4 - minLine) * 9.0;
            }
            int softMax = maxLineChars + (maxLineChars >= 18 ? 4 : 2);
            if (l1.length() > softMax) {
                score += (l1.length() - softMax) * 6.0;
            }
            if (l2.length() > softMax) {
                score += (l2.length() - softMax) * 6.0;
            }

            // 3) 1글자 관형사/부사 고아("... 한 / 번에", "... 더 / 빠르게") 및 밀착 한국어 구절 분리 강력 금지
            String prevWord = lastToken(l1);
            String nextWord = firstToken(l2);
            if (isKoreanOrphanModifier(prevWord)) {
                score += 20.0;
            }
            if (isTightKoreanPair(prevWord, nextWord)) {
                score += 18.0;
            }

            if (score < bestScore) {
                bestScore = score;
                bestSplit = i;
            }
        }
        if (bestSplit > 0 && bestSplit < len - 1) {
            String l1 = s.substring(0, bestSplit).trim();
            String l2 = s.substring(bestSplit + 1).trim();
            if (!l1.isEmpty() && !l2.isEmpty()) {
                return List.of(l1, l2);
            }
        }
        int midIdx = len / 2;
        return List.of(s.substring(0, midIdx).trim(), s.substring(midIdx).trim());
    }

    private static String lastToken(String line) {
        int idx = line.lastIndexOf(' ');
        String tok = idx >= 0 ? line.substring(idx + 1) : line;
        return tok.replaceAll("[,!?.·:;\"'()\\[\\]]+$", "");
    }

    private static String firstToken(String line) {
        int idx = line.indexOf(' ');
        String tok = idx >= 0 ? line.substring(0, idx) : line;
        return tok.replaceAll("^[,!?.·:;\"'()\\[\\]]+", "");
    }

    private static boolean isKoreanOrphanModifier(String word) {
        if (word == null || word.length() != 1) {
            return false;
        }
        return "한두세더수못안잘새꼭다딱내이그저첫각온단".indexOf(word.charAt(0)) >= 0;
    }

    private static boolean isTightKoreanPair(String prevWord, String nextWord) {
        if (prevWord == null || prevWord.isEmpty() || nextWord == null || nextWord.isEmpty()) {
            return false;
        }
        // 연도 + 수시/정시/학년도/입시/신입 ("2027 / 수시" 방지)
        if (prevWord.matches("^20\\d{2}년?$")
                && (nextWord.startsWith("수시") || nextWord.startsWith("정시")
                        || nextWord.startsWith("학년도") || nextWord.startsWith("입시") || nextWord.startsWith("신입"))) {
            return true;
        }
        // 핵심 입시·혜택 고정 어구
        if ("등록금".equals(prevWord) && (nextWord.startsWith("0원") || nextWord.startsWith("전액") || nextWord.startsWith("무료"))) {
            return true;
        }
        if ("전액".equals(prevWord) && (nextWord.startsWith("장학") || nextWord.startsWith("무료") || nextWord.startsWith("지원"))) {
            return true;
        }
        if (("한".equals(prevWord) || "두".equals(prevWord) || "세".equals(prevWord))
                && (nextWord.startsWith("번") || nextWord.startsWith("곳") || nextWord.startsWith("눈") || nextWord.startsWith("걸음"))) {
            return true;
        }
        if ("프로".equals(prevWord) && (nextWord.startsWith("셰프") || nextWord.startsWith("전문"))) {
            return true;
        }
        if ("충남도립".equals(prevWord) && nextWord.startsWith("대학")) {
            return true;
        }
        // 숫자 + 의존 단위 ("100 / %" 방지)
        return prevWord.matches("^\\d+(?:[.,]\\d+)?$")
                && nextWord.matches("^(?:원|만원|%|명|년|초|컷|개|위|차|호|관).*");
    }

    /** 초 단위 시각을 ASS 표준 센티초 타임스탬프({@code H:MM:SS.cc})로 변환합니다. */
    public static String formatAssTimestamp(double seconds) {
        double clamped = Math.max(0.0, Math.min(seconds, 35_999.99));
        long totalCs = Math.round(clamped * 100.0);
        long hours = totalCs / 360_000L;
        long minutes = (totalCs % 360_000L) / 6_000L;
        long secs = (totalCs % 6_000L) / 100L;
        long cs = totalCs % 100L;
        return String.format(Locale.US, "%d:%02d:%02d.%02d", hours, minutes, secs, cs);
    }

    private record NormalizedCue(double startSec, double endSec, String cleanText, String speaker) {}

    private static List<NormalizedCue> normalizeCues(List<SubtitleCueDto> cues) {
        List<NormalizedCue> out = new ArrayList<>(cues.size());
        for (SubtitleCueDto cue : cues) {
            if (cue == null || cue.text() == null || cue.text().isBlank()) {
                continue;
            }
            String clean = sanitizeAssText(cue.text());
            if (clean.isEmpty()) {
                continue;
            }
            double start = Math.max(0.0, cue.startSec());
            double end = Math.max(start + 0.1, cue.endSec());
            out.add(new NormalizedCue(start, end, clean, cue.speaker()));
        }
        return out;
    }
}
