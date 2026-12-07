package kr.cnsu.shortsapi.ai.adapter;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.ClarifyMode;
import kr.cnsu.shortsapi.common.enums.ProposalCode;
import kr.cnsu.shortsapi.common.enums.ScriptMode;
import kr.cnsu.shortsapi.request.dto.ClarifyQuestionDto;
import kr.cnsu.shortsapi.request.dto.ClarifyResponseDto;
import kr.cnsu.shortsapi.request.dto.ProposalSceneDto;
import kr.cnsu.shortsapi.request.dto.ProposalVariantDto;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 기본 로컬 기획 어댑터 (app.ai.mode=stub).
 * - 노션 1·2번 가이드의 5구간 고정 구조(① 전경→② 학교소개→③ 학과소개→④ 학생생활→⑤ 마무리),
 *   공백 제외 초당 4.2자 대사, 화면비율 동적 치환, 과잠 허용·교복 금지, 드론 컷 레퍼런스 분리 규칙을 준수합니다.
 */
@Component("stubScriptPlannerAdapter")
@ConditionalOnProperty(prefix = "app.ai", name = "mode", havingValue = "stub", matchIfMissing = true)
public class StubScriptPlannerAdapter implements ScriptPlannerAdapter {

    private static final int CUT_SEC = 5;

    @Override
    public ClarifyResponseDto buildClarifyQuestions(ClarifyCommand cmd) {
        List<String> facts = cmd.documentFacts() == null ? List.of() : cmd.documentFacts();
        String summary = facts.isEmpty()
                ? cmd.dept() + "의 '" + cmd.title() + "'(" + cmd.durationSec() + "초) 홍보영상 기획을 위한 5가지 보충 질문입니다."
                : "첨부 문서에서 핵심 정보 " + facts.size() + "건을 추출했습니다. 강조할 강점과 연출 방식을 선택해 주세요.";

        List<ClarifyQuestionDto> questions = List.of(
                new ClarifyQuestionDto(
                        "q1",
                        "1. 가장 강조할 핵심 강점은 무엇인가요?",
                        ClarifyMode.MULTI,
                        3,
                        "최대 3개 선택",
                        List.of("등록금 0원 (전액장학금)", "공직·취업 높은 합격률", "최신 실습실·기숙사", "면접 중심 선발")
                ),
                new ClarifyQuestionDto(
                        "q2",
                        "2. 영상 분위기는 어느 쪽이 좋을까요?",
                        ClarifyMode.SINGLE,
                        1,
                        "1개 선택",
                        List.of("신뢰감 있는 공식 안내", "빠르고 경쾌한 숏폼", "따뜻한 캠퍼스 감성")
                ),
                new ClarifyQuestionDto(
                        "q3",
                        "3. 마무리 행동 유도(CTA)는 무엇인가요?",
                        ClarifyMode.SINGLE,
                        1,
                        "1개 선택",
                        List.of("입학처 홈페이지 확인", "수시 원서접수 일정 강조", "입시설명회 신청")
                ),
                new ClarifyQuestionDto(
                        "q4",
                        "4. 인물이 직접 말하는 영상으로 제작할까요?",
                        ClarifyMode.SINGLE,
                        1,
                        "1개 선택",
                        List.of("아니오 · 성우 내레이션 + 자막 중심 (권장)", "예 · 주인공이 직접 말하는 영상")
                ),
                new ClarifyQuestionDto(
                        "q5",
                        "5. 영상 주인공은 어떻게 설정할까요?",
                        ClarifyMode.SINGLE,
                        1,
                        "1개 선택",
                        List.of("AI 자동 추천", "대학생(여)", "대학생(남)", "고3 수험생(여)", "고3 수험생(남)")
                )
        );
        return new ClarifyResponseDto(summary, facts, questions);
    }

