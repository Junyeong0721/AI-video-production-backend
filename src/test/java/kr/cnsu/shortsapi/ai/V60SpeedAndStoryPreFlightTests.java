package kr.cnsu.shortsapi.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.support.ApiTestSupport;
import kr.cnsu.shortsapi.ai.adapter.LiveScriptPlannerAdapter;
import kr.cnsu.shortsapi.ai.adapter.LiveVideoGeneratorAdapter;
import kr.cnsu.shortsapi.ai.adapter.PromptChecklistSupport;
import kr.cnsu.shortsapi.ai.adapter.ScriptPlannerAdapter;
import kr.cnsu.shortsapi.ai.service.BgmAssetResolver;
import kr.cnsu.shortsapi.ai.service.FfmpegVideoComposerService;
import kr.cnsu.shortsapi.ai.service.TvcfMotionOrchestratorService;
import kr.cnsu.shortsapi.ai.service.VisualFrameQaService;
import kr.cnsu.shortsapi.common.enums.AspectRatioCode;
import kr.cnsu.shortsapi.common.enums.BgmPresetCode;
import kr.cnsu.shortsapi.common.enums.SubtitleStyleCode;
import kr.cnsu.shortsapi.common.enums.TvcfTemplateCode;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.request.dto.ProposalSceneDto;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;

/**
 * v6.0 $0 리마스터 초고속화 · 의상 일관성 락 · 스토리 DNA · 결제 전 $0 Pre-Flight AI 심사 & 1클릭 스토리 강화 종합 테스트.
 */
class V60SpeedAndStoryPreFlightTests extends ApiTestSupport {

    @Autowired
    private FfmpegVideoComposerService composerService;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void skipsEmptyBehindLayerWhenAllBeatsAreFrontSide() {
        Map<String, Object> allFrontSpec = Map.of(
                "beats", List.of(
                        Map.of("headline", "스물둘 첫 출근?", "placement", "front_side"),
                        Map.of("headline", "공직자 1,200명+", "placement", "front_side")
                )
        );
        assertThat(TvcfMotionOrchestratorService.hasAnyBehindLayerContent(TvcfTemplateCode.STUDIO_FRAME, allFrontSpec))
                .isFalse();
        assertThat(TvcfMotionOrchestratorService.hasAnyBehindLayerContent(TvcfTemplateCode.NEON_POP, allFrontSpec))
                .isFalse();

        Map<String, Object> mixedSpec = Map.of(
                "beats", List.of(
                        Map.of("headline", "등록금 0원", "placement", "behind_top"),
                        Map.of("headline", "공직자 1,200명+", "placement", "front_side")
                )
        );
        assertThat(TvcfMotionOrchestratorService.hasAnyBehindLayerContent(TvcfTemplateCode.STUDIO_FRAME, mixedSpec))
                .isTrue();
        assertThat(TvcfMotionOrchestratorService.hasAnyBehindLayerContent(TvcfTemplateCode.RELAY_GAME, allFrontSpec))
                .isFalse();
    }

    @Test
    void detectsProresMovVsWebmMagicBytesAndCachesVisualCuts() {
        byte[] webmMagic = new byte[] { 0x1A, 0x45, (byte) 0xDF, (byte) 0xA3, 0x01, 0x00, 0x00, 0x00 };
        byte[] vp8WebmMagic = new byte[] { 0x1A, 0x45, (byte) 0xDF, (byte) 0xA3, 'V', '_', 'V', 'P', '8', 0x00 };
        byte[] movMagic = new byte[] { 0x00, 0x00, 0x00, 0x14, 'f', 't', 'y', 'p', 'q', 't', ' ', ' ' };
        assertThat(TvcfMotionOrchestratorService.detectOverlayExtension(webmMagic)).isEqualTo(".webm");
        assertThat(TvcfMotionOrchestratorService.detectOverlayExtension(vp8WebmMagic)).isEqualTo(".vp8.webm");
        assertThat(TvcfMotionOrchestratorService.detectOverlayExtension(movMagic)).isEqualTo(".mov");

        Map<String, Object> spec = Map.of(
                "visualCutsRawKey", "videos/abc-raw.mp4",
                "visualCuts", List.of(4.8, 9.9, 14.7)
        );
        assertThat(TvcfMotionOrchestratorService.extractCachedVisualCuts(spec, "videos/abc-raw.mp4"))
                .containsExactly(4.8, 9.9, 14.7);
        assertThat(TvcfMotionOrchestratorService.extractCachedVisualCuts(spec, "videos/other-raw.mp4"))
                .isNull();
    }

