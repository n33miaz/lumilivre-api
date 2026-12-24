package br.com.lumilivre.api.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.when;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import br.com.lumilivre.api.dto.auth.ChangePasswordRequest;
import br.com.lumilivre.api.dto.auth.ResetPasswordTokenRequest;
import br.com.lumilivre.api.dto.reader.ReaderRequest;
import br.com.lumilivre.api.dto.user.UserRequest;
import br.com.lumilivre.api.dto.user.UserStatusRequest;
import br.com.lumilivre.api.enums.LibraryType;
import br.com.lumilivre.api.enums.Role;
import br.com.lumilivre.api.exception.custom.BusinessRuleException;
import br.com.lumilivre.api.model.AppUser;
import br.com.lumilivre.api.model.PasswordResetToken;
import br.com.lumilivre.api.model.Reader;
import br.com.lumilivre.api.repository.AppUserRepository;
import br.com.lumilivre.api.repository.PasswordResetTokenRepository;
import br.com.lumilivre.api.repository.ReaderRepository;
import br.com.lumilivre.api.security.CustomUserDetails;
import br.com.lumilivre.api.service.AppUserService;
import br.com.lumilivre.api.service.AuthService;
import br.com.lumilivre.api.service.ReaderService;
import br.com.lumilivre.api.service.SettingsService;

