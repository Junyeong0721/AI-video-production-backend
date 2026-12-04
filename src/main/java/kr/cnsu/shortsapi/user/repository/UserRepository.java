package kr.cnsu.shortsapi.user.repository;

import java.util.List;
import java.util.Optional;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.enums.UserStatus;
import kr.cnsu.shortsapi.user.entity.User;
import org.springframework.data.jpa.repository.JpaRepository;

public interface UserRepository extends JpaRepository<User, Long> {

    Optional<User> findByEmailIgnoreCase(String email);

    boolean existsByEmailIgnoreCase(String email);

    List<User> findAllByOrderByIdAsc();

    long countByRoleAndStatus(UserRole role, UserStatus status);
}
