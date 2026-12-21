package kr.cnsu.shortsapi.user.repository;

import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.enums.UserStatus;
import kr.cnsu.shortsapi.user.entity.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * 포털 사용자({@code users}) 테이블 접근을 담당하는 Spring Data JPA 리포지토리입니다.
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>사용처: {@link kr.cnsu.shortsapi.auth.service.AuthService}, 관리자 사용자 관리 서비스({@code AdminUserService}, {@code AdminGuard}),
 *       {@link kr.cnsu.shortsapi.notification.service.NotificationService}, {@link kr.cnsu.shortsapi.trigger.scheduler.AutoTriggerScheduler},
 *       {@link kr.cnsu.shortsapi.user.config.DevSeedUsersInitializer}</li>
 * </ul>
 *
 * <p>동시성·보안 쿼리 설계:
 * <ul>
 *   <li>로그인 실패 횟수 누적, 비밀번호 변경/초기화, 마지막 활성 관리자 보호 시 경합을 막기 위해
 *       비관적 쓰기 락({@code PESSIMISTIC_WRITE}, {@code SELECT ... FOR UPDATE}) 메서드를 제공합니다.</li>
 *   <li>여러 사용자 행을 잠그는 쿼리는 데드락 방지를 위해 항상 {@code ORDER BY u.id ASC}로 잠금 순서를 일관되게 고정합니다.</li>
 * </ul>
 */
public interface UserRepository extends JpaRepository<User, Long> {

    /**
     * 대소문자를 무시하고 이메일로 사용자를 조회합니다(잠금 없음, 비밀번호 초기화 요청·단순 조회용).
     *
     * @param email 검색할 교내 이메일
     * @return 일치하는 사용자
     */
    Optional<User> findByEmailIgnoreCase(String email);

    /**
     * 대소문자 무시 이메일 일치 사용자 행에 비관적 쓰기 락({@code FOR UPDATE})을 걸고 조회합니다.
     * 동시 로그인 요청이 5회 실패 잠금 카운터를 우회(lost update)하지 못하도록 직렬화할 때 사용합니다.
     *
     * @param email 검색할 교내 이메일
     * @return 행 잠금이 확보된 사용자
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM User u WHERE LOWER(u.email) = LOWER(:email)")
    Optional<User> findForUpdateByEmailIgnoreCase(@Param("email") String email);

    /**
     * 사용자 ID 기준으로 행에 비관적 쓰기 락({@code FOR UPDATE})을 걸고 조회합니다.
     * 본인 비밀번호 변경과 관리자 비밀번호 초기화·상태 변경 간의 경합을 직렬화합니다.
     *
     * @param id 사용자 PK
     * @return 행 잠금이 확보된 사용자
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM User u WHERE u.id = :id")
    Optional<User> findForUpdateById(@Param("id") Long id);

    /**
     * 특정 역할·상태에 해당하는 사용자들을 ID 오름차순으로 정렬해 비관적 쓰기 락을 확보합니다.
     * 다건 잠금 순서를 {@code id ASC}로 고정해 트랜잭션 간 교착 상태(데드락)를 방지합니다.
     *
     * @param role   대상 역할
     * @param status 대상 상태
     * @return 행 잠금이 확보된 사용자 목록
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM User u WHERE u.role = :role AND u.status = :status ORDER BY u.id ASC")
    List<User> findForUpdateByRoleAndStatusOrderByIdAsc(
            @Param("role") UserRole role,
            @Param("status") UserStatus status);

    /**
     * 특정 역할 중 실질적 활성 사용자({@code ACTIVE} 또는 자동 잠금 해제 시각이 이미 경과한 {@code LOCKED})를
     * ID 오름차순으로 비관적 쓰기 락과 함께 조회합니다.
     * 포털에 활성 관리자가 최소 1명 이상 남도록 보장하는 "마지막 관리자 보호" 검증에 사용됩니다.
     *
     * @param role 대상 역할 (주로 {@link UserRole#ADMIN})
     * @param now  만료된 자동 잠금을 판별할 현재 시각
     * @return 행 잠금이 확보된 실질적 활성 사용자 목록
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM User u WHERE u.role = :role "
            + "AND (u.status = kr.cnsu.shortsapi.common.enums.UserStatus.ACTIVE "
            + "OR (u.status = kr.cnsu.shortsapi.common.enums.UserStatus.LOCKED "
            + "AND u.lockedUntil IS NOT NULL AND u.lockedUntil <= :now)) "
            + "ORDER BY u.id ASC")
    List<User> findEffectivelyActiveForUpdateByRoleOrderByIdAsc(
            @Param("role") UserRole role,
            @Param("now") Instant now);

    /**
     * 대소문자 무시 기준으로 이미 등록된 이메일인지 확인합니다(신규 계정 생성 중복 체크용).
     *
     * @param email 중복 검사할 이메일
     * @return 이미 존재하면 {@code true}
     */
    boolean existsByEmailIgnoreCase(String email);

    /**
     * 전체 사용자 목록을 생성(ID) 오름차순으로 조회합니다(S08 관리자 사용자 관리 화면용).
     *
     * @return ID 오름차순 전체 사용자 목록
     */
    List<User> findAllByOrderByIdAsc();

    /**
     * 특정 역할과 상태를 동시에 만족하는 사용자 수를 집계합니다.
     *
     * @param role   집계할 역할
     * @param status 집계할 계정 상태
     * @return 조건에 맞는 사용자 수
     */
    long countByRoleAndStatus(UserRole role, UserStatus status);
}
