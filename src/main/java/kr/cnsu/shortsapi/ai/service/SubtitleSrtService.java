package kr.cnsu.shortsapi.ai.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import kr.cnsu.shortsapi.request.dto.ProposalSceneDto;
import kr.cnsu.shortsapi.request.dto.SubtitleCueDto;
import org.springframework.stereotype.Service;

/**
 * 후반 제작 파이프라인 STEP 4: 컷별 자막 큐 생성, 화자 라벨링 및 표준 UTF-8 SRT 직렬화 서비스 (WBS B5).
 *
 * <p><b>전체 시스템 내 역할 및 연결:</b></p>
 * <ul>
 *   <li>앞단: 기획안({@link ProposalSceneDto})을 자막 큐({@link SubtitleCueDto})로 변환해 {@link SubtitleTimingAlignerService}의 음성 싱크 정렬 입력으로 제공합니다.</li>
 *   <li>뒷단: {@link FfmpegVideoComposerService}가 FFmpeg {@code subtitles} 필터 burn-in 및 다운로드용 {@code .srt} 파일을 기록할 때 호출합니다.</li>
 *   <li>검수실(S06): 사용자가 자막 텍스트·타임코드를 수정해 $0 재합성할 때도 동일한 SRT 직렬화·인젝션 방어 규칙을 거칩니다.</li>
 * </ul>
 *
 * <p><b>핵심 규칙 및 보안:</b></p>
 * <ul>
 *   <li>밀리초 정밀도({@code HH:MM:SS,mmm}) 타임스탬프와 인접 큐 비겹침 클램핑으로 libass 자막 겹침을 차단합니다.</li>
 *   <li>모바일 세로/가로 쇼츠 가독성을 위해 20자 초과 문장은 중앙 기준 가장 가까운 공백에서 균등 2줄로 분할합니다.</li>
 *   <li>{@code {...}}, {@code <...>}, {@code \} 등 libass/SRT 오버라이드 태그를 제거해 자막 렌더링 인젝션을 방어합니다.</li>
 * </ul>
 */
@Service
public class SubtitleSrtService {

    // ==========================================================================
    // 1. 상수 및 기획안 컷 → 자막 큐 변환 (2인 대화 화자 라벨링 포함)
    // ==========================================================================

    /** 모바일 쇼츠 화면에서 한 줄이 지나치게 길어지지 않도록 강제하는 1줄 최대 권장 글자 수 */
    private static final int MAX_LINE_CHARS = 20;

    /** 기본 1인 내레이션 시나리오용 오버로드 ({@code twoPersonDialogue = false}). */
    public List<SubtitleCueDto> buildCuesFromScenes(List<ProposalSceneDto> scenes, int totalDurationSec) {
        return buildCuesFromScenes(scenes, totalDurationSec, false);
    }

    /**
     * 컷별 기획안 대본 목록을 순차 타임코드가 부여된 자막 큐 목록으로 변환합니다.
     *
     * <p>마지막 컷은 총 목표 길이({@code totalDurationSec})에 맞춰 끝 시각을 정렬하며,
     * 2인 대화 시나리오이거나 영문 비주얼 프롬프트에 화자 힌트(Speaker A/B)가 있으면
     * V8 {@code speaker} 필드("수험생" / "선배")를 자동 부여합니다.
     * (1컷 캠퍼스 전경 오프닝은 공용 안내 내레이션이므로 {@code speaker=null}을 유지합니다.)</p>
     */
    public List<SubtitleCueDto> buildCuesFromScenes(
            List<ProposalSceneDto> scenes,
            int totalDurationSec,
            boolean twoPersonDialogue
    ) {
        if (scenes == null || scenes.isEmpty()) {
            return List.of(new SubtitleCueDto(1, 0, Math.max(5, totalDurationSec), "1컷", "충남도립대학교 입시 안내"));
        }
        List<SubtitleCueDto> cues = new ArrayList<>(scenes.size());
        double cursorSec = 0.0;
        for (int i = 0; i < scenes.size(); i++) {
            ProposalSceneDto sc = scenes.get(i);
            int dur = sc.durationSec() != null && sc.durationSec() > 0 ? sc.durationSec() : 5;
            double endSec = (i == scenes.size() - 1 && totalDurationSec > cursorSec)
                    ? totalDurationSec
                    : cursorSec + dur;
            String text = sc.narrationKo() == null || sc.narrationKo().isBlank()
                    ? (sc.label() == null || sc.label().isBlank() ? (i + 1) + "컷" : sc.label())
                    : sc.narrationKo().trim();
            String label = sc.label() == null || sc.label().isBlank() ? (i + 1) + "컷" : sc.label();
            String speaker = resolveSceneSpeaker(sc, i + 1, twoPersonDialogue);
            cues.add(new SubtitleCueDto(i + 1, cursorSec, endSec, label, text, speaker));
            cursorSec = endSec;
        }
        return cues;
    }

