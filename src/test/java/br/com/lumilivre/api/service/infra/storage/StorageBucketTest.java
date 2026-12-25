package br.com.lumilivre.api.service.infra.storage;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class StorageBucketTest {

    @Test
    void folderReturnsCanonicalName() {
        assertThat(StorageBucket.COVERS.folder()).isEqualTo("covers");
        assertThat(StorageBucket.THESES.folder()).isEqualTo("theses");
        assertThat(StorageBucket.AVATARS.folder()).isEqualTo("avatars");
    }
}
