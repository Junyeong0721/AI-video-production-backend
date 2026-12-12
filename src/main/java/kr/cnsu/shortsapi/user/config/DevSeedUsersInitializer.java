package kr.cnsu.shortsapi.user.config;

import java.security.SecureRandom;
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
 * <p>
 * 공개 저장소에 적힌 기본 비밀번호(cnsu2027!)로는 만들지 않습니다. APP_SEED_PASSWORD가 비어 있거나 그 값이면
 * 이번 시딩에만 쓰는 임의 비밀번호를 만들어 서버 로그에 한 번 보여 줍니다.
 * (이 설정이 켜진 채로 외부 주소에 배포돼도 누구나 관리자로 로그인하는 일을 막기 위함)
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "app.seed", name = "enabled", havingValue = "true")
public class DevSeedUsersInitializer implements ApplicationRunner {

    /** 공개 저장소·문서에 노출된 예전 기본 비밀번호 */
    static final String PUBLIC_DEFAULT_PASSWORD = "cnsu2027!";
    private static final String RANDOM_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789";
    private static final SecureRandom RANDOM = new SecureRandom();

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
        String effectivePassword = seedPassword == null ? "" : seedPassword.trim();
        boolean generated = effectivePassword.isEmpty() || PUBLIC_DEFAULT_PASSWORD.equals(effectivePassword);
        if (generated) {
            effectivePassword = generateSeedPassword();
        }

        String hash = passwordEncoder.encode(effectivePassword);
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
        if (generated) {
            log.warn("개발용 시드 계정 4개를 만들었습니다 (admin/requester/reviewer/daeun @cnsu.ac.kr). "
                    + "공개된 기본 비밀번호 대신 이번에만 쓰는 비밀번호를 만들었습니다: {} "
                    + "(로그인 후 바꾸고, 운영 서버라면 APP_SEED_ENABLED=false로 설정하세요)", effectivePassword);
        } else {
            log.warn("개발용 시드 계정 4개를 APP_SEED_PASSWORD로 만들었습니다 (admin/requester/reviewer/daeun @cnsu.ac.kr). "
                    + "운영 서버라면 비밀번호를 바꾸고 APP_SEED_ENABLED=false로 설정하세요.");
        }
    }

    static String generateSeedPassword() {
        StringBuilder sb = new StringBuilder("Seed!");
        for (int i = 0; i < 10; i++) {
            sb.append(RANDOM_CHARS.charAt(RANDOM.nextInt(RANDOM_CHARS.length())));
        }
        return sb.toString();
    }
}
