package kr.cnsu.shortsapi.ai.adapter;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.ProposalCode;
import kr.cnsu.shortsapi.common.enums.ScriptMode;
import kr.cnsu.shortsapi.request.dto.ClarifyResponseDto;
import kr.cnsu.shortsapi.request.dto.ProposalSceneDto;
import kr.cnsu.shortsapi.request.dto.ProposalVariantDto;

/**
 * 기본 로컬 프롬프트 코치 · 3안 기획 어댑터 (app.ai.llm.mode=stub).
 * - GPU/외부 API 키 없이도 10개 세부 항목 다중 턴 인터뷰와 Kling 네이티브 음성 규격 3안을 생성합니다.
 */
public class StubScriptPlannerAdapter implements ScriptPlannerAdapter {

    private static final int CUT_SEC = 5;

    @Override
    public ClarifyResponseDto buildClarifyQuestions(ClarifyCommand cmd) {
        Map<String, String> slots = PromptChecklistSupport.inferBaseSlots(cmd);
        return PromptChecklistSupport.buildResponse(cmd, slots, null, null, 5);
    }

    @Override
    public ProposalPlanResult generateProposals(ProposalCommand cmd) {
        int cutCount = Math.max(2, Math.min(6, cmd.durationSec() / 5));
        AspectRatioCode ratio = cmd.aspectRatio() == null ? AspectRatioCode.LANDSCAPE_16_9 : cmd.aspectRatio();
        Map<String, List<String>> qa = cmd.clarifyAnswers() == null ? Map.of() : cmd.clarifyAnswers();

        String strengthAns = firstNonBlank(qa, PromptChecklistSupport.SLOT_KEY_STRENGTHS, "q1");
        String moodAns = firstNonBlank(qa, PromptChecklistSupport.SLOT_LIGHTING_MOOD, "q2");
        String ctaAns = firstNonBlank(qa, PromptChecklistSupport.SLOT_CALL_TO_ACTION, "q3");
        String voiceAns = firstNonBlank(qa, PromptChecklistSupport.SLOT_VOICE_DIALOGUE, "q4");
        String charAns = firstNonBlank(qa, PromptChecklistSupport.SLOT_CHARACTERS_OUTFIT, "q5");
        String cameraAns = firstNonBlank(qa, PromptChecklistSupport.SLOT_CAMERA_WORK);
        String firstFact = firstNonBlank(cmd.selectedFacts());

        String dept = cmd.dept() == null || cmd.dept().isBlank() ? "충남도립대학교" : cmd.dept().trim();
        String primaryStrength = strengthAns != null ? truncate(strengthAns, 18)
                : (firstFact != null ? truncate(firstFact, 14) : "전액장학금 혜택");
        String ctaLine = (ctaAns != null && ctaAns.contains("설명회"))
                ? "지금 입시설명회를 신청해 보세요."
                : (ctaAns != null && ctaAns.contains("원서접수"))
                        ? "2027 수시 원서접수, 지금 지원하세요."
                        : "2027 모집요강, 입학처에서 확인하세요.";
        String toneTag = moodAns == null ? "" : " (" + truncate(moodAns, 16) + ")";

        boolean isTalking = PromptChecklistSupport.isTalkingVoicePreference(voiceAns, charAns, true);
        boolean isTwoPerson = isTalking && PromptChecklistSupport.isTwoPersonDialogue(voiceAns, charAns);
        boolean isTwist = PromptChecklistSupport.isTwistScenario(cmd.title(), cmd.purpose(), cmd.scriptText());
        String protagonist = charAns == null ? "대학생(여)" : charAns;
        boolean isMale = LiveScriptPlannerAdapter.isMaleProtagonist(protagonist);
        boolean isHighSchool = protagonist.contains("고3");
        String pronoun = isMale ? "He" : "She";
        String voiceProfile = isMale
                ? "young Korean male voice, warm and clear tenor, standard Seoul accent"
                : "young Korean female voice, bright and clear tone, standard Seoul accent";
        String secondVoiceProfile = isMale
                ? "young Korean female voice, bright and reassuring tone, standard Seoul accent"
                : "warm Korean male senior voice, friendly and reassuring tenor, standard Seoul accent";

        String outfitDirective = (charAns != null && charAns.contains("실습복"))
                ? "college students wearing authentic department lab or uniform attire, no high school uniforms"
                : "college students in casual clothes or college varsity jackets, no high school uniforms";
        String lightingDirective = (moodAns != null && moodAns.contains("저녁"))
                ? "warm campus evening string lights"
                : (moodAns != null && moodAns.contains("모던"))
                        ? "clean modern bright studio indoor lighting"
                        : "warm golden-hour sunlight";
        String cameraNote = (cameraAns != null && cameraAns.contains("클로즈업"))
                ? "eye-level medium shot and crisp close-up framing, "
                : "";

        String aspectDesc = ratio == AspectRatioCode.PORTRAIT_9_16 ? "vertical 9:16" : "widescreen 16:9";
        String droneSuffix = "Korean university campus, " + aspectDesc + ", " + lightingDirective
                + ", cinematic, photorealistic, no high school uniforms, "
                + "no text on screen, no letters, no numbers on screens or signs, no logos, no watermark.";
        String characterSuffix = "Korean university campus, " + aspectDesc + ", " + cameraNote
                + outfitDirective + ", " + lightingDirective
                + ", cinematic, photorealistic, same character as the reference image, "
                + "no text on screen, no letters, no numbers on screens or signs, no logos, no watermark.";

        List<String> manualParts = cmd.scriptMode() == ScriptMode.MANUAL
                && cmd.scriptText() != null && !cmd.scriptText().isBlank()
                ? splitManualScript(cmd.scriptText().trim(), cutCount)
                : List.of();

        List<CutBlueprint> blueprints = List.of(
                new CutBlueprint(dept + " 드론 오프닝", "핵심 혜택 시선 집중", "칠갑산 아침 캠퍼스", "#1B365D", false,
                        "충남 공립대, " + dept + " 안내입니다.",
                        primaryStrength + ", 지금 시작해요!",
                        "칠갑산 캠퍼스, " + dept + "의 아침.",
                        "Slow ascending aerial drone over a modern Korean university campus at sunrise. " + droneSuffix),
                new CutBlueprint("전액장학금 · 핵심 강점", "전공 강의 · 멘토링", "캠퍼스 산책로 등교", "#264653", true,
                        primaryStrength + ", 학비 걱정 없어요.",
                        "교수님 밀착 멘토링으로 성장해요.",
                        "전액장학금 속에 등교하는 아침.",
                        "Inside a bright Korean university lecture hall, a professor mentors smiling students. " + characterSuffix),
                new CutBlueprint("첨단 실습 환경", "현장 실무 프로젝트", "도서관 · 자기주도 성장", "#1E4337", true,
                        "최신 실습실에서 실무를 키워요.",
                        "현장 장비로 직접 배우는 전공 수업.",
                        "도서관과 실습실에서 쌓는 내일.",
                        "Medium close-up in a high-tech Korean university lab with students collaborating. " + characterSuffix),
                new CutBlueprint("신축 기숙사 · 복지", "취업 · 공직 합격 로드맵", "동기들과 팀 프로젝트", "#2B3A4A", true,
                        "신축 기숙사와 취업 지원도 든든해요.",
                        "높은 공직·취업 합격률에 도전해요!",
                        "동기들과 꿈을 현실로 만드는 시간.",
                        "Smooth tracking shot of Korean university students walking by a clean campus dormitory. " + characterSuffix),
                new CutBlueprint("전공 특화 학생 생활", "생생한 캠퍼스 에너지", "따뜻한 캠퍼스 오후", "#4A3F35", true,
                        "면접 중심 선발로 잠재력을 봅니다.",
                        "성적 너머 나만의 강점으로 도전해요.",
                        "매일 새 가능성을 만나는 캠퍼스.",
                        "Cinematic shot of Korean university students smiling together on a sunlit campus lawn. " + characterSuffix),
                new CutBlueprint("모집 일정 · 지원 엔딩", "원서접수 행동 유도", "캠퍼스 파노라마 엔딩", "#0F3D75", true,
                        ctaLine,
                        truncate(cmd.title(), 12) + ", 지금 지원하세요.",
                        ctaLine,
                        "Korean university student smiles warmly toward the camera as it pulls back over campus. " + characterSuffix)
        );

        int[] selectedIndices = switch (cutCount) {
            case 2 -> new int[] {0, 5};
            case 3 -> new int[] {0, 2, 5};
            case 4 -> new int[] {0, 1, 2, 5};
            case 5 -> new int[] {0, 1, 2, 3, 5};
            default -> new int[] {0, 1, 2, 3, 4, 5};
        };

        List<ProposalVariantDto> variants = List.of(
                buildVariant(cmd.requestId(), ProposalCode.A,
                        manualParts.isEmpty() ? "공식 · 신뢰형" : "입력 대본 반영 · 공식형",
                        "연속 멀티샷(" + cmd.durationSec() + "초 · 5초 구간 " + cutCount + "개) · Kling 네이티브 음성 · 공식 안내" + toneTag,
                        blueprints, selectedIndices, manualParts, isTalking, isTwoPerson, isMale, isHighSchool, pronoun, voiceProfile, secondVoiceProfile, cmd.photos()),
                buildVariant(cmd.requestId(), ProposalCode.B,
                        isTwist ? "반전 스토리 · 드라마형" : "스토리 시나리오 · 드라마형",
                        "연속 멀티샷(" + cmd.durationSec() + "초 · " + (isTwist ? "호기심→반전 전개" : "기승전결 전개")
                                + (isTwoPerson ? " · 2인 대화" : "") + ") · Kling 네이티브 음성 · 캠퍼스 단편 스토리" + toneTag,
                        blueprints, selectedIndices, manualParts, isTalking, isTwoPerson, isMale, isHighSchool, pronoun, voiceProfile, secondVoiceProfile, cmd.photos()),
                buildVariant(cmd.requestId(), ProposalCode.C,
                        "시네마틱 · 미래비전형",
                        "연속 멀티샷(" + cmd.durationSec() + "초 · 5초 구간 " + cutCount + "개) · Kling 네이티브 음성 · 따뜻한 일상" + toneTag,
                        blueprints, selectedIndices, manualParts, isTalking, isTwoPerson, isMale, isHighSchool, pronoun, voiceProfile, secondVoiceProfile, cmd.photos())
        );

        return new ProposalPlanResult(variants, BigDecimal.ZERO.setScale(2));
    }

