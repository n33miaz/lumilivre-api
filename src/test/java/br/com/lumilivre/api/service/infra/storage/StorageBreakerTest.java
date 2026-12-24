package br.com.lumilivre.api.service.infra.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;

import com.sun.net.httpserver.HttpServer;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration;

/** O provider montado pelo Spring, com o breaker de {@code application.properties} e um storage de verdade. */
class StorageBreakerTest {

    private static final MultipartFile PHOTO = file(TestPictures.image("png"));

    private final AtomicInteger requests = new AtomicInteger();
    private volatile int status = 200;
    private HttpServer storage;

    @BeforeEach
    void startStorage() throws IOException {
        storage = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        storage.createContext("/", exchange -> {
            requests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        storage.start();
    }

    @AfterEach
    void stopStorage() {
        storage.stop(0);
    }

    @Test
    void refusedFilesDoNotSuspendTheUploads() throws IOException {
        withProvider((provider, breaker) -> {
            assertRefused(provider, file(new byte[0]), StorageBucket.COVERS, "The file is empty.");
            assertRefused(provider, unreadable(), StorageBucket.COVERS, "Could not read the uploaded file.");
            assertRefused(provider, file("<svg/>".getBytes()), StorageBucket.COVERS,
                    "Only raster image files (PNG, JPEG, WEBP, GIF) are allowed. SVG is not accepted.");
            assertRefused(provider, file(TestPictures.image("png")), StorageBucket.THESES,
                    "Only PDF files are allowed for documents.");
            assertRefused(provider, file(Arrays.copyOf(TestPictures.image("png"), 60)), StorageBucket.COVERS,
                    "The image is damaged or incomplete.");

            assertThat(requests).hasValue(0);
            assertThat(provider.upload(PHOTO, StorageBucket.COVERS)).endsWith("_photo");
            assertThat(requests).hasValue(1);
            assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
            assertThat(breaker.getMetrics().getNumberOfBufferedCalls()).isEqualTo(1);
        });
    }

    @Test
    void failuresOfTheStorageSuspendTheUploads() throws IOException {
        withProvider((provider, breaker) -> {
            status = 500;
            for (int i = 0; i < 5; i++) {
                assertUnavailable(provider);
            }
            assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);

            status = 200;
            assertUnavailable(provider);
            assertThat(requests).hasValue(5);
        });
    }

    /** Com os envios suspensos, quem manda um arquivo inválido ainda lê o motivo. */
    @Test
    void aRefusedFileKeepsItsReasonWhileTheUploadsAreSuspended() throws IOException {
        withProvider((provider, breaker) -> {
            breaker.transitionToOpenState();

            assertRefused(provider, file(new byte[0]), StorageBucket.AVATARS, "The file is empty.");
            assertThatThrownBy(() -> provider.upload(PHOTO, StorageBucket.AVATARS))
                    .hasCauseInstanceOf(CallNotPermittedException.class);
        });
    }

    private void withProvider(Scenario scenario) throws IOException {
        new ApplicationContextRunner()
                .withInitializer(context -> context.getBeanFactory()
                        .setConversionService(ApplicationConversionService.getSharedInstance()))
                .withConfiguration(AutoConfigurations.of(
                        AopAutoConfiguration.class, CircuitBreakerAutoConfiguration.class))
                .withPropertyValues(breakerSettings())
                .withBean(SupabaseStorageProvider.class)
                .withPropertyValues(
                        "lumilivre.storage.provider=supabase",
                        "supabase.url=http://127.0.0.1:" + storage.getAddress().getPort(),
                        "supabase.key=key",
                        "supabase.service-role.key=key")
                .run(context -> scenario.run(
                        context.getBean(StorageProvider.class),
                        context.getBean(CircuitBreakerRegistry.class).circuitBreaker("supabaseStorage")));
    }

    /** Do arquivo da aplicação: no classpath dos testes, o {@code application.properties} deles o encobre. */
    private static String[] breakerSettings() throws IOException {
        try (var lines = Files.lines(Path.of("src/main/resources/application.properties"))) {
            return lines.filter(line -> line.startsWith("resilience4j.circuitbreaker.instances.supabaseStorage."))
                    .toArray(String[]::new);
        }
    }

    private static void assertRefused(
            StorageProvider provider, MultipartFile file, StorageBucket bucket, String message) {
        assertThatThrownBy(() -> provider.upload(file, bucket))
                .isInstanceOf(StorageException.class)
                .hasMessage(message);
    }

    private static void assertUnavailable(StorageProvider provider) {
        assertThatThrownBy(() -> provider.upload(PHOTO, StorageBucket.COVERS))
                .isInstanceOf(StorageException.class)
                .hasMessage("Storage service is temporarily unavailable. Try again.");
    }

    private static MultipartFile file(byte[] bytes) {
        return new MockMultipartFile("file", "photo", null, bytes);
    }

    private static MultipartFile unreadable() {
        return new MockMultipartFile("file", "photo", null, new byte[] { 1 }) {
            @Override
            public byte[] getBytes() throws IOException {
                throw new IOException("gone");
            }
        };
    }

    @FunctionalInterface
    private interface Scenario {
        void run(StorageProvider provider, CircuitBreaker breaker) throws Exception;
    }
}
