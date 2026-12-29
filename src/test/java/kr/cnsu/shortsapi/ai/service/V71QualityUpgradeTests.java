package kr.cnsu.shortsapi.ai.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.ai.adapter.SupertonicTtsAdapter;
import kr.cnsu.shortsapi.ai.adapter.TtsSynthesizerAdapter;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.common.enums.TvcfTemplateCode;
import kr.cnsu.shortsapi.request.dto.SubtitleCueDto;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * v7.1 방송 TVCF 품질 6대 핵심 업그레이드 단위 검증 테스트 ($0):
 * 1) 시각 컷 경계 기반 보이스오버 윈도우 잠금
 * 2) 한국어 구두점·고아 수식어·고유어구 보존 자막 줄바꿈
 * 3) 학과명 오매칭 제거 + 컷별 맥락 헤드라인 + 전역 중복 차단
 * 4) 2.5초 엔딩카드 1줄 완독형 핵심 팩트 축약
 * 5) 44.1kHz 리얼 스테레오 방송급 프로시저럴 BGM 합성
 * 6) RVM 매트 부재 시 front_side 자동 배치 & behind 레이어 생략 판정
 */
class V71QualityUpgradeTests {

    @Test
    @DisplayName("v7.1 한국어 자막 줄바꿈: 구두점 우선 · '한 / 번에'·'2027 / 수시' 어색한 분절 차단")
    void semanticKoreanSubtitleWrappingAvoidsOrphansAndTightPairs() {
        List<String> lineBarista = SubtitleAssGeneratorService.wrapKoreanLines(
                "바리스타부터 베이커리까지, 디테일이 다른 실전 노하우를 한 번에!", 22);
        assertThat(lineBarista).hasSize(2);
        assertThat(lineBarista.get(0)).doesNotEndWith(" 한");
        assertThat(lineBarista.get(1)).contains("한 번에!");

        List<String> lineAdmission = SubtitleAssGeneratorService.wrapKoreanLines(
                "전액장학금으로 등록금 0원, 2027 수시 호텔조리제빵학과에서 시작하세요!", 22);
        assertThat(lineAdmission).hasSize(2);
        assertThat(lineAdmission.get(0)).doesNotEndWith("2027");
        assertThat(String.join("\n", lineAdmission)).contains("2027 수시");
        assertThat(String.join("\n", lineAdmission)).contains("등록금 0원");

        List<String> lineChef = SubtitleAssGeneratorService.wrapKoreanLines(
                "화려한 불꽃 위로 피어나는 나만의 요리, 진짜 프로 셰프가 되는 순간!", 22);
        assertThat(lineChef).containsExactly(
                "화려한 불꽃 위로 피어나는 나만의 요리,",
                "진짜 프로 셰프가 되는 순간!");
    }

    @Test
    @DisplayName("v7.1 컷별 맥락 헤드라인: 학과명('호텔조리제빵학과') 때문에 야외 컷에 '호텔급 키친' 오배정 차단 + 전역 중복 제거")
    void contextualHeadlinesDoNotMisclassifyOutdoorAdmissionCut() {
        assertThat(TvcfMotionOrchestratorService.extractTvcfAdHeadline(
                "화려한 불꽃 위로 피어나는 나만의 요리, 진짜 프로 셰프가 되는 순간!", "1컷", "호텔조리제빵학과", 0))
                .isEqualTo("셰프 실전 수업");
        assertThat(TvcfMotionOrchestratorService.extractTvcfAdHeadline(
                "호텔급 실무 키친에서, 세계 무대를 향한 감각을 날카롭게 다듬습니다.", "2컷", "호텔조리제빵학과", 1))
                .isEqualTo("호텔급 키친");
        assertThat(TvcfMotionOrchestratorService.extractTvcfAdHeadline(
                "바리스타부터 베이커리까지, 디테일이 다른 실전 노하우를 한 번에!", "3컷", "호텔조리제빵학과", 2))
                .isEqualTo("바리스타·베이커리");
        assertThat(TvcfMotionOrchestratorService.extractTvcfAdHeadline(
                "전액장학금으로 등록금 0원, 2027 수시 호텔조리제빵학과에서 시작하세요!", "4컷", "호텔조리제빵학과", 3))
                .isEqualTo("등록금 0원");
        assertThat(TvcfMotionOrchestratorService.extractTvcfAdHeadline(
                "등록금 0원 전액장학금! 2027 수시, 충남도립대 소방안전관리학과!", "4컷", "소방안전관리학과", 3))
                .isEqualTo("등록금 0원");
    }

