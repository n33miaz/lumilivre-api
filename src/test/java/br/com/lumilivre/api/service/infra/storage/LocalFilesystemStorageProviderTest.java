package br.com.lumilivre.api.service.infra.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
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
                "file", "capa.png", "image/png", "fake-bytes".getBytes());

        String url = provider.upload(file, StorageBucket.COVERS);

        assertThat(url).startsWith("http://localhost:8080/storage/covers/");
        assertThat(url).endsWith("_capa.png");

        // Verifica arquivo no disco
        Path bucketDir = tempDir.resolve("covers");
        assertThat(Files.list(bucketDir).count()).isEqualTo(1);
    }

    @Test
    void uploadRejectsEmptyFile() {
        MockMultipartFile empty = new MockMultipartFile("file", "x.png", "image/png", new byte[0]);
        assertThatThrownBy(() -> provider.upload(empty, StorageBucket.AVATARS))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("empty");
    }

    @Test
    void uploadSanitizesObjectName() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", "arquivo com espaço & símbolos.pdf", "application/pdf", "x".getBytes());

        String url = provider.upload(file, StorageBucket.THESES);

        assertThat(url).contains("/theses/");
        assertThat(url).doesNotContain(" ");
        assertThat(url).doesNotContain("&");
    }

    @Test
    void deleteRemovesNewAndOldNames() throws Exception {
        String url = provider.upload(new MockMultipartFile(
                "file", "photo.png", "image/png", "x".getBytes()), StorageBucket.AVATARS);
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
}