    /**
     * 개별 컷의 화자 라벨("수험생" / "선배" / {@code null})을 판별합니다.
     *
     * <p>판별 우선순위:</p>
     * <ol>
     *   <li>영문 비주얼 프롬프트에 명시된 역할 키워드({@code speaker b/university senior} → 선배,
     *       {@code speaker a/curious student protagonist} → 수험생)를 최우선 적용합니다.</li>
     *   <li>2인 대화 모드가 아니면 {@code null}(단일 내레이션), 2인 대화 모드의 1컷은 오프닝 내레이션으로 {@code null}을 유지합니다.</li>
     *   <li>2컷 이후부터는 짝수 컷 "수험생"(질문) ↔ 홀수 컷 "선배"(답변) 교대 패턴으로 자동 배정합니다.</li>
     * </ol>
     */
    static String resolveSceneSpeaker(ProposalSceneDto sc, int sceneNo, boolean twoPersonDialogue) {
        // 1순위: V13 구조화 화자 라벨(proposal_scenes.speaker / speaker_label) 우선 적용 (BUG-3 수정)
        if (sc != null) {
            String spkCode = sc.speaker() == null ? "" : sc.speaker().trim().toUpperCase(java.util.Locale.ROOT);
            if ("NARRATOR".equals(spkCode) || "VO".equals(spkCode)) {
                return null;
            }
            if (sc.speakerLabel() != null && !sc.speakerLabel().isBlank()) {
                return sc.speakerLabel().trim();
            }
            if ("B".equals(spkCode)) {
                return "선배";
            }
            if ("A".equals(spkCode) && twoPersonDialogue) {
                return "수험생";
            }
        }
        // 2순위: 레거시 영문 프롬프트 화자 힌트 (단, "Speaker A asks Speaker B" 이중 언급 오탐 방지를 위해 위치 비교)
        String prompt = sc == null || sc.visualPromptEn() == null
                ? "" : sc.visualPromptEn().toLowerCase(java.util.Locale.ROOT);
        int idxA = prompt.indexOf("speaker a");
        int idxB = prompt.indexOf("speaker b");
        if (idxB >= 0 && (idxA < 0 || idxB < idxA)) {
            return "선배";
        }
        if (idxA >= 0) {
            return "수험생";
        }
        if (prompt.contains("university senior")) {
            return "선배";
        }
        if (prompt.contains("curious student protagonist")) {
            return "수험생";
        }
        if (!twoPersonDialogue || sceneNo <= 1) {
            return null;
        }
        return (sceneNo % 2 == 1) ? "선배" : "수험생";
    }

    // ==========================================================================
    // 2. 표준 SRT 텍스트 직렬화 및 UTF-8 파일 출력
    // ==========================================================================

    /**
     * 자막 큐 목록을 표준 SubRip(SRT) 문자열로 렌더링합니다.
     *
     * <p>빈 문구·태그만 남는 큐는 건너뛰고, 각 큐는 최소 0.1초 길이를 보장합니다.
     * 다음 큐의 시작 시각보다 현재 큐의 종료 시각이 뒤로 넘어가는 경우(겹침)에는
     * 다음 큐 시작 시각에 맞춰 종료 시각을 잘라내어 두 자막이 동시에 겹쳐 쌓이는 현상을 방지합니다.</p>
     */
    public String renderSrt(List<SubtitleCueDto> cues) {
        if (cues == null || cues.isEmpty()) {
            return "";
        }
        record RenderItem(double startSec, double endSec, String wrapped) {}
        List<RenderItem> items = new ArrayList<>(cues.size());
        for (SubtitleCueDto cue : cues) {
            if (cue == null || cue.text() == null || cue.text().isBlank()) {
                continue;
            }
            String wrapped = wrapTwoLines(cue.text().trim());
            if (wrapped.isEmpty()) {
                continue;
            }
            double start = Math.max(0.0, cue.startSec());
            double end = Math.max(start + 0.1, cue.endSec());
            items.add(new RenderItem(start, end, wrapped));
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            RenderItem cur = items.get(i);
            double start = cur.startSec();
            double end = cur.endSec();
            if (i + 1 < items.size()) {
                double nextStart = items.get(i + 1).startSec();
                // 부동소수점 오차(1e-6)를 감안해 최소 0.1초 간격이 확보될 때만 다음 큐 시작점으로 종단 클램핑
                if (nextStart >= start + 0.1 - 1e-6 && end > nextStart) {
                    end = nextStart;
                }
            }
            sb.append(i + 1).append('\n')
                    .append(formatSrtTimestamp(start)).append(" --> ").append(formatSrtTimestamp(end)).append('\n')
                    .append(cur.wrapped()).append("\n\n");
        }
        return sb.toString();
    }

