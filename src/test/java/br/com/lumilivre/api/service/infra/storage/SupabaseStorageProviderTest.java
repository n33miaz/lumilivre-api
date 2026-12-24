package br.com.lumilivre.api.service.infra.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

class SupabaseStorageProviderTest {

    private static final byte[] PNG_BYTES = TestPictures.image("png");

    private static final String OWN_NAME = "0b8f7f5e-6f0b-4c43-9b55-3f1a2f0c9d11_photo.png";
    private static final String FOLDER = "http://supabase.test/storage/v1/object/public/avatars/avatars/";
    private static final String OWN_FILE = FOLDER + OWN_NAME;

    private HttpClient httpClient;
    private SupabaseStorageProvider provider;

    @BeforeEach
    void setUp() {
        httpClient = mock(HttpClient.class);
        provider = new SupabaseStorageProvider(Duration.ofSeconds(1), Duration.ofMillis(300),
                CircuitBreakerRegistry.ofDefaults());
        ReflectionTestUtils.setField(provider, "supabaseUrl", "http://supabase.test");
        ReflectionTestUtils.setField(provider, "supabaseKey", "service-role-key");
        ReflectionTestUtils.setField(provider, "bucketCapas", "covers");
        ReflectionTestUtils.setField(provider, "bucketTccs", "theses");
        ReflectionTestUtils.setField(provider, "bucketAvatars", "avatars");
        ReflectionTestUtils.setField(provider, "client", httpClient);
    }

    @Test
    void nameIsSupabase() {
        assertThat(provider.name()).isEqualTo("supabase");
    }

    @Test
    void uploadReturnsPublicUrlOnSuccess() throws Exception {
        MockMultipartFile cover = new MockMultipartFile("file", "capa.png", "image/png", PNG_BYTES);
        stubResponse(200, "");

        String url = provider.upload(cover, StorageBucket.COVERS);

        assertThat(url)
                .startsWith("http://supabase.test/storage/v1/object/public/covers/covers/")
                .endsWith("_capa.png");
    }

    @Test
    void uploadSendsOnlyThePicture() throws Exception {
        byte[] photo = TestPictures.jpegWith(TestPictures.segment(0xFE, "note".getBytes()));

        assertSent(photo, StorageBucket.AVATARS, "image/jpeg", TestPictures.image("jpg"));
    }

    @Test
    void uploadSendsAThesisAsReceived() throws Exception {
        byte[] pdf = "%PDF-1.7 content".getBytes();

        assertSent(pdf, StorageBucket.THESES, "application/pdf", pdf);
    }

    @Test
    void uploadRejectsACutPicture() {
        MockMultipartFile cut = new MockMultipartFile(
                "file", "capa.png", "image/png", Arrays.copyOf(PNG_BYTES, PNG_BYTES.length - 1));

        assertThatThrownBy(() -> provider.upload(cut, StorageBucket.COVERS))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("image");
        verifyNoInteractions(httpClient);
    }

    @Test
    void uploadSanitizesUnsafeFilenameCharacters() throws Exception {
        MockMultipartFile cover = new MockMultipartFile(
                "file", "imagem com espaco & simbolos.png", "image/png", PNG_BYTES);
        stubResponse(201, "");

        String url = provider.upload(cover, StorageBucket.COVERS);

        assertThat(url)
                .doesNotContain(" ")
                .doesNotContain("&")
                .contains("imagem_com_espaco___simbolos.png");
    }

    @Test
    void uploadFailsWhenResponseStatusIsNotSuccess() throws Exception {
        MockMultipartFile cover = new MockMultipartFile("file", "capa.png", "image/png", PNG_BYTES);
        stubResponse(500, "internal error");

        assertThatThrownBy(() -> provider.upload(cover, StorageBucket.COVERS))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("temporarily unavailable")
                .cause().hasMessageContaining("500").hasMessageContaining("internal error");
    }

    @Test
    void uploadRejectsEmptyFile() {
        MockMultipartFile empty = new MockMultipartFile("file", "x.png", "image/png", new byte[0]);

        assertThatThrownBy(() -> provider.upload(empty, StorageBucket.COVERS))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("empty");
    }

