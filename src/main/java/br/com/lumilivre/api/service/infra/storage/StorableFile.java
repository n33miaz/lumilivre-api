package br.com.lumilivre.api.service.infra.storage;

import java.io.IOException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.multipart.MultipartFile;

/**
 * Arquivo conferido e pronto para gravar, igual para todos os providers. Aqui fica
 * tudo o que depende só do arquivo; uma recusa não diz nada sobre o storage.
 */
record StorableFile(byte[] content, String contentType) {

    private static final Logger log = LoggerFactory.getLogger(StorableFile.class);

    /**
     * O motivo da recusa vai para o log aqui, para valer com qualquer chamador. Só o
     * bucket e o motivo: o nome e o conteúdo do arquivo podem identificar uma pessoa.
     *
     * @throws StorageException com o motivo, quando o arquivo é recusado.
     */
    static StorableFile of(MultipartFile file, StorageBucket bucket) {
        try {
            return check(file, bucket);
        } catch (StorageException e) {
            log.warn("File refused: bucket={}, reason={}", bucket, e.getMessage());
            throw e;
        }
    }

    private static StorableFile check(MultipartFile file, StorageBucket bucket) {
        if (file == null || file.isEmpty()) {
            throw new StorageException("The file is empty.");
        }
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new StorageException("Could not read the uploaded file.", e);
        }
        String contentType = validateAndDetect(bytes, bucket);
        return new StorableFile(PictureOnly.of(bytes, bucket), contentType);
    }

    /**
     * Valida o arquivo pelo seu conteudo real (magic bytes) contra uma
     * allowlist por bucket e devolve o Content-Type seguro a ser gravado.
     * Imagens: apenas raster (PNG/JPEG/WEBP/GIF) — SVG e explicitamente recusado
     * pois pode carregar JavaScript (stored XSS). Documentos: apenas PDF.
     */
    private static String validateAndDetect(byte[] bytes, StorageBucket bucket) {
        String sniffed = sniffContentType(bytes);
        switch (bucket) {
            case COVERS, AVATARS -> {
                if (sniffed == null || !sniffed.startsWith("image/")) {
                    throw new StorageException(
                            "Only raster image files (PNG, JPEG, WEBP, GIF) are allowed. SVG is not accepted.");
                }
                return sniffed;
            }
            case THESES -> {
                if (!"application/pdf".equals(sniffed)) {
                    throw new StorageException("Only PDF files are allowed for documents.");
                }
                return sniffed;
            }
            default -> throw new StorageException("Unsupported storage bucket.");
        }
    }

    /** Detecta o tipo por assinatura de bytes; null se nao reconhecido/permitido. */
    private static String sniffContentType(byte[] b) {
        if (b.length >= 8 && (b[0] & 0xFF) == 0x89 && b[1] == 0x50 && b[2] == 0x4E && b[3] == 0x47
                && b[4] == 0x0D && b[5] == 0x0A && b[6] == 0x1A && b[7] == 0x0A) {
            return "image/png";
        }
        if (b.length >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        if (b.length >= 6 && b[0] == 0x47 && b[1] == 0x49 && b[2] == 0x46 && b[3] == 0x38
                && (b[4] == 0x37 || b[4] == 0x39) && b[5] == 0x61) {
            return "image/gif";
        }
        if (b.length >= 12 && b[0] == 0x52 && b[1] == 0x49 && b[2] == 0x46 && b[3] == 0x46
                && b[8] == 0x57 && b[9] == 0x45 && b[10] == 0x42 && b[11] == 0x50) {
            return "image/webp";
        }
        if (b.length >= 5 && b[0] == 0x25 && b[1] == 0x50 && b[2] == 0x44 && b[3] == 0x46 && b[4] == 0x2D) {
            return "application/pdf";
        }
        return null;
    }
}