    @Test
    void singlePassTvcfWithEndingCardUsesFastPresetAndSingleConcat() throws Exception {
        Path raw = Files.createTempFile("v60-raw-", ".mp4");
        Path frontMov = Files.createTempFile("v60-front-", ".mov");
        Path endingMp4 = Files.createTempFile("v60-ending-", ".mp4");
        Path outMp4 = Files.createTempFile("v60-out-", ".mp4");
        try {
            Files.write(raw, new byte[512]);
            Files.write(frontMov, new byte[512]);
            Files.write(endingMp4, new byte[512]);

            List<String> cmd = composerService.buildTvcfLayerCompositeCommand(
                    raw, null, null, frontMov, null, SubtitleStyleCode.CINEMA_WHITE,
                    null, List.of(), null, null, false, null,
                    endingMp4, null, false, 1920, 1080, outMp4);
            String joined = String.join(" ", cmd);
            assertThat(joined).contains("-preset fast");
            assertThat(joined).doesNotContain("-preset slow");
            assertThat(joined).doesNotContain("libvpx-vp9");
            assertThat(joined).contains("concat=n=2:v=1:a=0[vout]");
            assertThat(joined).contains("concat=n=2:v=0:a=1[aout]");
        } finally {
            Files.deleteIfExists(raw);
            Files.deleteIfExists(frontMov);
            Files.deleteIfExists(endingMp4);
            Files.deleteIfExists(outMp4);
        }
    }

    @Test
    void bgmSeedIsVersionIndependentSoMultiFormatSharesIdenticalTrack() {
        var reqV1 = new BgmAssetResolver.BgmCompositionRequest(
                41L, 1, BgmPresetCode.CAMPUS_BRIGHT, "자치행정학과 홍보", "자치행정학과", "공직 진출", 20, List.of("대사1"));
        var reqV2 = new BgmAssetResolver.BgmCompositionRequest(
                41L, 2, BgmPresetCode.CAMPUS_BRIGHT, "자치행정학과 홍보", "자치행정학과", "공직 진출", 20, List.of("대사1"));
        String p1 = BgmAssetResolver.composeMusicPrompt(reqV1);
        String p2 = BgmAssetResolver.composeMusicPrompt(reqV2);
        assertThat(BgmAssetResolver.computeDeterministicSeed(reqV1, p1))
                .isEqualTo(BgmAssetResolver.computeDeterministicSeed(reqV2, p2));
    }

