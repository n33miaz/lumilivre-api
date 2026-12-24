package br.com.lumilivre.api.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.zaxxer.hikari.HikariDataSource;

import br.com.lumilivre.api.dto.reader.ReaderRequest;
import br.com.lumilivre.api.enums.LibraryType;
import br.com.lumilivre.api.model.Reader;
import br.com.lumilivre.api.repository.ReaderRepository;
import br.com.lumilivre.api.service.ReaderService;
import br.com.lumilivre.api.service.SettingsService;
import br.com.lumilivre.api.service.infra.postalcode.PostalCodeRouter;
import br.com.lumilivre.api.service.infra.storage.StorageBucket;
import br.com.lumilivre.api.service.infra.storage.StorageProvider;

/** Troca da foto com pool e transações de verdade; só o storage é simulado. */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        "app.scheduling.enabled=false",
        "jwt.secret=integration-test-secret-with-enough-length-for-hmac-signature-aaaaa",
        "supabase.url=http://localhost:9999",
        "supabase.key=test",
        "supabase.service-role.key=test",
        "app.cors.allowed-origins=http://localhost:5173",
        "spring.mail.host=localhost",
        "spring.mail.port=1025",
        "spring.flyway.enabled=true",
        "spring.flyway.locations=classpath:db/migration",
        "spring.jpa.hibernate.ddl-auto=validate"
})
class ReaderPhotoPostgresTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("lumilivre_reader_photo")
            .withUsername("test")
            .withPassword("test");

    @DynamicPropertySource
    static void datasourceProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    private static final String NUMBER = "ZZPHOTO01";
    private static final String OLD_URL = "https://cdn.test/old.png";
    private static final String NEW_URL = "https://cdn.test/new.png";
    private static final MockMultipartFile PHOTO =
            new MockMultipartFile("file", "photo.png", "image/png", new byte[] {1});

    @Autowired private ReaderService readerService;
    @Autowired private ReaderRepository readerRepository;
    @Autowired private HikariDataSource dataSource;
    @MockBean private StorageProvider storageProvider;
    @MockBean private SettingsService settingsService;
    @MockBean private PostalCodeRouter postalCodeRouter;

    private UUID readerId;

    @BeforeEach
    void readerWithAPhoto() {
        when(settingsService.getLibraryType()).thenReturn(LibraryType.STANDARD);
        readerId = readerRepository.save(Reader.builder()
                .registrationNumber(NUMBER)
                .fullName("Ada Lovelace")
                .avatarUrl(OLD_URL)
                .build()).getId();
    }

    @AfterEach
    void removeTheReader() {
        readerRepository.deleteById(readerId);
    }

    @Test
    void noConnectionIsHeldWhileTheStorageAnswers() {
        AtomicInteger duringUpload = new AtomicInteger(-1);
        AtomicInteger duringRemoval = new AtomicInteger(-1);
        when(storageProvider.upload(any(), any())).thenAnswer(invocation -> {
            duringUpload.set(dataSource.getHikariPoolMXBean().getActiveConnections());
            return NEW_URL;
        });
        doAnswer(invocation -> {
            duringRemoval.set(dataSource.getHikariPoolMXBean().getActiveConnections());
            assertThat(storedUrl()).isEqualTo(NEW_URL);
            return null;
        }).when(storageProvider).delete(OLD_URL, StorageBucket.AVATARS);

        readerService.uploadFoto(NUMBER, PHOTO);

        assertThat(duringUpload).hasValue(0);
        assertThat(duringRemoval).hasValue(0);
        assertThat(storedUrl()).isEqualTo(NEW_URL);
        verify(storageProvider).delete(OLD_URL, StorageBucket.AVATARS);
    }

    /** O cadastro lido antes da troca não pode devolver o endereço de um arquivo já removido. */
    @Test
    void aReaderEditOpenDuringTheUploadKeepsTheNewPhoto() {
        when(storageProvider.upload(any(), any())).thenReturn(NEW_URL);
        // A consulta de CEP roda entre a leitura e a escrita do cadastro; a foto entra ali, em outra conexão.
        when(postalCodeRouter.lookup(any(), any())).thenAnswer(invocation -> {
            CompletableFuture.runAsync(() -> readerService.uploadFoto(NUMBER, PHOTO)).join();
            return Optional.empty();
        });

        readerService.atualizar(NUMBER, ReaderRequest.builder()
                .registrationNumber(NUMBER).fullName("Ada King").postalCode("01310100").build());

        assertThat(storedUrl()).isEqualTo(NEW_URL);
        assertThat(readerRepository.findById(readerId).orElseThrow().getFullName()).isEqualTo("Ada King");
    }

    private String storedUrl() {
        return readerRepository.findById(readerId).orElseThrow().getAvatarUrl();
    }
}
