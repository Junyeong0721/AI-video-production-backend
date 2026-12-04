package kr.cnsu.shortsapi.user.config;

import java.util.List;
import kr.cnsu.shortsapi.common.enums.UserRole;
import kr.cnsu.shortsapi.common.enums.UserStatus;
import kr.cnsu.shortsapi.user.entity.User;
import kr.cnsu.shortsapi.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 개발용 시드 계정 (프론트엔드 목업 INITIAL_USERS와 같은 4명).
 * users 테이블이 비어 있을 때만 한 번 넣습니다. 운영 서버에서는 APP_SEED_ENABLED=false로 끄세요.
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "app.seed", name = "enabled", havingValue = "true")
public class DevSeedUsersInitializer implements ApplicationRunner {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;

    @Value("${app.seed.password:}")
    private String seedPassword;

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        if (userRepository.count() > 0) {
            return;
        }
        if (seedPassword == null || seedPassword.isBlank()) {
            log.warn("APP_SEED_PASSWORD가 비어 있어 시드 계정을 만들지 않았습니다.");
            return;
        }

        String hash = passwordEncoder.encode(seedPassword);
        userRepository.saveAll(List.of(
                User.create("김진욱", "입학홍보처", "admin@cnsu.ac.kr", hash,
                        UserRole.ADMIN, UserStatus.ACTIVE, false),
                User.create("박서윤", "컴퓨터공학과", "requester@cnsu.ac.kr", hash,
                        UserRole.REQUESTER, UserStatus.ACTIVE, false),
                User.create("이민호", "홍보전략팀", "reviewer@cnsu.ac.kr", hash,
                        UserRole.REVIEWER, UserStatus.ACTIVE, false),
                User.create("정다은", "자치행정학과", "daeun@cnsu.ac.kr", hash,
                        UserRole.REQUESTER, UserStatus.LOCKED, false)
        ));
        log.warn("개발용 시드 계정 4개를 만들었습니다 (admin/requester/reviewer/daeun @cnsu.ac.kr). "
                + "운영 서버라면 비밀번호를 바꾸고 APP_SEED_ENABLED=false로 설정하세요.");
    }
}
