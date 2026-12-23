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
 * 로컬·개발 환경 초기 기동 시 기본 포털 사용자 4명(프론트엔드 목업 {@code INITIAL_USERS}와 동일 구성)을 시딩하는 {@link ApplicationRunner}입니다.
 *
 * <p>연결 구성요소:
 * <ul>
 *   <li>활성화 조건: {@code app.seed.enabled=true}일 때만 빈이 등록됩니다. (운영 서버에서는 반드시 {@code APP_SEED_ENABLED=false} 유지)</li>
 *   <li>DB 테이블: {@code users} ({@link UserRepository} — 테이블이 완전히 비어 있을 때만 1회 삽입)</li>
 *   <li>시딩 계정 구성: 관리자(ADMIN), 제작요청자(REQUESTER), 검토자(REVIEWER), 잠금 상태 테스트용 요청자(LOCKED) 총 4명</li>
 * </ul>
 *
 * <p>핵심 보안 규칙:
 * <ul>
 *   <li>공개 저장소·문서에 노출된 예전 기본 비밀번호로 계정이 만들어지는 것을 원천 차단합니다.</li>
 *   <li>{@code APP_SEED_PASSWORD}가 비어 있거나 노출된 기본값과 같으면 {@link SecureRandom}으로 1회용 임의 비밀번호를 생성해
 *       서버 기동 로그에만 1회 출력합니다(외부 노출 서버에 시딩 옵션이 켜져 있어도 고정 비밀번호 탈취 방지).</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "app.seed", name = "enabled", havingValue = "true")
public class DevSeedUsersInitializer implements ApplicationRunner {

    /** 공개 저장소·문서에 노출된 예전 기본 비밀번호 (이 값으로는 시딩을 거부하고 임의 비밀번호로 대체) */
    static final String PUBLIC_DEFAULT_PASSWORD = "cnsu2027!";
    /** 혼동하기 쉬운 문자(I, O, l, 0, 1)를 제외한 영숫자 난수 생성 문자표 */
    private static final String RANDOM_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;

    /** 환경변수 {@code APP_SEED_PASSWORD}로 주입받는 개발용 시드 비밀번호(미설정 시 빈 문자열) */
    @Value("${app.seed.password:}")
    private String seedPassword;

    /**
     * 애플리케이션 기동 직후 {@code users} 테이블이 비어 있는 경우에만 개발용 시드 계정 4건을 저장합니다.
     * 이미 계정이 1건이라도 존재하면 멱등하게 즉시 종료합니다.
     *
     * @param args Spring Boot 기동 인자
     */
    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        // 기존 운영/테스트 데이터가 있으면 절대 건드리지 않음
        if (userRepository.count() > 0) {
            return;
        }
        String effectivePassword = seedPassword == null ? "" : seedPassword.trim();
        // 비밀번호 미설정 또는 공개 저장소에 알려진 문자열이면 안전한 난수 비밀번호로 강제 대체
        boolean generated = effectivePassword.isEmpty() || PUBLIC_DEFAULT_PASSWORD.equals(effectivePassword);
        if (generated) {
            effectivePassword = generateSeedPassword();
        }

        String hash = passwordEncoder.encode(effectivePassword);
        userRepository.saveAll(List.of(
                User.create("김진욱", "충남도립대학교", "admin@cnsu.ac.kr", hash,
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

    /** 비밀번호 정책(영문+특수문자+숫자, 8자 이상)을 만족하는 15자 임의 시드 비밀번호를 생성합니다. */
    static String generateSeedPassword() {
        // 접두어에 영문·특수문자를 포함해 포털 비밀번호 복잡도 규칙을 항상 충족하도록 보장
        StringBuilder sb = new StringBuilder("Seed!");
        for (int i = 0; i < 10; i++) {
            sb.append(RANDOM_CHARS.charAt(RANDOM.nextInt(RANDOM_CHARS.length())));
        }
        return sb.toString();
    }
}