    /** 렌더링된 SRT 문자열을 부모 디렉터리 생성과 함께 UTF-8 파일로 저장합니다. */
    public Path writeSrtFile(Path target, List<SubtitleCueDto> cues) throws IOException {
        Files.createDirectories(target.getParent());
        Files.writeString(target, renderSrt(cues), StandardCharsets.UTF_8);
        return target;
    }

    // ==========================================================================
    // 3. 밀리초 SRT 타임스탬프 포맷팅 및 모바일 2줄 줄바꿈·인젝션 방어
    // ==========================================================================

    /** 정수 초 단위 타임스탬프 포맷용 오버로드. */
    static String formatSrtTimestamp(int totalSeconds) {
        return formatSrtTimestamp((double) totalSeconds);
    }

    /**
     * 초 단위 실수 시각을 SRT 표준 밀리초 형식({@code HH:MM:SS,mmm})으로 변환합니다.
     *
     * <p>음수는 0초로, 99:59:59,999(359,999.999초) 초과는 상한으로 클램핑한 뒤
     * 밀리초 정수로 반올림하여 초/분 자리올림 경계(예: 59.9999초 → 01:00,000)에서 오차가 생기지 않게 합니다.</p>
     */
    static String formatSrtTimestamp(double totalSeconds) {
        double clamped = Math.max(0.0, Math.min(totalSeconds, 359_999.999));
        long totalMillis = Math.round(clamped * 1000.0);
        long hours = totalMillis / 3_600_000L;
        long minutes = (totalMillis % 3_600_000L) / 60_000L;
        long seconds = (totalMillis % 60_000L) / 1000L;
        long millis = totalMillis % 1000L;
        return String.format("%02d:%02d:%02d,%03d", hours, minutes, seconds, millis);
    }

    /**
     * 자막 문구에서 렌더링 인젝션 태그를 제거하고, {@value #MAX_LINE_CHARS}자 초과 시 균등 2줄로 분할합니다.
     *
     * <p>libass는 SRT 내부의 {@code {\...}} ASS 오버라이드 태그나 HTML 태그({@code <font>}), 역슬래시 이스케이프({@code \N})를
     * 해석할 수 있으므로 이를 선제 제거하여 악성/의도치 않은 스타일 변조를 차단합니다.
     * 줄바꿈은 문자열 정중앙에 가장 가까운 공백 위치를 찾아 어절이 끊기지 않게 나누며, 공백이 없는 긴 문자열만 중앙 분할합니다.</p>
     */
    static String wrapTwoLines(String text) {
        // libass/SRT 오버라이드 태그({...}, <...>) 및 중첩 태그 잔여 구분자(<, >, {, }, \)까지 완전 제거해 ASS 스타일 인젝션 차단
        String sanitized = text
                .replaceAll("\\{[^}]*\\}", "")
                .replaceAll("<[^>]*>", "")
                .replaceAll("[<>{}\\\\]", "");
        String normalized = sanitized.replaceAll("[\\s\\u3000\\u00A0]+", " ").strip();
        if (normalized.length() <= MAX_LINE_CHARS) {
            return normalized;
        }
        int mid = normalized.length() / 2;
        int splitAt = -1;
        int bestDist = Integer.MAX_VALUE;
        for (int i = 0; i < normalized.length(); i++) {
            if (normalized.charAt(i) == ' ') {
                int dist = Math.abs(i - mid);
                if (dist < bestDist) {
                    bestDist = dist;
                    splitAt = i;
                }
            }
        }
        if (splitAt > 0 && splitAt < normalized.length() - 1) {
            return normalized.substring(0, splitAt).trim() + "\n" + normalized.substring(splitAt + 1).trim();
        }
        return normalized.substring(0, mid) + "\n" + normalized.substring(mid);
    }
}
