package br.com.lumilivre.api.service.infra.storage;

import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Nome dos arquivos gravados pelos providers: {@code <uuid>_<nome original>}. O
 * prefixo é o que permite reconhecer depois um arquivo criado por este serviço.
 */
final class StoredObject {

    private static final Pattern NAME = Pattern.compile(
            "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}_[A-Za-z0-9._-]+");

    private StoredObject() {
    }

    static String newName(String originalFileName) {
        String original = originalFileName == null || originalFileName.isEmpty() ? "upload" : originalFileName;
        return UUID.randomUUID() + "_" + original.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    /** Nome do arquivo quando {@code url} está direto sob {@code baseUrl} e segue o formato acima. */
    static Optional<String> nameIn(String url, String baseUrl) {
        if (url == null || !url.startsWith(baseUrl)) {
            return Optional.empty();
        }
        String name = url.substring(baseUrl.length());
        return NAME.matcher(name).matches() ? Optional.of(name) : Optional.empty();
    }
}
