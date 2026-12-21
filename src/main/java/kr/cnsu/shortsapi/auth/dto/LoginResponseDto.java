package kr.cnsu.shortsapi.auth.dto;

/**
 * S01 로그인 성공 응답 DTO({@code POST /api/v1/auth/login}).
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>생성처: {@link kr.cnsu.shortsapi.auth.service.AuthService#login}</li>
 *   <li>소비처: 프론트엔드 {@code src/lib/api/auth.ts} 및 인증 컨텍스트(토큰 저장 후 {@code Authorization: Bearer} 헤더로 전송)</li>
 * </ul>
 *
 * <p>보안 참고:
 * <ul>
 *   <li>비밀번호 해시 등 민감 필드는 제외하고 화면 표시에 필요한 {@link UserSummaryResponseDto}만 내려줍니다.</li>
 * </ul>
 *
 * @param user        로그인한 사용자의 요약 프로필·역할·상태 정보
 * @param accessToken HS256 서명된 JWT 액세스 토큰 문자열
 */
public record LoginResponseDto(
        UserSummaryResponseDto user,
        String accessToken
) {}