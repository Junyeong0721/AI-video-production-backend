package kr.cnsu.shortsapi.request.dto;

import java.util.List;
import kr.cnsu.shortsapi.common.enums.ClarifyMode;

/**
 * S03 Step 2 프롬프트 보완 인터뷰에서 AI가 사용자에게 제시하는 개별 질문 카드 DTO.
 *
 * <p>{@link ClarifyResponseDto#questions()} 목록의 원소로 프론트엔드에 전달되어
 * 단일/복수 선택 칩 UI 또는 자유 입력 프롬프트 카드로 렌더링됩니다.
 *
 * @param id        질문 식별자 (사용자가 응답할 때 {@code clarifyAnswers} 맵의 키로 사용)
 * @param question  사용자에게 표시할 한국어 질문 문구
 * @param mode      응답 선택 방식 ({@link ClarifyMode}: 단일 선택, 복수 선택, 자유 입력 등)
 * @param maxSelect 복수 선택 모드일 때 선택 가능한 최대 칩 개수
 * @param hint      입력란 보조 안내 문구
 * @param chips     빠른 선택을 위해 제시하는 추천 답변 칩 목록
 */
public record ClarifyQuestionDto(
        String id,
        String question,
        ClarifyMode mode,
        int maxSelect,
        String hint,
        List<String> chips
) {}