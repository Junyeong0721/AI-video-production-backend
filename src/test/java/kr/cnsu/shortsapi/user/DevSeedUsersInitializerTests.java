package kr.cnsu.shortsapi.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import kr.cnsu.shortsapi.user.config.DevSeedUsersInitializer;
import kr.cnsu.shortsapi.user.entity.User;
import kr.cnsu.shortsapi.user.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 개발 환경 초기 시드 계정 생성기({@link DevSeedUsersInitializer})의 비밀번호 안전성 및 멱등성을 검증하는 단위 테스트.
 *
 * <p>연결 구성요소: {@code DevSeedUsersInitializer}, {@code UserRepository}, {@code BCryptPasswordEncoder}.
 *
 * <p>보안 배경: 문서나 저장소에 공개된 예시 기본 비밀번호 또는 빈 문자열이 실수로 개발·스테이징 환경에
 * 그대로 적용되어 무단 로그인 백도어가 되는 사고를 원천 차단한다.
 */
class DevSeedUsersInitializerTests {

    /** 테스트 속도를 위해 최저 작업 비용(strength=4)으로 구성한 BCrypt 인코더 */
    private final PasswordEncoder encoder = new BCryptPasswordEncoder(4);

    /**
     * 사용자 테이블이 비어 있는 상태({@code count=0})를 가정하고 지정한 설정 비밀번호로
     * {@link DevSeedUsersInitializer#run}을 실행해 저장 요청된 시드 사용자 목록을 캡처한다.
     *
     * @param configuredPassword {@code seedPassword} 필드에 주입할 설정값(빈 값·공개 기본값·강력한 비밀번호 등)
     * @return {@code UserRepository.saveAll}로 전달된 시드 계정 리스트
     */
    @SuppressWarnings("unchecked")
    private List<User> runSeed(String configuredPassword) {
        UserRepository repo = mock(UserRepository.class);
        when(repo.count()).thenReturn(0L);
        DevSeedUsersInitializer initializer = new DevSeedUsersInitializer(repo, encoder);
        ReflectionTestUtils.setField(initializer, "seedPassword", configuredPassword);
        initializer.run(null);
        ArgumentCaptor<List<User>> captor = ArgumentCaptor.forClass(List.class);
        verify(repo).saveAll(captor.capture());
        return captor.getValue();
    }

    /**
     * 방어 대상 공격: 설정값이 비어 있거나({@code ""}, 공백, {@code null}) 외부에 알려진 기본 비밀번호일 때
     * 해당 값 대신 런타임 무작위 비밀번호로 해시가 생성되며, 4개 시드 계정이 동일한 생성 해시를 공유하는지 검증한다.
     */
    @Test
    void blankOrPublicDefaultPasswordIsReplacedWithRandomOne() {
        for (String configured : new String[] {"", "  ", null, "cnsu2027!"}) {
            List<User> seeded = runSeed(configured);
            assertThat(seeded).hasSize(4);
            String hash = seeded.get(0).getPasswordHash();
            assertThat(encoder.matches("cnsu2027!", hash)).isFalse();
            assertThat(seeded).allSatisfy(u -> assertThat(u.getPasswordHash()).isEqualTo(hash));
        }
    }

    /**
     * 운영자/개발자가 안전한 고유 비밀번호를 명시적으로 설정한 경우 해당 비밀번호가 임의로 덮어씌워지지 않고
     * 그대로 BCrypt 해시되어 시드 계정에 적용되는지 검증한다.
     */
    @Test
    void explicitStrongPasswordIsUsedAsIs() {
        List<User> seeded = runSeed("Strong-Local-Pw-2026");
        assertThat(encoder.matches("Strong-Local-Pw-2026", seeded.get(0).getPasswordHash())).isTrue();
    }

    /**
     * 방어 대상 결함: 이미 사용자 계정이 존재하는 DB에서 애플리케이션을 재기동할 때
     * 기존 계정을 덮어쓰거나 중복 시드 계정을 생성하지 않고 즉시 건너뛰는지(멱등성) 검증한다.
     */
    @Test
    void nothingIsSeededWhenUsersAlreadyExist() {
        UserRepository repo = mock(UserRepository.class);
        when(repo.count()).thenReturn(3L);
        DevSeedUsersInitializer initializer = new DevSeedUsersInitializer(repo, encoder);
        ReflectionTestUtils.setField(initializer, "seedPassword", "");
        initializer.run(null);
        verify(repo, never()).saveAll(anyList());
    }
}