    @Override
    public List<ProposalSceneDto> reviseProposalScenes(RevisionCommand command) {
        List<ProposalSceneDto> base = command.existingScenes() == null ? List.of() : command.existingScenes();
        if (base.isEmpty() || command.revisionPrompt() == null || command.revisionPrompt().isBlank()) {
            return base;
        }
        String cleanedDir = command.revisionPrompt().replaceAll("[\\r\\n\\u0000-\\u001F\\u007F]+", " ")
                .replace('[', '(').replace(']', ')').trim();
        List<ProposalSceneDto> out = new ArrayList<>(base.size());
        for (ProposalSceneDto sc : base) {
            String basePrompt = (sc.visualPromptEn() == null ? "" : sc.visualPromptEn())
                    .replaceAll("\\s*\\[Revision directive:[^\\]]*\\]", "").trim();
            String updatedPrompt = basePrompt;
            if (sc.sceneNo() > 1) {
                updatedPrompt = basePrompt + " [Revision directive: " + cleanedDir
                        + (command.keepProtagonist() ? "; preserve exact same protagonist face and outfit from v1" : "")
                        + "]";
            }
            out.add(new ProposalSceneDto(
                    sc.sceneNo(), sc.durationSec(), sc.timeRangeLabel(), sc.label(), sc.bg(),
                    sc.imageUrl(), sc.narrationKo(), updatedPrompt, sc.photoId()
            ));
        }
        return out;
    }