    @Test
    @DisplayName("v7.1 엔딩카드 2.5초 1줄 완독 축약 + badge/cta 별칭 오버라이드 호환")
    void endingCardCondensesVerboseFactsToCrispBroadcastTagline() {
        FfmpegVideoComposerService.EndingCardSpec spec = FfmpegVideoComposerService.EndingCardSpec.forDepartment(
                "호텔조리제빵학과",
                List.of(
                        "전국 최초 신입생 전액장학금(등록금 0원) 지급 · 생활비 부담 최소화",
                        "호텔급 최신 양식·한식·제과제빵·바리스타 실습실 100% 실무 중심 교육",
                        "국가기술자격증 다수 취득 및 특급호텔·외식기업 취업 연계"
                ),
                "2026-12-31");
        assertThat(spec.subline().length()).isLessThanOrEqualTo(42);
        assertThat(spec.subline()).contains("전액장학금").contains("실무 실습");

        FfmpegVideoComposerService.EndingCardSpec overridden = spec.withOverrides(Map.of(
                "badge", "충남도립대학교 공식 홍보",
                "cta", "2027 수시 · ipsi.cnsu.ac.kr"
        ));
        assertThat(overridden.badgeLine()).isEqualTo("충남도립대학교 공식 홍보");
        assertThat(overridden.ctaLine()).isEqualTo("2027 수시 · ipsi.cnsu.ac.kr");
    }

    @Test
    @DisplayName("v7.1 시각 컷 경계 기반 보이스오버 윈도우 잠금 계산 정확성")
    void visualCutWindowsLockEveryNarrationToExactVisualBoundaries() {
        List<TtsSynthesizerAdapter.CutNarration> base = List.of(
                new TtsSynthesizerAdapter.CutNarration(1, "컷 1 대사", 5.0),
                new TtsSynthesizerAdapter.CutNarration(2, "컷 2 대사", 5.0),
                new TtsSynthesizerAdapter.CutNarration(3, "컷 3 대사", 5.0),
                new TtsSynthesizerAdapter.CutNarration(4, "컷 4 대사", 5.0)
        );
        List<TtsSynthesizerAdapter.CutNarration> locked =
                SupertonicTtsAdapter.applyVisualCutWindows(base, List.of(3.08, 8.04, 14.08), 20.10);

        assertThat(locked).hasSize(4);
        assertThat(locked.get(0).windowStartSec()).isEqualTo(0.0);
        assertThat(locked.get(0).windowEndSec()).isEqualTo(3.08);
        assertThat(locked.get(1).windowStartSec()).isEqualTo(3.08);
        assertThat(locked.get(1).windowEndSec()).isEqualTo(8.04);
        assertThat(locked.get(2).windowStartSec()).isEqualTo(8.04);
        assertThat(locked.get(2).windowEndSec()).isEqualTo(14.08);
        assertThat(locked.get(3).windowStartSec()).isEqualTo(14.08);
        assertThat(locked.get(3).windowEndSec()).isEqualTo(20.10);
    }