    @Test
    void uploadRejectsNonImageForCoverBucket() {
        MockMultipartFile pdf = new MockMultipartFile("file", "doc.pdf", "application/pdf", "x".getBytes());

        assertThatThrownBy(() -> provider.upload(pdf, StorageBucket.COVERS))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("image");
    }

    @Test
    void uploadRejectsNonPdfForThesisBucket() {
        MockMultipartFile image = new MockMultipartFile("file", "capa.png", "image/png", "x".getBytes());

        assertThatThrownBy(() -> provider.upload(image, StorageBucket.THESES))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("PDF");
    }

    @Test
    void uploadRejectsSvgDisguisedAsImage() {
        // SVG carrega JavaScript (stored XSS). Mesmo rotulado "image/svg+xml"
        // (passava no startsWith("image/") antigo), os magic bytes não batem com
        // nenhum raster permitido → deve ser recusado.
        byte[] svg = "<svg xmlns=\"http://www.w3.org/2000/svg\"><script>alert(1)</script></svg>".getBytes();
        MockMultipartFile malicious = new MockMultipartFile("file", "logo.svg", "image/svg+xml", svg);

        assertThatThrownBy(() -> provider.upload(malicious, StorageBucket.COVERS))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("SVG");
    }

    @Test
    void uploadWrapsIoExceptionAsStorageException() throws Exception {
        MockMultipartFile cover = new MockMultipartFile("file", "capa.png", "image/png", PNG_BYTES);
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.failedFuture(new java.io.IOException("connection reset")));