    @Override
    public ProposalPlanResult generateProposals(ProposalCommand cmd) {
        int cutCount = cmd.durationSec() == 15 ? 3 : (cmd.durationSec() == 20 ? 4 : 6);
        AspectRatioCode ratio = cmd.aspectRatio() == null ? AspectRatioCode.LANDSCAPE_16_9 : cmd.aspectRatio();
        Map<String, List<String>> qa = cmd.clarifyAnswers() == null ? Map.of() : cmd.clarifyAnswers();

        String q1First = firstNonBlank(qa, "q1");
        String q2First = firstNonBlank(qa, "q2");
        String q3First = firstNonBlank(qa, "q3");
        String q4First = firstNonBlank(qa, "q4");
        String q5First = firstNonBlank(qa, "q5");
        String firstFact = firstNonBlank(cmd.selectedFacts());

        String dept = cmd.dept() == null || cmd.dept().isBlank() ? "충남도립대학교" : cmd.dept().trim();
        String primaryStrength = q1First != null ? q1First
                : (firstFact != null ? truncate(firstFact, 14) : "전액장학금 혜택");
        String ctaLine = (q3First != null && q3First.contains("설명회"))
                ? "지금 입시설명회를 신청해 보세요."
                : (q3First != null && q3First.contains("원서접수"))
                        ? "2027 수시 원서접수, 지금 지원하세요."
                        : "2027 모집요강, 입학처에서 확인하세요.";
        String toneTag = q2First == null ? "" : " (" + q2First + ")";

        boolean isTalking = q4First != null && q4First.startsWith("예");
        String protagonist = q5First == null ? "AI 자동 추천" : q5First;
        boolean isMale = protagonist.contains("남");
        boolean isHighSchool = protagonist.contains("고3");
        String pronoun = isMale ? "He" : "She";
        String voiceProfile = isMale
                ? "young Korean male voice, warm and clear tenor, standard Seoul accent"
                : "young Korean female voice, bright and clear tone, standard Seoul accent";

        String aspectDesc = ratio == AspectRatioCode.PORTRAIT_9_16 ? "vertical 9:16" : "widescreen 16:9";
        String droneSuffix = "Korean university campus, " + aspectDesc
                + ", warm golden-hour sunlight, cinematic, photorealistic, no high school uniforms, "
                + "no text on screen, no letters, no numbers on screens or signs, no logos, no watermark.";
        String characterSuffix = "Korean university campus, " + aspectDesc
                + ", college students in casual clothes or college varsity jackets, no high school uniforms, "
                + "warm golden-hour sunlight, cinematic, photorealistic, same character as the reference image, "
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

        int[] selectedIndices = cutCount == 3
                ? new int[] {0, 2, 5}
                : (cutCount == 4 ? new int[] {0, 1, 2, 5} : new int[] {0, 1, 2, 3, 4, 5});

        List<ProposalVariantDto> variants = List.of(
                buildVariant(cmd.requestId(), ProposalCode.A,
                        manualParts.isEmpty() ? "공식 · 신뢰형" : "입력 대본 반영 · 공식형",
                        "5초 × " + cutCount + "컷 · 명확하고 차분한 안내" + toneTag,
                        blueprints, selectedIndices, manualParts, isTalking, isMale, isHighSchool, pronoun, voiceProfile, cmd.lipsyncMode()),
                buildVariant(cmd.requestId(), ProposalCode.B,
                        "핵심 혜택 · 임팩트",
                        "5초 × " + cutCount + "컷 · 첫 5초 시선 집중" + toneTag,
                        blueprints, selectedIndices, manualParts, isTalking, isMale, isHighSchool, pronoun, voiceProfile, cmd.lipsyncMode()),
                buildVariant(cmd.requestId(), ProposalCode.C,
                        "캠퍼스 감성 · 스토리",
                        "5초 × " + cutCount + "컷 · 따뜻한 대학 일상" + toneTag,
                        blueprints, selectedIndices, manualParts, isTalking, isMale, isHighSchool, pronoun, voiceProfile, cmd.lipsyncMode())
        );

        return new ProposalPlanResult(variants, new BigDecimal("0.01"));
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
            boolean isMale,
            boolean isHighSchool,
            String pronoun,
            String voiceProfile,
            String lipsyncMode
    ) {
        List<ProposalSceneDto> scenes = new ArrayList<>();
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
                if ("tts-lipsync".equalsIgnoreCase(lipsyncMode)) {
                    promptEn = promptEn + " " + pronoun + " is speaking naturally to the camera, mouth moving, face clearly visible, no audio.";
                } else {
                    String persona = isHighSchool
                            ? "Korean high school senior (" + (isMale ? "male" : "female") + ")"
                            : "Korean university student (" + (isMale ? "male" : "female") + ")";
                    promptEn = promptEn + " " + pronoun + " (" + persona + ") says in Korean, friendly tone: \""
                            + narration + "\" / " + voiceProfile
                            + " / clear Korean speech, precise lip sync, one speaker only, no subtitles, no background music, quiet room tone.";
                }
            }
            String range = String.format("00:%02d~00:%02d", i * CUT_SEC, (i + 1) * CUT_SEC);
            scenes.add(new ProposalSceneDto(
                    i + 1, CUT_SEC, range, label, bp.bg(), null, narration, promptEn, null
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

    private static String firstNonBlank(Map<String, List<String>> qa, String key) {
        if (qa == null) {
            return null;
        }
        return firstNonBlank(qa.get(key));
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