    @Test
    @DisplayName("v7.1 44.1kHz 리얼 스테레오 방송급 프로시저럴 BGM 합성 검증 (L/R 독립 스테레오 폭)")
    void upgradedProceduralBgmProduces44100HzTrueStereoWav() {
        for (BgmPresetCode preset : List.of(
                BgmPresetCode.CAMPUS_BRIGHT, BgmPresetCode.ACOUSTIC_CALM, BgmPresetCode.TRENDY_BEAT)) {
            byte[] wav = BgmAssetResolver.synthesizeAmbientLoopWav(preset, 1);
            assertThat(wav.length).isGreaterThan(1_000_000);
            ByteBuffer bb = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);
            assertThat(bb.getShort(22)).isEqualTo((short) 2);   // stereo
            assertThat(bb.getInt(24)).isEqualTo(44100);          // 44.1kHz
            // L/R 채널이 완전 복제 모노가 아닌 리얼 스테레오 차이를 갖는지 확인
            int diffs = 0;
            for (int off = 44 + 44100 * 4; off < 44 + 44100 * 4 + 4000; off += 4) {
                short l = bb.getShort(off);
                short r = bb.getShort(off + 2);
                if (l != r) diffs++;
            }
            assertThat(diffs).isGreaterThan(100);
        }
    }

    @Test
    @DisplayName("v7.1 RVM 매트 부재 시 모든 front_side 비트는 빈 behind 레이어를 자동 생략")
    void allFrontSideBeatsTriggerBehindLayerFastPath() {
        Map<String, Object> spec = Map.of(
                "beats", List.of(
                        Map.of("headline", "셰프 실전 수업", "placement", "front_side"),
                        Map.of("headline", "등록금 0원", "placement", "front_side")
                )
        );
        assertThat(TvcfMotionOrchestratorService.hasAnyBehindLayerContent(TvcfTemplateCode.STUDIO_FRAME, spec)).isFalse();
        assertThat(TvcfMotionOrchestratorService.hasAnyBehindLayerContent(TvcfTemplateCode.NEON_POP, spec)).isFalse();
        assertThat(SubtitleCueDto.class).isNotNull();
    }

    @Test
    @DisplayName("v7.2 실사 학교 사진 100% 바인딩 안전장치: photoId가 전부 null이어도 첨부된 학교 사진을 컷 성격에 맞춰 자동 연결")
    void autoBindsAttachedCnsuPhotosWhenScenePhotoIdsAreNull() {
        List<kr.cnsu.shortsapi.request.dto.ProposalSceneDto> scenes = List.of(
                new kr.cnsu.shortsapi.request.dto.ProposalSceneDto(1, 5, "00:00~00:05", "소방 실습 훅", "#B91C1C", null, "내일을 지키는 일", "Fire lab valve inspection", null),
                new kr.cnsu.shortsapi.request.dto.ProposalSceneDto(2, 5, "00:05~00:10", "교수님 지도", "#991B1B", null, "실전 멘토링", "Professor pointing at pressure gauge", null),
                new kr.cnsu.shortsapi.request.dto.ProposalSceneDto(3, 5, "00:10~00:15", "캠퍼스 드론 피날레", "#0F2744", null, "등록금 0원 충남도립대", "Aerial drone pullback over campus", null)
        );
        Map<String, kr.cnsu.shortsapi.ai.worker.PipelineJobWorker.RequestPhotoRef> photoRefs = new java.util.LinkedHashMap<>();
        photoRefs.put("ph-lab-1", new kr.cnsu.shortsapi.ai.worker.PipelineJobWorker.RequestPhotoRef("ph-lab-1", "campus/fire-1.jpg", "CLASSROOM_LAB", "소방 밸브"));
        photoRefs.put("ph-lab-2", new kr.cnsu.shortsapi.ai.worker.PipelineJobWorker.RequestPhotoRef("ph-lab-2", "campus/fire-2.jpg", "CLASSROOM_LAB", "압력계 지도"));
        photoRefs.put("ph-drone", new kr.cnsu.shortsapi.ai.worker.PipelineJobWorker.RequestPhotoRef("ph-drone", "campus/drone.jpg", "CAMPUS_EXTERIOR", "충남도립대 전경"));

        List<kr.cnsu.shortsapi.ai.adapter.VideoGeneratorAdapter.MultiShotRefImage> refImages = new java.util.ArrayList<>();
        Map<String, String> keyToRef = new java.util.LinkedHashMap<>();
        Map<Integer, String> sceneRefMap = new java.util.LinkedHashMap<>();

        kr.cnsu.shortsapi.ai.worker.PipelineJobWorker.bindSegmentReferencePhotos(
                scenes, photoRefs, refImages, keyToRef, sceneRefMap);

        assertThat(refImages).hasSize(3);
        assertThat(sceneRefMap).containsKeys(1, 2, 3);
        // 3컷(드론 피날레)은 반드시 CAMPUS_EXTERIOR 사진에 매핑되어야 함!
        String scene3RefId = sceneRefMap.get(3);
        assertThat(refImages.stream().filter(r -> r.refId().equals(scene3RefId)).findFirst().orElseThrow().storageKey())
                .isEqualTo("campus/drone.jpg");
    }

    @Test
    @DisplayName("v7.2 스토리 강화 한국어 문장 어미 잘림 방지: 25~32자 완결 문장을 '걱정했!'처럼 훼손하지 않고 보존")
    void clampKoreanNarrationPreservesNaturalCompleteSentenceUpTo32NonSpaceChars() {
        String natural = "알바 때문에 꿈 포기할까 봐 걱정했죠? 등록금 0원이에요!";
        assertThat(kr.cnsu.shortsapi.ai.adapter.LiveScriptPlannerAdapter.clampKoreanNarration(natural, 24))
                .isEqualTo(natural);
    }

    @Test
    @DisplayName("v7.2.2 방안 B 2차 수정 시 메타 지문('실제 소방관의 목소리로, \"...')과 미완성 따옴표를 깔끔히 제거")
    void stripSpeakerRolePrefixRemovesVoiceDirectionMetaPrefixAndStrayQuote() {
        String raw = "실제 소방관의 목소리로, \"당신의 열정이 안전한 내일을 만듭니다!";
        assertThat(kr.cnsu.shortsapi.ai.adapter.LiveScriptPlannerAdapter.stripSpeakerRolePrefix(raw))
                .isEqualTo("당신의 열정이 안전한 내일을 만듭니다!");
    }

    @Test
    @DisplayName("v7.3 반말 혼용('시작할까?'/'쌓아보자!') 및 말줄임표('전산직 공무원...') 자동 존댓말·완결 교정")
    void clampKoreanNarrationUnifiesPoliteToneAndRemovesTrailingEllipsis() {
        assertThat(kr.cnsu.shortsapi.ai.adapter.LiveScriptPlannerAdapter.clampKoreanNarration(
                "칠갑산 아래 캠퍼스, 어디서 시작할까?", 24)).isEqualTo("칠갑산 아래 캠퍼스, 어디서 시작할까요?");
        assertThat(kr.cnsu.shortsapi.ai.adapter.LiveScriptPlannerAdapter.clampKoreanNarration(
                "첫 학기부터 3D 게임 실전 경험 쌓아보자!", 24)).isEqualTo("첫 학기부터 3D 게임 실전 경험 쌓아봐요!");
        assertThat(kr.cnsu.shortsapi.ai.adapter.LiveScriptPlannerAdapter.clampKoreanNarration(
                "게임·AI 개발자, IT 대기업, 전산직 공무원...", 24)).isEqualTo("게임·AI 개발자, IT 대기업, 전산직 공무원!");
        assertThat(kr.cnsu.shortsapi.ai.adapter.LiveScriptPlannerAdapter.clampKoreanNarration(
                "뜨거운 선택이 필요해?", 24)).isEqualTo("뜨거운 선택이 필요해요?");
    }

    @Test
    @DisplayName("v7.5 기숙사 컷 실사 강제 매칭: LLM이 기숙사 컷에 실습실 사진을 잘못 고르더라도 공식 기숙사(FACILITY) 사진으로 교정")
    void dormitoryCutAlwaysOverridesLabMismatchToRealDormitoryPhoto() {
        List<kr.cnsu.shortsapi.ai.adapter.ScriptPlannerAdapter.PhotoContext> photos = List.of(
                new kr.cnsu.shortsapi.ai.adapter.ScriptPlannerAdapter.PhotoContext(
                        "ph-lab-1", "컴퓨터공학과 게임실습실.jpg", "CLASSROOM_LAB", "3D 게임 실습실", "/api/v1/campus-photos/cs1/image"),
                new kr.cnsu.shortsapi.ai.adapter.ScriptPlannerAdapter.PhotoContext(
                        "ph-lab-2", "컴퓨터공학과 IoT실습실.jpg", "CLASSROOM_LAB", "IoT 실습실", "/api/v1/campus-photos/cs2/image"),
                new kr.cnsu.shortsapi.ai.adapter.ScriptPlannerAdapter.PhotoContext(
                        "ph-aerial", "충남도립대 캠퍼스 항공 전경.jpg", "CAMPUS_AERIAL", "여름 본관 전경", "/api/v1/campus-photos/air1/image"),
                new kr.cnsu.shortsapi.ai.adapter.ScriptPlannerAdapter.PhotoContext(
                        "ph-dorm", "신축 학생생활관 열정관 외관.jpg", "FACILITY", "신축 기숙사 열정관", "/api/v1/campus-photos/cnsu-dorm-passion-1/image")
        );

        String resolved = kr.cnsu.shortsapi.ai.adapter.PromptChecklistSupport.resolveBestPhotoIdForCut(
                5, 6, "신축 기숙사", "신축 기숙사에서 편안한 생활을 즐겨요!",
                "Bright modern university dormitory exterior with smiling Korean student",
                "ph-lab-1", "ph-lab-2", photos, "A");
        assertThat(resolved).isEqualTo("ph-dorm");

        // PipelineJobWorker 2차 패스에서도 photoId=null인 기숙사 컷은 FACILITY 사진에 자동 바인딩
        List<kr.cnsu.shortsapi.request.dto.ProposalSceneDto> scenes = List.of(
                new kr.cnsu.shortsapi.request.dto.ProposalSceneDto(5, 5, "00:20~00:25", "신축 기숙사", "#0F2744", null,
                        "신축 기숙사에서 편안한 생활을 즐겨요!", "University dormitory exterior", null)
        );
        Map<String, kr.cnsu.shortsapi.ai.worker.PipelineJobWorker.RequestPhotoRef> refs = new java.util.LinkedHashMap<>();
        refs.put("ph-lab-1", new kr.cnsu.shortsapi.ai.worker.PipelineJobWorker.RequestPhotoRef("ph-lab-1", "campus/lab1.jpg", "CLASSROOM_LAB", "실습실"));
        refs.put("ph-dorm", new kr.cnsu.shortsapi.ai.worker.PipelineJobWorker.RequestPhotoRef("ph-dorm", "campus/dorm.jpg", "FACILITY", "열정관 기숙사"));

        List<kr.cnsu.shortsapi.ai.adapter.VideoGeneratorAdapter.MultiShotRefImage> refImages = new java.util.ArrayList<>();
        Map<String, String> keyToRef = new java.util.LinkedHashMap<>();
        Map<Integer, String> sceneRefMap = new java.util.LinkedHashMap<>();
        kr.cnsu.shortsapi.ai.worker.PipelineJobWorker.bindSegmentReferencePhotos(scenes, refs, refImages, keyToRef, sceneRefMap);

        assertThat(sceneRefMap).containsKey(5);
        String refId = sceneRefMap.get(5);
        assertThat(refImages.stream().filter(r -> r.refId().equals(refId)).findFirst().orElseThrow().storageKey())
                .isEqualTo("campus/dorm.jpg");
    }
}
