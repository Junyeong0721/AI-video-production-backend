package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.common.enums.*;

/**
 * S03 영상 제작 요청 생성({@code POST /api/v1/requests}) 및 수정({@code PUT /api/v1/requests/{id}}) 공용 입력 DTO.
 *
 * <p>S03 제작 스튜디오의 초안 저장·자동 저장·기획 확정 단계에서 프론트엔드 폼 상태를 일괄 전송합니다.
 * 첨부 사진의 로컬 URL은 서비스 계층에서 소유자 검증({@code uploaded_media}) 및 서명 쿼리 제거
 * ({@code MediaUrlSigner.stripSignatureQuery})를 거친 뒤 DB에 저장됩니다.
 *
 * @param title              영상 제목 (필수, 최대 160자)
 * @param dept               요청 학과/부서명 (필수, 최대 80자)
 * @param purpose            제작 목적 및 핵심 메시지 (최대 2,000자)
 * @param durationSec        목표 영상 길이(초, 필수)
 * @param resolution         출력 해상도 ({@link VideoResolution})
 * @param aspectRatio        화면 비율 ({@link AspectRatioCode})
 * @param bgmPreset          배경음악 프리셋 ({@link BgmPresetCode})
 * @param scriptMode         대본 작성 방식 ({@link ScriptMode}, 필수)
 * @param scriptText         직접 작성 대본 또는 보완된 프롬프트 원문 (최대 2,000자)
 * @param ttsVoice           선택된 TTS 성우 코드 (필수, 최대 50자)
 * @param subtitleStyle      자막 스타일 ({@link SubtitleStyleCode}, 필수)
 * @param showAiWatermark    AI 생성 워터마크 표시 여부
 * @param desiredPublishDate 희망 게시 예정일 문자열 (필수, 최대 32자)
 * @param documents          첨부 입시 안내 문서 목록 (최대 5건)
 * @param photos             첨부 캠퍼스/학과 사진 목록 (최대 6장)
 * @param proposals          현재 작업 중인 시안 목록 (최대 3안)
 * @param selectedProposalId 선택된 시안 ID (최대 64자)
 * @param clarifyAnswers     프롬프트 보완 인터뷰 질문별 답변 맵 (최대 10개 질문)
 * @param selectedFacts      사용자가 채택한 문서 핵심 팩트 목록 (최대 20개)
 * @param status             요청 상태 지정 값 (null이면 서비스 기본 규칙 적용)
 * @param includeEndingCard  영상 말미 공식 엔딩카드 삽입 여부 (null이면 기본 정책 적용)
 */
public record RequestUpsertRequestDto(
        @NotBlank @Size(max = 160) String title,
        @NotBlank @Size(max = 80) String dept,
        @Size(max = 2000) String purpose,
        @NotNull Integer durationSec,
        VideoResolution resolution,
        AspectRatioCode aspectRatio,
        BgmPresetCode bgmPreset,
        @NotNull ScriptMode scriptMode,
        @Size(max = 2000) String scriptText,
        @NotBlank @Size(max = 50) String ttsVoice,
        @NotNull SubtitleStyleCode subtitleStyle,
        boolean showAiWatermark,
        @NotBlank @Size(max = 32) String desiredPublishDate,
        @Size(max = 5) List<@NotNull @Valid RequestDocumentDto> documents,
        @Size(max = 6) List<@NotNull @Valid RequestPhotoDto> photos,
        @Size(max = 3) List<@NotNull @Valid ProposalVariantDto> proposals,
        @Size(max = 64) String selectedProposalId,
        @Size(max = 10) Map<@NotBlank @Size(max = 64) String, @NotNull @Size(max = 10) List<@NotNull @Size(max = 200) String>> clarifyAnswers,
        @Size(max = 20) List<@NotNull @Size(max = 200) String> selectedFacts,
        RequestStatus status,
        Boolean includeEndingCard
) {}