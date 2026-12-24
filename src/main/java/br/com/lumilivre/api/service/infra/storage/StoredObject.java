package br.com.lumilivre.api.service.infra.storage;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/** Nome dos arquivos gravados pelos providers: {@code <uuid>_<nome original>}. */
final class StoredObject {

    /** Sem separador de pasta, caractere de controle ou byte que não era UTF-8. */
    private static final Pattern NAME = Pattern.compile("[^/\\\\\\p{Cntrl}\uFFFD]+");

    /** Um trecho só de endereço, sem consulta nem âncora. */
    private static final Pattern SEGMENT = Pattern.compile("[^/?#]+");

    private StoredObject() {
    }

    static String newName(String originalFileName) {
        String original = originalFileName == null || originalFileName.isEmpty() ? "upload" : originalFileName;
        return UUID.randomUUID() + "_" + original.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    /**
     * Nome, já decodificado, do arquivo que está direto na pasta {@code folderUrl}.
     * Vale o formato atual e o anterior a agosto de 2026, com o nome original
     * codificado no endereço.
     *
     * @return vazio quando {@code url} está fora de {@code storageUrl}
     * @throws StorageException quando o endereço é do storage, mas não aponta um
     *                          arquivo dessa pasta
     */
    static Optional<String> nameIn(String url, String folderUrl, String storageUrl) {
        if (url == null || !withoutScheme(url).startsWith(withoutScheme(storageUrl))) {
            return Optional.empty();
        }
        if (!url.startsWith(folderUrl)) {
            throw unrecognised();
        }
        String name = decode(url.substring(folderUrl.length()));
        if (name.equals(".") || name.equals("..") || !NAME.matcher(name).matches()) {
            throw unrecognised();
        }
        return Optional.of(name);
    }

    /** Um nome decodificado de volta a um único trecho de endereço. */
    static String encode(String name) {
        return URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String decode(String segment) {
        if (!SEGMENT.matcher(segment).matches()) {
            throw unrecognised();
        }
        try {
            // Num endereço o "+" é literal; o URLDecoder leria um espaço.
            return URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw unrecognised();
        }
    }

    private static String withoutScheme(String url) {
        return url.strip().toLowerCase(Locale.ROOT).replaceFirst("^https?://", "");
    }

    private static StorageException unrecognised() {
        return new StorageException("The address belongs to the storage, but not to a file of this folder.");
    }
}