    private ProposalVariantDto buildVariant(
            Long requestId,
            ProposalCode code,
            String name,
            String tone,
            List<CutBlueprint> blueprints,
            int[] selectedIndices,
            List<String> manualParts,
            boolean isTalking,
            boolean isTwoPerson,
            boolean isMale,
            boolean isHighSchool,
            String pronoun,
            String voiceProfile,
            String secondVoiceProfile,
            List<PhotoContext> photos
    ) {
        List<ProposalSceneDto> scenes = new ArrayList<>();
        String prevPhotoId = null;
        for (int i = 0; i < selectedIndices.length; i++) {
            CutBlueprint bp = blueprints.get(selectedIndices[i]);
            String label = switch (code) {
                case A -> bp.labelA();
                case B -> bp.labelB();
                case C -> bp.labelC();
            };
            String defaultKo = switch (code) {
                case A -> bp.koA();
                case B -> bp.koB();
                case C -> bp.koC();
            };
            String narration = i < manualParts.size() ? manualParts.get(i) : defaultKo;
            String promptEn = bp.en();
            if (isTalking && bp.hasCharacter() && !narration.isBlank()) {
                String safeNarration = narration.replace("\"", "'").trim();
                if (isTwoPerson) {
                    boolean seniorTurn = ((i + 1) % 2 == 1);
                    String activeSpeaker = seniorTurn ? "Speaker B (friendly university senior)" : "Speaker A (curious prospective student)";
                    String activeVoice = seniorTurn ? secondVoiceProfile : voiceProfile;
                    promptEn = promptEn + " Two Korean university students in natural conversation; " + activeSpeaker
                            + " says in Korean: \"" + safeNarration + "\" / " + activeVoice
                            + " / when one person is speaking, the other remains silent and listens attentively, precise lip sync, no subtitles, no background music, quiet room tone.";
                } else {
                    String persona = isHighSchool
                            ? "Korean high school senior (" + (isMale ? "male" : "female") + ")"
                            : "Korean university student (" + (isMale ? "male" : "female") + ")";
                    promptEn = promptEn + " " + pronoun + " (" + persona + ") says in Korean, friendly tone: \""
                            + safeNarration + "\" / " + voiceProfile
                            + " / clear Korean speech, precise lip sync, one speaker only, no subtitles, no background music, quiet room tone.";
                }
            }
            String range = String.format("00:%02d~00:%02d", i * CUT_SEC, (i + 1) * CUT_SEC);
            String matchedPhotoId = PromptChecklistSupport.resolveBestPhotoIdForCut(
                    i + 1, selectedIndices.length, label, narration, promptEn, null, prevPhotoId, photos);
            prevPhotoId = matchedPhotoId;
            String matchedImgUrl = null;
            String matchedTag = null;
            if (matchedPhotoId != null && photos != null) {
                for (PhotoContext p : photos) {
                    if (matchedPhotoId.equals(p.id())) {
                        matchedImgUrl = p.imageUrl();
                        matchedTag = p.sceneTag();
                        break;
                    }
                }
            }
            if ("CLASSROOM_LAB".equalsIgnoreCase(matchedTag)) {
                promptEn = promptEn.replaceAll("[.\\s]+$", "")
                        + ", smooth slow camera push-in zoom toward the active student in medium close-up, shallow depth of field.";
            }
            scenes.add(new ProposalSceneDto(
                    i + 1, CUT_SEC, range, label, bp.bg(), matchedImgUrl, narration, promptEn, matchedPhotoId
            ));
        }
        String scopedId = "req-" + requestId + "-prop-" + code.name().toLowerCase();
        return new ProposalVariantDto(scopedId, code, name, tone, scenes);
    }

    private static List<String> splitManualScript(String text, int count) {
        String[] words = text.split("\\s+");
        if (words.length <= count) {
            return List.of(words);
        }
        List<String> parts = new ArrayList<>();
        int cursor = 0;
        for (int i = 0; i < count && cursor < words.length; i++) {
            int remWords = words.length - cursor;
            int remSlots = count - i;
            int take = (int) Math.ceil((double) remWords / remSlots);
            StringBuilder sb = new StringBuilder();
            for (int j = 0; j < take && cursor < words.length; j++, cursor++) {
                if (!sb.isEmpty()) {
                    sb.append(' ');
                }
                sb.append(words[cursor]);
            }
            parts.add(sb.toString());
        }
        return parts;
    }

    private static String firstNonBlank(Map<String, List<String>> qa, String... keys) {
        if (qa == null) {
            return null;
        }
        for (String key : keys) {
            String v = firstNonBlank(qa.get(key));
            if (v != null) {
                return v;
            }
        }
        return null;
    }

    private static String firstNonBlank(List<String> values) {
        if (values == null) {
            return null;
        }
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    private record CutBlueprint(
            String labelA, String labelB, String labelC,
            String bg, boolean hasCharacter,
            String koA, String koB, String koC,
            String en
    ) {}
}
