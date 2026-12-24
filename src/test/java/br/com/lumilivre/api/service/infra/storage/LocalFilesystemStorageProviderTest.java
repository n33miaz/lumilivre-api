package br.com.lumilivre.api.service.infra.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

class LocalFilesystemStorageProviderTest {

    @TempDir
    Path tempDir;

    private LocalFilesystemStorageProvider provider;

    @BeforeEach
    void setUp() {
        provider = new LocalFilesystemStorageProvider();
        ReflectionTestUtils.setField(provider, "baseDir", tempDir.toString());
        ReflectionTestUtils.setField(provider, "publicUrl", "http://localhost:8080/storage");
    }

    @Test
    void uploadWritesFileToBucketFolderAndReturnsPublicUrl() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", "capa.png", "image/png", TestPictures.image("png"));

        String url = provider.upload(file, StorageBucket.COVERS);

        assertThat(url).startsWith("http://localhost:8080/storage/covers/");
        assertThat(url).endsWith("_capa.png");

        // Verifica arquivo no disco
        Path bucketDir = tempDir.resolve("covers");
        assertThat(Files.list(bucketDir).count()).isEqualTo(1);
    }

    @Test
    void uploadStoresOnlyThePicture() throws Exception {
        byte[] photo = TestPictures.jpegWith(TestPictures.segment(0xFE, "note".getBytes()));

        provider.upload(new MockMultipartFile("file", "photo.jpg", "image/jpeg", photo), StorageBucket.AVATARS);

        assertThat(storedIn("avatars")).isEqualTo(TestPictures.image("jpg"));
    }

    @Test
    void uploadRejectsACutPictureAndStoresNothing() throws Exception {
        byte[] cut = Arrays.copyOf(TestPictures.image("jpg"), 200);

        assertThatThrownBy(() -> provider.upload(
                new MockMultipartFile("file", "photo.jpg", "image/jpeg", cut), StorageBucket.AVATARS))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("image");

        try (var files = Files.walk(tempDir)) {
            assertThat(files.filter(Files::isRegularFile)).isEmpty();
        }
    }

    @Test
    void uploadStoresAThesisAsSent() throws Exception {
        byte[] pdf = "%PDF-1.7 content".getBytes();

        provider.upload(new MockMultipartFile("file", "tcc.pdf", "application/pdf", pdf), StorageBucket.THESES);

        assertThat(storedIn("theses")).isEqualTo(pdf);
    }

    @Test
    void uploadRejectsEmptyFile() {
        MockMultipartFile empty = new MockMultipartFile("file", "x.png", "image/png", new byte[0]);
        assertThatThrownBy(() -> provider.upload(empty, StorageBucket.AVATARS))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("empty");
    }

    /** A mesma conferência do provider remoto. */
    @Test
    void uploadRejectsATypeThatIsNotAccepted() throws Exception {
        assertThatThrownBy(() -> provider.upload(
                new MockMultipartFile("file", "logo.png", "image/png", "<svg/>".getBytes()), StorageBucket.COVERS))
                .isInstanceOf(StorageException.class)
                .hasMessage("Only raster image files (PNG, JPEG, WEBP, GIF) are allowed. SVG is not accepted.");
        assertThatThrownBy(() -> provider.upload(
                new MockMultipartFile("file", "tcc.pdf", "application/pdf", TestPictures.image("png")),
                StorageBucket.THESES))
                .isInstanceOf(StorageException.class)
                .hasMessage("Only PDF files are allowed for documents.");

        try (var files = Files.walk(tempDir)) {
            assertThat(files.filter(Files::isRegularFile)).isEmpty();
        }
    }

    @Test
    void uploadSanitizesObjectName() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", "arquivo com espaço & símbolos.pdf", "application/pdf", "%PDF-1.7".getBytes());

        String url = provider.upload(file, StorageBucket.THESES);

        assertThat(url).contains("/theses/");
        assertThat(url).doesNotContain(" ");
        assertThat(url).doesNotContain("&");
    }

    @Test
    void deleteRemovesNewAndOldNames() throws Exception {
        String url = provider.upload(new MockMultipartFile(
                "file", "photo.png", "image/png", TestPictures.image("png")), StorageBucket.AVATARS);
        Files.writeString(tempDir.resolve("avatars").resolve("minha foto+1.png"), "x");

        provider.delete(url, StorageBucket.AVATARS);
        provider.delete("http://localhost:8080/storage/avatars/minha%20foto%2B1.png", StorageBucket.AVATARS);

        assertThat(tempDir.resolve("avatars")).isEmptyDirectory();
    }

    @Test
    void deleteNeverLeavesTheFolderOfTheBucket() throws Exception {
        Files.createDirectories(tempDir.resolve("avatars"));
        Path outside = Files.writeString(tempDir.resolve("private.png"), "x");

        for (String name : List.of("../private.png", "..%2Fprivate.png", "%2e%2e%2fprivate.png", "..")) {
            assertThatThrownBy(() -> provider.delete(
                    "http://localhost:8080/storage/avatars/" + name, StorageBucket.AVATARS))
                    .isInstanceOf(StorageException.class);
        }
        provider.delete("http://other.test/storage/avatars/private.png", StorageBucket.AVATARS);

        assertThat(outside).exists();
    }

    @Test
    void nameIsLocal() {
        assertThat(provider.name()).isEqualTo("local");
    }

    private byte[] storedIn(String folder) throws Exception {
        try (var files = Files.list(tempDir.resolve(folder))) {
            return Files.readAllBytes(files.findFirst().orElseThrow());
        }
    }
}
