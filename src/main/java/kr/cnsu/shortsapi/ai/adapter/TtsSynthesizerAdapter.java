package kr.cnsu.shortsapi.ai.adapter;

import java.math.BigDecimal;

/**
 * STEP 2: 음성·발화 구성 어댑터 인터페이스 (v2.13 — Kling 네이티브 한국어 음성 단일 확정).
 *
 * <p>영상 제작 파이프라인에서 1단계(대본·시안 기획)와 3단계(Kling 영상 생성) 사이의
 * 음성·발화 메타데이터 계약을 정의합니다.
 * <ul>
 *   <li>아키텍처 정책: 별도 외부 TTS 합성 대신 Kling 4.0 네이티브 한국어 음성 동시 생성
 *       ({@code settings.audio = "native"})을 단일 표준으로 채택함에 따라,
 *       파이프라인 단계 호환성과 비용·길이 집계를 유지하는 추상화 계층 역할을 합니다.</li>
 *   <li>호출 주체: 영상 생성 오케스트레이터/파이프라인 서비스에서 STEP 2 단계로 호출합니다.</li>
 * </ul>
 */
public interface TtsSynthesizerAdapter {

    /**
     * 전체 내레이션 대본과 목표 길이를 바탕으로 음성·발화 구성을 수행하고 결과 메타데이터를 반환합니다.
     *
     * @param command 요청 ID, 버전, 음성 프로필, 전체 한국어 내레이션, 목표 길이(초)를 담은 명령
     * @return 생성·연동된 오디오 스토리지 키, 공개 URL, 길이(초), USD 비용, 요약 로그
     */
    TtsResult synthesize(TtsCommand command);

    /**
     * STEP 2 음성·발화 구성 입력 명령.
     *
     * @param requestId         영상 제작 요청 ID
     * @param version           제작 버전 번호 (재생성 시 증가)
     * @param ttsVoice          선택된 음성 프로필·화자 톤 식별자
     * @param fullNarrationKo   전체 컷을 합친 한국어 내레이션 대본
     * @param targetDurationSec 영상 목표 길이 (초 단위, 예: 15·20·30)
     */
    record TtsCommand(
            Long requestId,
            int version,
            String ttsVoice,
            String fullNarrationKo,
            int targetDurationSec
    ) {}

    /**
     * STEP 2 음성·발화 구성 결과.
     *
     * @param audioStorageKey 스토리지 내부 오디오 키 (Kling 네이티브 음성 전용 모드에서는 비어 있거나 스텁 키 사용)
     * @param audioPublicUrl  프론트엔드/다운로드용 공개 URL 경로
     * @param durationSec     실제 또는 산정된 오디오 길이 (초 단위)
     * @param costUsd         발생 비용 (USD, 소수점 4자리 정산 기준)
     * @param summaryLog      파이프라인 실행 이력·감사 로그에 남길 요약 문자열
     */
    record TtsResult(
            String audioStorageKey,
            String audioPublicUrl,
            int durationSec,
            BigDecimal costUsd,
            String summaryLog
    ) {}
}