    @Test
    void preservesAllFourDnaStoryBeatsAndDoesNotForceAerialOnProposalBOpeningHook() {
        List<String> dna4Beats = List.of(
                "[0~3초 훅] 스물둘, 내 첫 출근은 충남도청이었다!",
                "[3~9초 몰입 액션] 도내 공무원 특채 연계",
                "[9~15초 숫자 반전] 등록금 0원·공직자 1,200명+",
                "[15~20초 엔딩] 2027 수시 자치행정학과"
        );
        String block = LiveScriptPlannerAdapter.buildCutKeyPointBlock(dna4Beats, 4);
        assertThat(block).contains("1컷:").contains("스물둘").contains("3컷:").contains("등록금 0원").contains("4컷:").contains("2027 수시");

        var photos = List.of(
                new ScriptPlannerAdapter.PhotoContext("ph-aerial", "봄 캠퍼스 항공.jpg", "CAMPUS_AERIAL", "충남도립대 항공", "/a.jpg"),
                new ScriptPlannerAdapter.PhotoContext("ph-lab", "자치행정 세미나실.jpg", "CLASSROOM_LAB", "자치행정학과 세미나 수업", "/b.jpg")
        );
        // Proposal A (NARRATOR 항공 오프닝) -> 항공샷 유지
        String aCut1 = PromptChecklistSupport.resolveBestPhotoIdForCut(
                1, 4, "캠퍼스 드론 훅", "충남도립대 등록금 0원!", "Aerial drone shot over red-brick campus",
                null, null, photos, "NARRATOR");
        assertThat(aCut1).isEqualTo("ph-aerial");

        // Proposal B (speaker="A" 0초 공감 클로즈업 훅) -> 항공샷 강제 금지, 학과 실사 우선!
        String bCut1 = PromptChecklistSupport.resolveBestPhotoIdForCut(
                1, 4, "고민 공감 훅", "스물둘, 내 첫 출근이 충남도청이라면?", "Intimate 85mm close-up in sunlit study room",
                null, null, photos, "A");
        assertThat(bCut1).isEqualTo("ph-lab");
    }

    @Test
    void continuousPromptLocksProtagonistWardrobeAndIgnoresClassroomBystanderClothes() {
        List<ProposalSceneDto> adminScenes = List.of(
                new ProposalSceneDto(1, 5, "00:00~00:05", "공감 훅", "#1B365D", null,
                        "스물둘, 첫 출근이 충남도청이라면?",
                        "85mm close-up of a young Korean female university student wearing a clean unbranded cream knit cardigan over a white tee",
                        "ph-1", "A", null),
                new ProposalSceneDto(2, 5, "00:05~00:10", "세미나 몰입", "#254E85", null,
                        "1200명 공직 선배의 노하우를 바로 배워요!",
                        "Side-angle tracking shot in seminar room, absorbed in notes without looking at the camera",
                        "ph-2", "NARRATOR", null)
        );
        assertThat(LiveScriptPlannerAdapter.isTechMonitorDepartment("자치행정학과", "세미나실 수업", "세미나 몰입")).isFalse();
        assertThat(LiveScriptPlannerAdapter.isTechMonitorDepartment("컴퓨터공학과", "3D 게임 실습실", "코딩 실습")).isTrue();
        assertThat(LiveVideoGeneratorAdapter.isTechMonitorLabContext("자치행정학과 세미나실 수업", adminScenes)).isFalse();
        assertThat(LiveVideoGeneratorAdapter.resolveLockedProtagonistWardrobe(adminScenes))
                .containsIgnoringCase("cream knit cardigan");

        var cmd = new kr.cnsu.shortsapi.ai.adapter.VideoGeneratorAdapter.ContinuousGenerationCommand(
                41L, 1, 1, 10,
                kr.cnsu.shortsapi.common.enums.VideoResolution.P720,
                AspectRatioCode.LANDSCAPE_16_9,
                adminScenes,
                List.of(),
                Map.of(),
                null,
                "kling-native",
                true,
                true,
                true
        );
        String prompt = LiveVideoGeneratorAdapter.buildKling4ContinuousPrompt(cmd, List.of(), 10);
        assertThat(prompt).contains("[Protagonist Continuity Lock]");
        assertThat(prompt).containsIgnoringCase("cream knit cardigan");
        assertThat(prompt).doesNotContain("desktop monitors powered ON");

        // v6.0.2: "in Korean, widescreen 16:9"의 16:9 콜론을 빈 대사 콜론으로 오탐해 16:"대사"9로 깨뜨리지 않아야 함
        String safeRatioPrompt = LiveScriptPlannerAdapter.enforceVisualPromptSafety(
                "Warm close-up; the same student smiles and speaks calmly in Korean, widescreen 16:9",
                AspectRatioCode.LANDSCAPE_16_9, true, true, "She",
                "young Korean female voice", "2027 수시, 충남도립대에서 시작해요!");
        assertThat(safeRatioPrompt).contains("16:9").doesNotContain("16:\"");
    }

