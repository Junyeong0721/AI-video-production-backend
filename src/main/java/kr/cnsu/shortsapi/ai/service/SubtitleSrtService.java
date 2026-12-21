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
 * STEP 4: 자막 타임코드 정렬 및 UTF-8 SRT 파일 생성기 (WBS B5).
 * - 컷별 대본을 00:00:00,000 --> 00:00:05,000 표준 SRT 형식으로 직렬화하고,
 *   모바일 쇼츠 가독성을 위해 20자 초과 문장을 2줄로 균등 줄바꿈합니다.
 */
@Service
public class SubtitleSrtService {

    private static final int MAX_LINE_CHARS = 20;

    public List<SubtitleCueDto> buildCuesFromScenes(List<ProposalSceneDto> scenes, int totalDurationSec) {
        return buildCuesFromScenes(scenes, totalDurationSec, false);
    }

    /**
     * 컷별 대본을 자막 큐 목록으로 변환합니다.
     * - 2인 대화 시나리오(또는 영문 프롬프트에 Speaker A/B 표기)일 때는 V8 speaker 필드를 자동 부여합니다.
     *   (1컷 캠퍼스 전경 오프닝은 안내 내레이션으로 두어 speaker=null 유지)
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

    static String resolveSceneSpeaker(ProposalSceneDto sc, int sceneNo, boolean twoPersonDialogue) {
        String prompt = sc == null || sc.visualPromptEn() == null
                ? "" : sc.visualPromptEn().toLowerCase(java.util.Locale.ROOT);
        if (prompt.contains("speaker b") || prompt.contains("university senior")) {
            return "선배";
        }
        if (prompt.contains("speaker a") || prompt.contains("curious student protagonist")) {
            return "수험생";
        }
        if (!twoPersonDialogue) {
            return null;
        }
        if (sceneNo <= 1) {
            return null;
        }
        return (sceneNo % 2 == 1) ? "선배" : "수험생";
    }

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

    public Path writeSrtFile(Path target, List<SubtitleCueDto> cues) throws IOException {
        Files.createDirectories(target.getParent());
        Files.writeString(target, renderSrt(cues), StandardCharsets.UTF_8);
        return target;
    }

    static String formatSrtTimestamp(int totalSeconds) {
        return formatSrtTimestamp((double) totalSeconds);
    }

    static String formatSrtTimestamp(double totalSeconds) {
        double clamped = Math.max(0.0, Math.min(totalSeconds, 359_999.999));
        long totalMillis = Math.round(clamped * 1000.0);
        long hours = totalMillis / 3_600_000L;
        long minutes = (totalMillis % 3_600_000L) / 60_000L;
        long seconds = (totalMillis % 60_000L) / 1000L;
        long millis = totalMillis % 1000L;
        return String.format("%02d:%02d:%02d,%03d", hours, minutes, seconds, millis);
    }

    static String wrapTwoLines(String text) {
        // libass/SRT 오버라이드 태그({...}, <...>, \) 제거로 자막 렌더링 인젝션 차단
        String sanitized = text
                .replaceAll("\\{[^}]*\\}", "")
                .replaceAll("<[^>]*>", "")
                .replace("\\", "");
        String normalized = sanitized.replaceAll("\\s+", " ").trim();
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
