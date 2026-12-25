package br.com.lumilivre.api.config;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;

import br.com.lumilivre.api.dto.reader.ReaderRankingItem;
import br.com.lumilivre.api.enums.Role;
import br.com.lumilivre.api.model.AppUser;
import br.com.lumilivre.api.model.Reader;
import br.com.lumilivre.api.repository.AppUserRepository;
import br.com.lumilivre.api.repository.PasswordResetTokenRepository;
import br.com.lumilivre.api.repository.ReaderRepository;
import br.com.lumilivre.api.security.AuditLogWriter;
import br.com.lumilivre.api.service.AccessLogService;
import br.com.lumilivre.api.service.AuthService;
import br.com.lumilivre.api.service.SettingsService;
import br.com.lumilivre.api.service.infra.storage.StorageBucket;
import br.com.lumilivre.api.service.infra.storage.StorageProvider;

/**
 * Acesso à conta do leitor com a cadeia de segurança inteira no ar: regra de
 * URL, JWT, troca obrigatória de senha e segurança de método. Só os repositórios
 * e as integrações externas são simulados.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=false",
        "app.scheduling.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:lumilivre_reader_access;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.jpa.hibernate.ddl-auto=none",
        "jwt.secret=test-secret-key-with-enough-length-for-hmac-signature",
        "supabase.url=https://example.supabase.co",
        "supabase.key=test-key",
        "supabase.service-role.key=test-service-role-key",
        "app.cors.allowed-origins=http://localhost:5173"
})
@AutoConfigureMockMvc
class ReaderAccountAccessTest {

    private static final String OWN = "2025001";
    private static final String OTHER = "2025002";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AuthService authService;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @MockBean
    private AppUserRepository appUserRepository;

    @MockBean
    private ReaderRepository readerRepository;

    @MockBean
    private PasswordResetTokenRepository passwordResetTokenRepository;

    @MockBean
    private SettingsService settingsService;

    @MockBean
    private AccessLogService accessLogService;

    @MockBean
    private AuditLogWriter auditLogWriter;

    @MockBean
    private StorageProvider storageProvider;

    private AppUser reader;
    private AppUser librarian;

    @BeforeEach
    void accounts() {
        reader = account("reader@example.test", Role.READER, "own-password-1");
        Reader record = new Reader();
        record.setRegistrationNumber(OWN);
        record.setFullName("Ada Lovelace");
        record.setAppUser(reader);
        reader.setReader(record);
        when(readerRepository.findByRegistrationNumber(OWN)).thenReturn(Optional.of(record));

        librarian = account("staff@example.test", Role.LIBRARIAN, "staff-password-1");
    }

    @Test
    void aReaderSeesOnlyTheOwnRegistrationNumberInTheRanking() throws Exception {
        stubRanking(10);

        mockMvc.perform(get("/api/readers/ranking").header("Authorization", bearer(reader)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].fullName").value("Grace Hopper"))
                .andExpect(jsonPath("$[0].loanCount").value(7))
                .andExpect(jsonPath("$[0].registrationNumber").doesNotExist())
                .andExpect(jsonPath("$[0].me").value(false))
                .andExpect(jsonPath("$[1].registrationNumber").value(OWN))
                .andExpect(jsonPath("$[1].me").value(true));
    }

    @Test
    void staffKeepTheRegistrationNumbersInTheRanking() throws Exception {
        stubRanking(10);

        mockMvc.perform(get("/api/readers/ranking").header("Authorization", bearer(librarian)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].registrationNumber").value(OTHER))
                .andExpect(jsonPath("$[1].registrationNumber").value(OWN))
                .andExpect(jsonPath("$[0].me").doesNotExist());
    }

    @Test
    void theRankingSizeIsCapped() throws Exception {
        stubRanking(100);

        mockMvc.perform(get("/api/readers/ranking").param("top", "1000000")
                        .header("Authorization", bearer(reader)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));

        verify(readerRepository).findRankingItems(null, null, null, PageRequest.of(0, 100));
    }

    @Test
    void anImportedAccountIsHeldAtFirstAccessUntilThePasswordChanges() throws Exception {
        reader.setPasswordHash(passwordEncoder.encode(OWN));
        reader.setMustChangePassword(false);
        when(appUserRepository.requirePasswordChange(
                reader.getId(), reader.getPasswordHash(), reader.getTokenVersion())).thenReturn(1);

        mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + OWN + "\",\"password\":\"" + OWN + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.initialPasswordChange").value(true));

        verify(appUserRepository).requirePasswordChange(
                reader.getId(), reader.getPasswordHash(), reader.getTokenVersion());
        // O filtro lê o servletPath, que o contêiner preenche e o MockMvc deixa vazio.
        mockMvc.perform(get("/api/readers/{number}", OWN).servletPath("/api/readers/" + OWN)
                        .header("Authorization", bearer(reader)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("PASSWORD_CHANGE_REQUIRED"));
    }

    @Test
    void aStaffResetEndsTheSessionsAlreadyOpen() throws Exception {
        String oldToken = bearer(reader);
        mockMvc.perform(get("/api/readers/{number}", OWN).servletPath("/api/readers/" + OWN)
                        .header("Authorization", oldToken))
                .andExpect(status().isOk());

        mockMvc.perform(patch("/api/readers/{number}/reset-password", OWN)
                        .header("Authorization", bearer(librarian)))
                .andExpect(status().isNoContent());

        mockMvc.perform(get("/api/readers/{number}", OWN).header("Authorization", oldToken))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void anAccountChangedByAnotherRequestAnswersConflict() throws Exception {
        when(appUserRepository.findByRegistrationNumberForUpdate(OWN))
                .thenThrow(new ObjectOptimisticLockingFailureException(AppUser.class, OWN));

        mockMvc.perform(patch("/api/readers/{number}/reset-password", OWN)
                        .header("Authorization", bearer(librarian)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONCURRENT_CHANGE"));
    }

    @ParameterizedTest
    @ValueSource(classes = {PessimisticLockingFailureException.class, CannotAcquireLockException.class})
    void aLockEndedByTheDatabaseAnswersConflict(Class<? extends RuntimeException> ended) throws Exception {
        when(appUserRepository.findByRegistrationNumberForUpdate(OWN)).thenThrow(
                ended.getConstructor(String.class).newInstance("waits for ShareLock on transaction 42"));

        mockMvc.perform(patch("/api/readers/{number}/reset-password", OWN)
                        .header("Authorization", bearer(librarian)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONCURRENT_CHANGE"))
                .andExpect(content().string(not(containsString("ShareLock"))));
    }

    @Test
    void aReaderCanSendTheOwnPhoto() throws Exception {
        when(readerRepository.existsByRegistrationNumber(OWN)).thenReturn(true);
        when(readerRepository.findByRegistrationNumberForUpdate(OWN)).thenReturn(Optional.of(reader.getReader()));
        when(settingsService.isReaderCanEditAvatar()).thenReturn(true);
        when(storageProvider.upload(any(), any())).thenReturn("https://cdn.test/avatar.png");

        mockMvc.perform(multipart("/api/readers/{number}/avatar", OWN).file(photo())
                        .header("Authorization", bearer(reader)))
                .andExpect(status().isNoContent());

        verify(storageProvider).upload(any(), eq(StorageBucket.AVATARS));
    }

    @Test
    void aReaderCannotSendThePhotoOfAnotherReader() throws Exception {
        when(settingsService.isReaderCanEditAvatar()).thenReturn(true);

        mockMvc.perform(multipart("/api/readers/{number}/avatar", OTHER).file(photo())
                        .header("Authorization", bearer(reader)))
                .andExpect(status().isForbidden());

        verify(storageProvider, never()).upload(any(), any());
    }

    private AppUser account(String email, Role role, String password) {
        AppUser account = AppUser.builder()
                .email(email)
                .role(role)
                .passwordHash(passwordEncoder.encode(password))
                .build();
        when(appUserRepository.findAliveByLogin(email)).thenReturn(Optional.of(account));
        when(appUserRepository.findByRegistrationNumberForUpdate(OWN))
                .thenAnswer(invocation -> Optional.of(reader));
        when(appUserRepository.findByEmailOrRegistrationNumber(OWN, OWN))
                .thenAnswer(invocation -> Optional.of(reader));
        return account;
    }

    private String bearer(AppUser account) {
        return "Bearer " + authService.issueToken(account);
    }

    private void stubRanking(int size) {
        when(readerRepository.findRankingItems(null, null, null, PageRequest.of(0, size)))
                .thenReturn(new PageImpl<>(List.of(
                        new ReaderRankingItem(OTHER, "Grace Hopper", 7),
                        new ReaderRankingItem(OWN, "Ada Lovelace", 3))));
    }

    private static MockMultipartFile photo() {
        return new MockMultipartFile("file", "photo.png", MediaType.IMAGE_PNG_VALUE, new byte[] {1, 2, 3});
    }
}
