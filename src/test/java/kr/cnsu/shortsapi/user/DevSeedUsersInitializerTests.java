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
 * 개발용 시드 계정이 공개된 기본 비밀번호(cnsu2027!)로 만들어지지 않는지 검증합니다.
 */
class DevSeedUsersInitializerTests {

    private final PasswordEncoder encoder = new BCryptPasswordEncoder(4);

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

    @Test
    void explicitStrongPasswordIsUsedAsIs() {
        List<User> seeded = runSeed("Strong-Local-Pw-2026");
        assertThat(encoder.matches("Strong-Local-Pw-2026", seeded.get(0).getPasswordHash())).isTrue();
    }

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
