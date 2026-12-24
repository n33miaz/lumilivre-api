package br.com.lumilivre.api.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.doAnswer;

import java.util.UUID;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import br.com.lumilivre.api.enums.Role;
import br.com.lumilivre.api.model.AppUser;
import br.com.lumilivre.api.model.Reader;
import br.com.lumilivre.api.repository.AppUserRepository;
import br.com.lumilivre.api.repository.ReaderRepository;
import br.com.lumilivre.api.service.AuthService;

/**
 * Login de primeiro acesso contra Postgres de verdade: a condição da escrita
 * mora no JPQL do repositório, e um dublê só provaria que o Java o chama.
 *
 * <p>A alteração concorrente é gravada dentro do encoder, ou seja, depois da
 * leitura da conta e antes da escrita do login, sem depender de tempo.
 *
 * <p>Skip silencioso quando o Docker não está acessível, como nos demais testes
 * de integração.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        "app.scheduling.enabled=false",
        "jwt.secret=integration-test-secret-with-enough-length-for-hmac-signature-aaaaa",
        "supabase.url=http://localhost:9999",
        "supabase.key=test",
        "supabase.service-role.key=test",
        "lumilivre.storage.provider=local",
        "lumilivre.storage.local.base-dir=./build/storage-first-access",
        "app.cors.allowed-origins=http://localhost:5173",
        "spring.mail.host=localhost",
        "spring.mail.port=1025",
        "spring.flyway.enabled=true",
        "spring.flyway.locations=classpath:db/migration",
        "spring.jpa.hibernate.ddl-auto=validate"
})
class FirstAccessLoginPostgresTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("lumilivre_first_access")
            .withUsername("test")
            .withPassword("test");

    @DynamicPropertySource
    static void datasourceProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    private static final String NUMBER = "ZZFIRST01";

    @Autowired private AuthService authService;
    @Autowired private AppUserRepository appUserRepository;
    @Autowired private ReaderRepository readerRepository;
    @SpyBean private PasswordEncoder passwordEncoder;

    private UUID accountId;
    private UUID readerId;
    private String initialHash;

    @BeforeEach
    void readerStillOnTheInitialPassword() {
        initialHash = passwordEncoder.encode(NUMBER);
        Reader reader = readerRepository.save(Reader.builder()
                .registrationNumber(NUMBER)
                .fullName("Ada Lovelace")
                .build());
        readerId = reader.getId();
        accountId = appUserRepository.save(AppUser.builder()
                .email("first-access@example.test")
                .role(Role.READER)
                .reader(reader)
                .passwordHash(initialHash)
                .build()).getId();
    }

    @AfterEach
    void removeTheReader() {
        appUserRepository.deleteById(accountId);
        readerRepository.deleteById(readerId);
    }

    @Test
    void theFlagIsStoredAndNothingElseChanges() {
        var response = authService.login(NUMBER, NUMBER);

        AppUser stored = stored();
        assertThat(response.isInitialPasswordChange()).isTrue();
        assertThat(response.getToken()).isNotBlank();
        assertThat(stored.getMustChangePassword()).isTrue();
        assertThat(stored.getPasswordHash()).isEqualTo(initialHash);
        assertThat(stored.getTokenVersion()).isZero();
    }

    @Test
    void aPasswordChangeCommittedDuringTheLoginIsKept() {
        duringThePasswordCheck(account -> {
            account.setPasswordHash("new-hash");
            account.setMustChangePassword(false);
            account.revokeIssuedTokens();
        });

        Throwable refusal = catchThrowable(() -> authService.login(NUMBER, NUMBER));

        AppUser stored = stored();
        assertThat(stored.getPasswordHash()).isEqualTo("new-hash");
        assertThat(stored.getTokenVersion()).isEqualTo(1);
        assertThat(stored.getMustChangePassword()).isFalse();
        assertThat(refusal).isInstanceOf(BadCredentialsException.class);
    }

    @Test
    void aSessionRevocationCommittedDuringTheLoginIsKept() {
        duringThePasswordCheck(AppUser::revokeIssuedTokens);

        Throwable refusal = catchThrowable(() -> authService.login(NUMBER, NUMBER));

        assertThat(stored().getTokenVersion()).isEqualTo(1);
        assertThat(refusal).isInstanceOf(BadCredentialsException.class);
    }

    @Test
    void anUnrelatedChangeCommittedDuringTheLoginIsKept() {
        duringThePasswordCheck(account -> account.setPreferredLocale("en-US"));

        var response = authService.login(NUMBER, NUMBER);

        assertThat(response.isInitialPasswordChange()).isTrue();
        assertThat(stored().getMustChangePassword()).isTrue();
        assertThat(stored().getPreferredLocale()).isEqualTo("en-US");
    }

    private void duringThePasswordCheck(Consumer<AppUser> change) {
        doAnswer(invocation -> {
            AppUser account = stored();
            change.accept(account);
            appUserRepository.saveAndFlush(account);
            return true;
        }).when(passwordEncoder).matches(NUMBER, initialHash);
    }

    private AppUser stored() {
        return appUserRepository.findById(accountId).orElseThrow();
    }
}