/**
 * Duas alterações da mesma conta ao mesmo tempo, contra Postgres de verdade: o
 * que se testa é a trava de linha e a versão, que um dublê não tem.
 *
 * <p>A segunda alteração parte logo depois da primeira leitura da conta, em outra
 * thread e outra conexão. A primeira só continua quando a segunda terminou ou
 * está comprovadamente esperando a trava no banco: não há sleep decidindo a
 * ordem, e o teste vale para qualquer mecanismo de proteção.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        "app.scheduling.enabled=false",
        "jwt.secret=integration-test-secret-with-enough-length-for-hmac-signature-aaaaa",
        "supabase.url=http://localhost:9999",
        "supabase.key=test",
        "supabase.service-role.key=test",
        "lumilivre.storage.provider=local",
        "lumilivre.storage.local.base-dir=./build/storage-account-changes",
        "app.cors.allowed-origins=http://localhost:5173",
        "spring.mail.host=localhost",
        "spring.mail.port=1025",
        "spring.flyway.enabled=true",
        "spring.flyway.locations=classpath:db/migration",
        "spring.jpa.hibernate.ddl-auto=validate"
})
class AccountChangesPostgresTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("lumilivre_account_changes")
            .withUsername("test")
            .withPassword("test");

    @DynamicPropertySource
    static void datasourceProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    private static final String NUMBER = "ZZCHANGE1";
    private static final String CORRECTED_NUMBER = "ZZCHANGE2";
    private static final String EMAIL = "account-changes@example.test";
    private static final String OLD_PASSWORD = "chuva-de-papel-77";
    private static final String NEW_PASSWORD = "vento-de-outono-31";

    /** Roda uma vez, na thread que acabou de ler a conta. */
    private static final AtomicReference<Runnable> AFTER_FIRST_READ = new AtomicReference<>();

    @Autowired private AppUserService appUserService;
    @Autowired private AuthService authService;
    @Autowired private ReaderService readerService;
    @Autowired private AppUserRepository appUserRepository;
    @Autowired private ReaderRepository readerRepository;
    @Autowired private PasswordResetTokenRepository tokenRepository;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private JdbcTemplate jdbc;
    @MockBean private SettingsService settingsService;

    private UUID accountId;
    private UUID readerId;
    private CompletableFuture<Void> other;

    @BeforeEach
    void readerWithAChosenPassword() {
        when(settingsService.getLibraryType()).thenReturn(LibraryType.STANDARD);
        Reader reader = readerRepository.save(Reader.builder()
                .registrationNumber(NUMBER)
                .fullName("Ada Lovelace")
                .email(EMAIL)
                .build());
        readerId = reader.getId();
        accountId = appUserRepository.save(AppUser.builder()
                .email(EMAIL)
                .role(Role.READER)
                .reader(reader)
                .passwordHash(passwordEncoder.encode(OLD_PASSWORD))
                .build()).getId();
        signIn();
    }

    @AfterEach
    void removeTheReader() {
        AFTER_FIRST_READ.set(null);
        SecurityContextHolder.clearContext();
        jdbc.update("DELETE FROM app_user WHERE id = ?", accountId);
        jdbc.update("DELETE FROM reader WHERE id = ?", readerId);
    }

    enum SmallChange { LANGUAGE, TOUR, LOGOUT }

    @ParameterizedTest
    @EnumSource(SmallChange.class)
    void aStaffResetIsKeptWhateverRunsAtTheSameTime(SmallChange change) {
        int before = stored().getTokenVersion();
        besideTheNextChange(() -> readerService.resetarSenha(NUMBER));

        catchThrowable(() -> run(change));
        other.join();

        assertTheResetHolds(before);
    }

    @Test
    void aResetFromTheUsersScreenIsKeptToo() {
        int before = stored().getTokenVersion();
        besideTheNextChange(() -> appUserService.updateUser(accountId,
                UserRequest.builder().email(EMAIL).password(NEW_PASSWORD).build()));

        catchThrowable(() -> appUserService.updateMyLocale("en-US"));
        other.join();

        AppUser stored = stored();
        assertThat(passwordEncoder.matches(NEW_PASSWORD, stored.getPasswordHash())).isTrue();
        assertThat(stored.getMustChangePassword()).isTrue();
        assertThat(stored.getTokenVersion()).isGreaterThan(before);
    }

    @Test
    void aPasswordChangeStartedBeforeTheResetDoesNotWin() {
        int before = stored().getTokenVersion();
        besideTheNextChange(() -> readerService.resetarSenha(NUMBER));

        catchThrowable(() -> appUserService.changePassword(
                new ChangePasswordRequest(NUMBER, OLD_PASSWORD, NEW_PASSWORD)));
        other.join();

        assertTheResetHolds(before);
    }

    /** A sessão é anterior ao reset e a senha inicial é a mesma: só a sessão distingue os dois. */
    @Test
    void aPasswordChangeFromASessionOpenedBeforeTheResetIsRefused() {
        readerService.resetarSenha(NUMBER);
        signIn();
        readerService.resetarSenha(NUMBER);

        Throwable refusal = catchThrowable(() -> appUserService.changePassword(
                new ChangePasswordRequest(NUMBER, NUMBER, NEW_PASSWORD)));

        assertThat(refusal).isInstanceOf(AuthenticationException.class);
        assertThat(passwordEncoder.matches(NUMBER, stored().getPasswordHash())).isTrue();
    }

    @Test
    void aPasswordChangeByLinkStartedBeforeTheResetDoesNotWin() {
        int before = stored().getTokenVersion();
        tokenRepository.save(new PasswordResetToken("link-1", stored(), 30));
        besideTheNextChange(() -> readerService.resetarSenha(NUMBER));

        catchThrowable(() -> authService.resetPasswordWithToken(new ResetPasswordTokenRequest("link-1", NEW_PASSWORD)));
        other.join();

        assertTheResetHolds(before);
    }

    @Test
    void aResetEndsTheLinksSentBeforeIt() {
        int before = stored().getTokenVersion();
        tokenRepository.save(new PasswordResetToken("link-2", stored(), 30));
        readerService.resetarSenha(NUMBER);

        Throwable refusal = catchThrowable(() -> authService.resetPasswordWithToken(
                new ResetPasswordTokenRequest("link-2", NEW_PASSWORD)));

        assertThat(refusal).isInstanceOf(BusinessRuleException.class);
        assertTheResetHolds(before);
    }

    @ParameterizedTest
    @EnumSource(SmallChange.class)
    void anAdministratorLockIsKeptWhateverRunsAtTheSameTime(SmallChange change) {
        int before = stored().getTokenVersion();
        besideTheNextChange(() -> appUserService.setStatus(accountId,
                UserStatusRequest.builder().locked(true).build()));

        catchThrowable(() -> run(change));
        other.join();

        assertThat(stored().getLocked()).isTrue();
        assertThat(stored().getTokenVersion()).isGreaterThan(before);
    }

    @Test
    void aLockAlsoKeepsThePasswordChangedMeanwhile() {
        besideTheNextChange(() -> {
            signIn();
            appUserService.changePassword(new ChangePasswordRequest(NUMBER, OLD_PASSWORD, NEW_PASSWORD));
        });
        SecurityContextHolder.clearContext();

        appUserService.setStatus(accountId, UserStatusRequest.builder().locked(true).build());
        // Quem chega depois do bloqueio traz uma sessão encerrada e pode ser recusado.
        boolean changed = catchThrowable(other::join) == null;

        assertThat(stored().getLocked()).isTrue();
        assertThat(passwordEncoder.matches(changed ? NEW_PASSWORD : OLD_PASSWORD, stored().getPasswordHash())).isTrue();
    }

    /** O cadastro não trava a conta (consulta o CEP no meio): quem perde é ele, com aviso. */
    @Test
    void aReaderEditThatOverlapsAResetIsRefusedAndTheResetIsKept() {
        int before = stored().getTokenVersion();
        besideTheNextChange(() -> readerService.resetarSenha(NUMBER));

        Throwable refusal = catchThrowable(() -> readerService.atualizar(NUMBER, ReaderRequest.builder()
                .registrationNumber(NUMBER).fullName("Ada Lovelace").email("new-address@example.test").build()));
        other.join();

        assertThat(refusal).isInstanceOf(OptimisticLockingFailureException.class);
        assertTheResetHolds(before);
        assertThat(stored().getEmail()).isEqualTo(EMAIL);
    }

    @Test
    void correctingTheNumberKeepsTheFirstAccessOfAnOlderImport() {
        jdbc.update("UPDATE app_user SET password_hash = ? WHERE id = ?", passwordEncoder.encode(NUMBER), accountId);

        readerService.atualizar(NUMBER, ReaderRequest.builder()
                .registrationNumber(CORRECTED_NUMBER).fullName("Ada Lovelace").email(EMAIL).build());

        assertThat(authService.login(CORRECTED_NUMBER, NUMBER).isInitialPasswordChange()).isTrue();
        assertThat(stored().getMustChangePassword()).isTrue();
    }

    private void run(SmallChange change) {
        switch (change) {
            case LANGUAGE -> appUserService.updateMyLocale("en-US");
            case TOUR -> appUserService.completeTour();
            case LOGOUT -> authService.logout(EMAIL);
        }
    }

    private void assertTheResetHolds(int tokenVersionBefore) {
        AppUser stored = stored();
        assertThat(passwordEncoder.matches(NUMBER, stored.getPasswordHash())).isTrue();
        assertThat(stored.getMustChangePassword()).isTrue();
        assertThat(stored.getTokenVersion()).isGreaterThan(tokenVersionBefore);
    }

    private void besideTheNextChange(Runnable change) {
        AFTER_FIRST_READ.set(() -> {
            other = CompletableFuture.runAsync(() -> {
                // A thread nova herda a sessão do leitor; a outra alteração é da equipe.
                SecurityContextHolder.clearContext();
                change.run();
            });
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!other.isDone() && !someoneWaitsForALock()) {
                assertThat(System.nanoTime()).as("the other change neither ended nor waited").isLessThan(deadline);
                Thread.onSpinWait();
            }
        });
    }

    private boolean someoneWaitsForALock() {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM pg_stat_activity"
                        + " WHERE datname = current_database() AND wait_event_type = 'Lock')", Boolean.class));
    }

    private void signIn() {
        CustomUserDetails principal = new CustomUserDetails(stored());
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }

    private AppUser stored() {
        return appUserRepository.findById(accountId).orElseThrow();
    }

    @TestConfiguration
    static class ReadHook {

        @Bean
        static BeanPostProcessor hookAfterTheFirstRead() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    Class<?> type = bean instanceof AppUserRepository ? AppUserRepository.class
                            : bean instanceof ReaderRepository ? ReaderRepository.class
                            : bean instanceof PasswordResetTokenRepository ? PasswordResetTokenRepository.class
                            : null;
                    return type == null ? bean : hooked(type, bean);
                }
            };
        }

        private static Object hooked(Class<?> type, Object target) {
            return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
                Object result;
                try {
                    result = method.invoke(target, args);
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                }
                Runnable hook = method.getName().startsWith("find") ? AFTER_FIRST_READ.getAndSet(null) : null;
                if (hook != null) {
                    hook.run();
                }
                return result;
            });
        }
    }
}