    @Test
    void preFlightAuditAndOneClickStoryBoostEndpointsWorkForRequesterAtZeroCost() throws Exception {
        var staff = createUser(UserRole.REQUESTER);
        String token = bearer(staff);

        Map<String, Object> createBody = new LinkedHashMap<>();
        createBody.put("title", "자치행정학과 홍보 영상");
        createBody.put("dept", "자치행정학과");
        createBody.put("purpose", "자치행정학과 실무 중심 교육 안내");
        createBody.put("durationSec", 20);
        createBody.put("resolution", "720p");
        createBody.put("aspectRatio", "16:9");
        createBody.put("bgmPreset", "campus_bright");
        createBody.put("scriptMode", "AI");
        createBody.put("scriptText", "");
        createBody.put("subtitleStyle", "cinema_gradient");
        createBody.put("tvcfTemplate", "studio_frame");
        createBody.put("showAiWatermark", true);
        createBody.put("status", "DRAFT");
        createBody.put("desiredPublishDate", "2027-03-01");

        MvcResult created = mockMvc.perform(post("/api/v1/requests")
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createBody)))
                .andExpect(status().isCreated())
                .andReturn();
        long reqId = objectMapper.readTree(created.getResponse().getContentAsString()).path("id").asLong();

        Map<String, Object> propBody = new LinkedHashMap<>();
        propBody.put("title", "자치행정학과 홍보 영상");
        propBody.put("dept", "자치행정학과");
        propBody.put("purpose", "자치행정학과 실무 중심 교육 안내");
        propBody.put("durationSec", 20);
        propBody.put("resolution", "720p");
        propBody.put("aspectRatio", "16:9");
        propBody.put("bgmPreset", "campus_bright");
        propBody.put("scriptMode", "AI");
        propBody.put("scriptText", "");
        propBody.put("selectedFacts", List.of("등록금 0원", "공직자 1,200명+ 배출"));
        propBody.put("clarifyAnswers", Map.of());

        MvcResult propRes = mockMvc.perform(post("/api/v1/requests/" + reqId + "/proposals")
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(propBody)))
                .andExpect(status().isOk())
                .andReturn();
        String proposalId = objectMapper.readTree(propRes.getResponse().getContentAsString())
                .path("proposals").get(0).path("id").asText();

        // 1) 결제 전 $0 Pre-Flight 수험생·심사위원 사전 진단
        mockMvc.perform(post("/api/v1/requests/" + reqId + "/proposals/" + proposalId + "/audit-appeal")
                        .header("Authorization", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.proposalId").value(proposalId))
                .andExpect(jsonPath("$.appealScore").isNumber())
                .andExpect(jsonPath("$.grade").isNotEmpty())
                .andExpect(jsonPath("$.totalSceneCount").value(4))
                .andExpect(jsonPath("$.topImprovements").isArray());

        // 2) 결제 전 $0 1클릭 대상급 스토리 자동 강화
        MvcResult boostRes = mockMvc.perform(post("/api/v1/requests/" + reqId + "/proposals/" + proposalId + "/boost-story")
                        .header("Authorization", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.proposal.id").value(proposalId))
                .andExpect(jsonPath("$.proposal.scenes.length()").value(4))
                .andExpect(jsonPath("$.beforeAudit.appealScore").isNumber())
                .andExpect(jsonPath("$.afterAudit.appealScore").isNumber())
                .andExpect(jsonPath("$.afterAudit.lcutActionCount").value(2))
                .andExpect(jsonPath("$.afterAudit.wardrobeLocked").value(true))
                .andReturn();
        int afterScore = objectMapper.readTree(boostRes.getResponse().getContentAsString())
                .path("afterAudit").path("appealScore").asInt();
        assertThat(afterScore).isGreaterThanOrEqualTo(78);
    }
}
