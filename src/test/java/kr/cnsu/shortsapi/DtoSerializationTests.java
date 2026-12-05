package kr.cnsu.shortsapi;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.List;
import kr.cnsu.shortsapi.admin.dto.NotificationResponseDto;
import kr.cnsu.shortsapi.common.enums.*;
import kr.cnsu.shortsapi.common.enums.converter.*;
import kr.cnsu.shortsapi.request.dto.PartialRegenRequestDto;
import kr.cnsu.shortsapi.request.dto.ProposalSceneDto;
import kr.cnsu.shortsapi.request.dto.RequestUpsertRequestDto;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class DtoSerializationTests {

    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    @Test
    void customEnumsSerializeAndDeserializeExactFrontendCodes() {
        assertThat(jsonMapper.writeValueAsString(VideoResolution.P720)).isEqualTo("\"720p\"");
        assertThat(jsonMapper.writeValueAsString(VideoResolution.P1080)).isEqualTo("\"1080p\"");
        assertThat(jsonMapper.readValue("\"1080p\"", VideoResolution.class)).isEqualTo(VideoResolution.P1080);

        assertThat(jsonMapper.writeValueAsString(AspectRatioCode.LANDSCAPE_16_9)).isEqualTo("\"16:9\"");
        assertThat(jsonMapper.writeValueAsString(AspectRatioCode.PORTRAIT_9_16)).isEqualTo("\"9:16\"");
        assertThat(jsonMapper.readValue("\"9:16\"", AspectRatioCode.class)).isEqualTo(AspectRatioCode.PORTRAIT_9_16);

        assertThat(jsonMapper.writeValueAsString(BgmPresetCode.CAMPUS_BRIGHT)).isEqualTo("\"campus_bright\"");
        assertThat(jsonMapper.readValue("\"acoustic_calm\"", BgmPresetCode.class)).isEqualTo(BgmPresetCode.ACOUSTIC_CALM);

        assertThat(jsonMapper.writeValueAsString(SubtitleStyleCode.CLEAN_WHITE)).isEqualTo("\"clean_white\"");
        assertThat(jsonMapper.readValue("\"navy_bar\"", SubtitleStyleCode.class)).isEqualTo(SubtitleStyleCode.NAVY_BAR);

        assertThat(jsonMapper.writeValueAsString(ClarifyMode.SINGLE)).isEqualTo("\"single\"");
        assertThat(jsonMapper.readValue("\"multi\"", ClarifyMode.class)).isEqualTo(ClarifyMode.MULTI);
    }

    @Test
    void keyDtosMatchFrontendJsonFieldNames() {
        NotificationResponseDto notif = new NotificationResponseDto(
                1L, "검수 대기 1건", "/requests/124/review", "2026-12-03 10:00",
                false, List.of(UserRole.REVIEWER, UserRole.ADMIN), null
        );
        String notifJson = jsonMapper.writeValueAsString(notif);
        assertThat(notifJson).contains("\"read\":false");
        assertThat(notifJson).contains("\"targetUrl\":\"/requests/124/review\"");

        PartialRegenRequestDto regen = new PartialRegenRequestDto(
                RegenTarget.CLIPS, List.of(2, 4), VideoResolution.P720, "4컷 화면 교체"
        );
        String regenJson = jsonMapper.writeValueAsString(regen);
        assertThat(regenJson).contains("\"target\":\"CLIPS\"");
        assertThat(regenJson).contains("\"sceneNos\":[2,4]");
        assertThat(regenJson).contains("\"resolution\":\"720p\"");

        ProposalSceneDto scene = new ProposalSceneDto(
                1, 5, "00:00~00:05", "드론 오프닝", "#1B365D", null,
                "충남도립대학교 안내입니다.", "Aerial drone shot, no music, no text.", null
        );
        String sceneJson = jsonMapper.writeValueAsString(scene);
        assertThat(sceneJson).contains("\"visualPromptEn\":\"Aerial drone shot, no music, no text.\"");
        assertThat(sceneJson).contains("\"narrationKo\":\"충남도립대학교 안내입니다.\"");

        RequestUpsertRequestDto upsert = jsonMapper.readValue("""
                {
                  "title": "2027 수시 안내",
                  "dept": "입학홍보처",
                  "purpose": "장학금 홍보",
                  "durationSec": 20,
                  "resolution": "720p",
                  "aspectRatio": "9:16",
                  "bgmPreset": "campus_bright",
                  "scriptMode": "AI",
                  "scriptText": "",
                  "ttsVoice": "ko_female_bright",
                  "subtitleStyle": "clean_white",
                  "showAiWatermark": true,
                  "desiredPublishDate": "2026-12-20",
                  "documents": [],
                  "photos": [],
                  "proposals": [],
                  "selectedProposalId": null,
                  "status": "DRAFT"
                }
                """, RequestUpsertRequestDto.class);
        assertThat(upsert.aspectRatio()).isEqualTo(AspectRatioCode.PORTRAIT_9_16);
        assertThat(upsert.resolution()).isEqualTo(VideoResolution.P720);
        assertThat(upsert.bgmPreset()).isEqualTo(BgmPresetCode.CAMPUS_BRIGHT);
        assertThat(BigDecimal.valueOf(1.40)).isPositive();
    }

    @Test
    void jpaAttributeConvertersMatchDatabaseCheckConstraintCodes() {
        var resConv = new VideoResolutionConverter();
        assertThat(resConv.convertToDatabaseColumn(VideoResolution.P720)).isEqualTo("720p");
        assertThat(resConv.convertToEntityAttribute("1080p")).isEqualTo(VideoResolution.P1080);
        assertThat(resConv.convertToDatabaseColumn(null)).isNull();
        assertThat(resConv.convertToEntityAttribute(null)).isNull();

        var ratioConv = new AspectRatioCodeConverter();
        assertThat(ratioConv.convertToDatabaseColumn(AspectRatioCode.LANDSCAPE_16_9)).isEqualTo("16:9");
        assertThat(ratioConv.convertToEntityAttribute("9:16")).isEqualTo(AspectRatioCode.PORTRAIT_9_16);

        var bgmConv = new BgmPresetCodeConverter();
        assertThat(bgmConv.convertToDatabaseColumn(BgmPresetCode.CAMPUS_BRIGHT)).isEqualTo("campus_bright");
        assertThat(bgmConv.convertToEntityAttribute("none")).isEqualTo(BgmPresetCode.NONE);

        var subConv = new SubtitleStyleCodeConverter();
        assertThat(subConv.convertToDatabaseColumn(SubtitleStyleCode.CLEAN_WHITE)).isEqualTo("clean_white");
        assertThat(subConv.convertToEntityAttribute("highlight_yellow")).isEqualTo(SubtitleStyleCode.HIGHLIGHT_YELLOW);

        var clarifyConv = new ClarifyModeConverter();
        assertThat(clarifyConv.convertToDatabaseColumn(ClarifyMode.SINGLE)).isEqualTo("single");
        assertThat(clarifyConv.convertToEntityAttribute("multi")).isEqualTo(ClarifyMode.MULTI);
    }
}
