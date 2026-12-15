package kr.cnsu.shortsapi.admin.service;

import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.exception.ApiException;
import kr.cnsu.shortsapi.user.entity.User;
import kr.cnsu.shortsapi.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * 관리자 작업 전에 "지금도 활성 관리자인지" 확인합니다.
 * 토큰이 아직 유효해도, 그새 비활성화·강등된 관리자는 막습니다.
 */
@Component
@RequiredArgsConstructor
public class AdminGuard {

    private final UserRepository userRepository;

    public User requireActiveAdmin(Long actorId) {
        return userRepository.findById(actorId)
                .filter(User::isActive)
                .filter(user -> user.getRole() == UserRole.ADMIN)
                .orElseThrow(() -> new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                        "접근 권한이 없습니다."));
    }

    public User requireActiveUser(Long actorId) {
        return userRepository.findById(actorId)
                .filter(User::isActive)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED",
                        "로그인이 필요합니다."));
    }

    public User requireActiveAdminOrReviewer(Long actorId) {
        return userRepository.findById(actorId)
                .filter(User::isActive)
                .filter(user -> user.getRole() == UserRole.ADMIN || user.getRole() == UserRole.REVIEWER)
                .orElseThrow(() -> new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                        "접근 권한이 없습니다."));
    }
}
