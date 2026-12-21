package kr.cnsu.shortsapi.common.enums;

/**
 * 사용자 계정({@code User})의 활성/비활성/잠금 상태 열거형.
 *
 * <p>시스템 내 역할 및 연결 구조:
 * <ul>
 *   <li>DB {@code users.status} 컬럼에 저장되며, 로그인 시 {@code AuthService}와
 *       매 인증 요청 시 {@link kr.cnsu.shortsapi.common.config.AccountEnforcementFilter}가 검사합니다.</li>
 *   <li>{@link #INACTIVE} 또는 만료되지 않은 {@link #LOCKED} 계정은 기존 발급된 JWT도 즉시 차단됩니다.</li>
 * </ul>
 */
public enum UserStatus {
    /** 정상 활성 계정: 로그인 및 부여된 역할 범위 내 API 호출 가능 */
    ACTIVE,
    /** 비활성 계정: 관리자에 의해 사용 중지된 계정 (로그인 및 기존 토큰 즉시 차단) */
    INACTIVE,
    /** 일시 잠금 계정: 연속 로그인 실패 등으로 잠긴 상태 ({@code lockedUntil} 경과 시 자동 해제) */
    LOCKED
}