        assertThatThrownBy(() -> provider.upload(cover, StorageBucket.COVERS))
                .isInstanceOf(StorageException.class)
                .cause().hasMessageContaining("connection reset");
    }

    /** A resposta começa e o corpo nunca termina: o prazo tem de valer mesmo assim. */
    @Test
    @Timeout(20)
    void uploadGivesUpWhenTheStorageStopsAnswering() throws Exception {
        SupabaseStorageProvider real = new SupabaseStorageProvider(Duration.ofSeconds(1), Duration.ofMillis(300),
                CircuitBreakerRegistry.ofDefaults());
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            ReflectionTestUtils.setField(real, "supabaseUrl", "http://127.0.0.1:" + server.getLocalPort());
            ReflectionTestUtils.setField(real, "supabaseKey", "service-role-key");
            ReflectionTestUtils.setField(real, "bucketAvatars", "avatars");
            CompletableFuture<Socket> connection = CompletableFuture.supplyAsync(() -> {
                try {
                    Socket socket = server.accept();
                    socket.getOutputStream().write(
                            "HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nabc".getBytes(StandardCharsets.US_ASCII));
                    socket.getOutputStream().flush();
                    return socket;
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });

            assertThatThrownBy(() -> real.upload(
                    new MockMultipartFile("file", "photo.png", "image/png", PNG_BYTES), StorageBucket.AVATARS))
                    .isInstanceOf(StorageException.class)
                    .cause().hasMessageContaining("did not answer");
            connection.join().close();
        }
    }

    @Test
    void deleteRemovesAFileCreatedByUpload() throws Exception {
        stubResponse(200, "");
        String url = provider.upload(
                new MockMultipartFile("file", "minha foto.png", "image/png", PNG_BYTES), StorageBucket.AVATARS);
        httpClientAnswersAgain();

        provider.delete(url, StorageBucket.AVATARS);

        ArgumentCaptor<HttpRequest> request = ArgumentCaptor.forClass(HttpRequest.class);
        verify(httpClient).sendAsync(request.capture(), any(HttpResponse.BodyHandler.class));
        assertThat(request.getValue().method()).isEqualTo("DELETE");
        assertThat(request.getValue().uri().toString()).isEqualTo(url.replace("/object/public/", "/object/"));
    }

    @Test
    void deleteReportsAFailure() throws Exception {
        stubResponse(500, "internal error");

        assertThatThrownBy(() -> provider.delete(OWN_FILE, StorageBucket.AVATARS))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("500");
    }

    /** Antes de agosto de 2026 o nome original ia inteiro para o storage, codificado no endereço. */
    @ParameterizedTest
    @CsvSource({
            "logo.png, logo.png",
            "Foto%20Jo%C3%A3o%20%281%29.png, Foto%20Jo%C3%A3o%20%281%29.png",
            "Foto João.png, Foto%20Jo%C3%A3o.png",
            "a+b.png, a%2Bb.png",
            "100%25.png, 100%25.png"})
    void deleteRemovesAFileWithAnOldName(String inTheAddress, String requested) throws Exception {
        stubResponse(200, "");

        provider.delete(FOLDER + inTheAddress, StorageBucket.AVATARS);

        ArgumentCaptor<HttpRequest> request = ArgumentCaptor.forClass(HttpRequest.class);
        verify(httpClient).sendAsync(request.capture(), any(HttpResponse.BodyHandler.class));
        assertThat(request.getValue().uri().toString())
                .isEqualTo("http://supabase.test/storage/v1/object/avatars/avatars/" + requested);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {
            "https://i.pravatar.cc/150?img=3",
            "http://supabase.test.other.test/storage/v1/object/public/avatars/avatars/" + OWN_NAME,
            "http://other.test/storage/v1/object/public/avatars/avatars/" + OWN_NAME})
    void deleteIgnoresAnAddressOutsideTheStorage(String url) {
        provider.delete(url, StorageBucket.AVATARS);

        verifyNoInteractions(httpClient);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            FOLDER,
            FOLDER + "..",
            FOLDER + "%2E%2E",
            FOLDER + "../covers/" + OWN_NAME,
            FOLDER + "..%2Fcovers%2Fphoto.png",
            FOLDER + "sub/photo.png",
            FOLDER + "sub%5Cphoto.png",
            FOLDER + "photo.png?version=2",
            FOLDER + "photo.png#top",
            FOLDER + "photo%00.png",
            FOLDER + "photo%FF.png",
            FOLDER + "100%.png",
            "https://SUPABASE.test/storage/v1/object/public/avatars/avatars/" + OWN_NAME,
            "http://supabase.test/storage/v1/object/public/covers/covers/" + OWN_NAME})
    void deleteReportsAnAddressOfTheStorageItCannotRecognise(String url) {
        assertThatThrownBy(() -> provider.delete(url, StorageBucket.AVATARS)).isInstanceOf(StorageException.class);

        verifyNoInteractions(httpClient);
    }

    /** O arquivo já não está lá: é o que a remoção queria. */
    @Test
    void deleteAcceptsAFileThatIsAlreadyGone() throws Exception {
        stubResponse(400, "{\"statusCode\":\"404\",\"error\":\"not_found\",\"message\":\"Object not found\"}");

        assertThatCode(() -> provider.delete(OWN_FILE, StorageBucket.AVATARS)).doesNotThrowAnyException();
    }

    private void assertSent(byte[] received, StorageBucket bucket, String type, byte[] sent) throws Exception {
        stubResponse(200, "");

        provider.upload(new MockMultipartFile("file", "file", null, received), bucket);

        ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(httpClient).sendAsync(captor.capture(), any(HttpResponse.BodyHandler.class));
        HttpRequest request = captor.getValue();
        assertThat(request.headers().firstValue("Content-Type")).contains(type);
        assertThat(request.bodyPublisher().orElseThrow().contentLength()).isEqualTo(sent.length);
        HttpResponse.BodySubscriber<byte[]> body = HttpResponse.BodySubscribers.ofByteArray();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                body.onSubscribe(subscription);
            }

            @Override
            public void onNext(ByteBuffer item) {
                body.onNext(List.of(item));
            }

            @Override
            public void onError(Throwable error) {
                body.onError(error);
            }

            @Override
            public void onComplete() {
                body.onComplete();
            }
        });
        assertThat(body.getBody().toCompletableFuture().join()).isEqualTo(sent);
    }

    private void httpClientAnswersAgain() throws Exception {
        org.mockito.Mockito.reset(httpClient);
        stubResponse(200, "");
    }

    @SuppressWarnings("unchecked")
    private void stubResponse(int statusCode, String body) throws Exception {
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(statusCode);
        when(response.body()).thenReturn(body);
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.completedFuture(response));
    }
}
