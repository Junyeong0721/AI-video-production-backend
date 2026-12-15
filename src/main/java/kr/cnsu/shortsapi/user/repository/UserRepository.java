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

public interface UserRepository extends JpaRepository<User, Long> {

    Optional<User> findByEmailIgnoreCase(String email);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM User u WHERE LOWER(u.email) = LOWER(:email)")
    Optional<User> findForUpdateByEmailIgnoreCase(@Param("email") String email);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM User u WHERE u.id = :id")
    Optional<User> findForUpdateById(@Param("id") Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM User u WHERE u.role = :role AND u.status = :status ORDER BY u.id ASC")
    List<User> findForUpdateByRoleAndStatusOrderByIdAsc(
            @Param("role") UserRole role,
            @Param("status") UserStatus status);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM User u WHERE u.role = :role "
            + "AND (u.status = kr.cnsu.shortsapi.common.enums.UserStatus.ACTIVE "
            + "OR (u.status = kr.cnsu.shortsapi.common.enums.UserStatus.LOCKED "
            + "AND u.lockedUntil IS NOT NULL AND u.lockedUntil <= :now)) "
            + "ORDER BY u.id ASC")
    List<User> findEffectivelyActiveForUpdateByRoleOrderByIdAsc(
            @Param("role") UserRole role,
            @Param("now") Instant now);

    boolean existsByEmailIgnoreCase(String email);

    List<User> findAllByOrderByIdAsc();

    long countByRoleAndStatus(UserRole role, UserStatus status);
}
