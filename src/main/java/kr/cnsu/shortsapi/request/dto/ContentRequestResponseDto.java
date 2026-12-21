package kr.cnsu.shortsapi.request.dto;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import kr.cnsu.shortsapi.common.enums.*;

/**
 * 영상 제작 요청 전체 상세·목록 응답 DTO.
 *
 * <p>S02 대시보드 최근 목록, S03 제작 스튜디오, S04 요청 목록, S05 진행 현황, S06 검수실 등
 * {@code /api/v1/requests/**}의 핵심 조회·변경 API 응답으로 사용됩니다.
 * {@code content_requests} 본체와 첨부 문서·사진·시안·파이프라인 단계·영상 버전·검수 이력을
 * 하나의 집계 뷰로 직렬화하며, 미디어 URL({@code thumbImageUrl}, {@code photos}, {@code versions} 등)에는
 * 응답 조립 시점에 {@code MediaUrlSigner}의 단기 HMAC 만료 서명이 부착됩니다.
 *
 * @param id                 제작 요청 PK
 * @param title              영상 제목
 * @param dept               요청 학과/부서명
 * @param requesterName      요청자 이름
 * @param requesterId        요청자 사용자 PK
 * @param purpose            제작 목적 및 핵심 전달 내용
 * @param durationSec        목표 영상 길이(초)
 * @param resolution         출력 해상도 ({@link VideoResolution})
 * @param aspectRatio        화면 비율 ({@link AspectRatioCode})
 * @param bgmPreset          배경음악 프리셋 ({@link BgmPresetCode})
 * @param scriptMode         대본 작성 방식 ({@link ScriptMode}: AI 자동 생성 / 직접 입력 등)
 * @param scriptText         사용자 직접 입력 대본 또는 보완된 프롬프트 원문
 * @param ttsVoice           선택된 TTS 성우 코드
 * @param subtitleStyle      자막 스타일 ({@link SubtitleStyleCode})
 * @param showAiWatermark    AI 생성 워터마크 표시 여부 (법적·내부 투명성 정책)
 * @param desiredPublishDate 희망 게시 예정일 문자열
 * @param status             현재 요청 상태 ({@link RequestStatus})
 * @param currentVersion     최신 생성 완료 영상 버전 번호 (0이면 아직 미생성)
 * @param totalCostUsd       해당 요청에 누적된 AI API 비용(USD)
 * @param thumbColor         썸네일 이미지 없을 때 사용할 카드 폴백 배경색
 * @param thumbImageUrl      대표 썸네일 URL (로컬 파일은 HMAC 서명 부착)
 * @param createdAt          생성 시각 문자열(KST)
 * @param updatedAt          최종 수정 시각 문자열(KST)
 * @param documents          첨부 입시 안내 문서 목록
 * @param photos             첨부 캠퍼스/학과 사진 목록
 * @param proposals          AI가 생성한 시안(A/B/C 안) 목록
 * @param selectedProposalId 최종 확정된 시안 ID
 * @param clarifyAnswers     프롬프트 보완 인터뷰 질문별 사용자 답변 맵
 * @param selectedFacts      사용자가 채택한 문서 추출 핵심 팩트 목록
 * @param steps              AI 영상 생성 파이프라인 단계별 진행 상태
 * @param versions           생성 완료된 영상 버전 이력 목록 (v1, v2, ...)
 * @param reviews            검수자 승인/반려 이력 목록
 * @param includeEndingCard  영상 말미 충남도립대학교 공식 엔딩카드 삽입 여부
 */
public record ContentRequestResponseDto(
        Long id,
        String title,
        String dept,
        String requesterName,
        Long requesterId,
        String purpose,
        int durationSec,
        VideoResolution resolution,
        AspectRatioCode aspectRatio,
        BgmPresetCode bgmPreset,
        ScriptMode scriptMode,
        String scriptText,
        String ttsVoice,
        SubtitleStyleCode subtitleStyle,
        boolean showAiWatermark,
        String desiredPublishDate,
        RequestStatus status,
        int currentVersion,
        BigDecimal totalCostUsd,
        String thumbColor,
        String thumbImageUrl,
        String createdAt,
        String updatedAt,
        List<RequestDocumentDto> documents,
        List<RequestPhotoDto> photos,
        List<ProposalVariantDto> proposals,
        String selectedProposalId,
        Map<String, List<String>> clarifyAnswers,
        List<String> selectedFacts,
        List<StepStateDto> steps,
        List<VideoVersionDto> versions,
        List<ReviewEntryDto> reviews,
        boolean includeEndingCard
) {}