package kr.cnsu.shortsapi.admin.service;

import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.exception.ApiException;
import kr.cnsu.shortsapi.user.entity.User;
import kr.cnsu.shortsapi.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * 관리자·검수자·일반 사용자의 "실시간 DB 기준" 활성 권한을 재검증하는 공통 보안 가드.
 *
 * <ul>
 *   <li>연결 대상: {@code admin} 패키지의 모든 서비스·컨트롤러 및 검수/트리거 관련 서비스 전반</li>
 *   <li>연결 DB: {@link UserRepository} ({@code users} 테이블 실시간 조회)</li>
 *   <li><strong>설계 의도(왜 SecurityConfig 외에 DB를 다시 보는지):</strong>
 *       JWT는 발급 시점의 역할·상태를 담은 무상태 토큰이므로, 토큰 만료 전이라도 관리자가 다른 계정을
 *       비활성화(INACTIVE)·잠금(LOCKED)·강등 처리했을 때 즉시 권한을 회수하기 위해
 *       실제 DB 레코드의 {@code isActive()}와 {@code role}을 한 번 더 확인합니다.</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class AdminGuard {

    private final UserRepository userRepository;

    /**
     * 요청자가 현재 DB 기준으로 활성 상태({@code isActive() == true})인 {@code ADMIN}인지 검증합니다.
     *
     * <p>조건을 만족하지 못하면 {@code 403 FORBIDDEN}을 발생시켜 관리자 전용 기능을 차단합니다.
     */
    public User requireActiveAdmin(Long actorId) {
        return userRepository.findById(actorId)
                .filter(User::isActive)
                .filter(user -> user.getRole() == UserRole.ADMIN)
                .orElseThrow(() -> new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                        "접근 권한이 없습니다."));
    }

    /**
     * 요청자가 현재 DB 기준으로 활성 상태인 로그인 사용자인지 검증합니다.
     *
     * <p>계정이 삭제되었거나 비활성/잠금 상태라면 {@code 401 UNAUTHORIZED}를 반환해 프론트엔드가 재로그인을 유도하도록 합니다.
     */
    public User requireActiveUser(Long actorId) {
        return userRepository.findById(actorId)
                .filter(User::isActive)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED",
                        "로그인이 필요합니다."));
    }

    /**
     * 요청자가 현재 DB 기준으로 활성 상태인 {@code ADMIN} 또는 {@code REVIEWER}인지 검증합니다.
     *
     * <p>S05 영상 검수 등 관리자·검수자 공용 권한이 필요한 서비스에서 호출하며, 미충족 시 {@code 403 FORBIDDEN}을 던집니다.
     */
    public User requireActiveAdminOrReviewer(Long actorId) {
        return userRepository.findById(actorId)
                .filter(User::isActive)
                .filter(user -> user.getRole() == UserRole.ADMIN || user.getRole() == UserRole.REVIEWER)
                .orElseThrow(() -> new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                        "접근 권한이 없습니다."));
    }
}
