package br.com.lumilivre.api.service.infra.storage;

/**
 * Buckets lógicos suportados pelo {@link StorageProvider}. Cada implementação
 * mapeia esse enum para o nome físico do bucket no provider (Supabase, S3, MinIO,
 * filesystem local, etc.). Mantém o domínio livre de strings mágicas.
 */
public enum StorageBucket {
    COVERS("covers"),
    THESES("theses"),
    AVATARS("avatars");

    private final String folder;

    StorageBucket(String folder) {
        this.folder = folder;
    }

    /** Nome do diretório/objeto-prefixo associado ao bucket. */
    public String folder() {
        return folder;
    }
}
