package br.com.lumilivre.api.service.infra.storage;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

/**
 * Implementação default do {@link StorageProvider}: Supabase Storage via REST.
 * Ativada quando {@code lumilivre.storage.provider=supabase} (default).
 * Mantém o circuit breaker {@code supabaseStorage} já configurado em
 * {@code application.properties}.
 */
@Component
@ConditionalOnProperty(name = "lumilivre.storage.provider", havingValue = "supabase", matchIfMissing = true)
public class SupabaseStorageProvider implements StorageProvider {

    private static final Logger log = LoggerFactory.getLogger(SupabaseStorageProvider.class);

    @Value("${supabase.url}")
    private String supabaseUrl;

    @Value("${supabase.service-role.key:${supabase.key}}")
    private String supabaseKey;

    @Value("${supabase.bucket.capas:covers}")
    private String bucketCapas;

    @Value("${supabase.bucket.tccs:theses}")
    private String bucketTccs;

    @Value("${supabase.bucket.avatars:avatars}")
    private String bucketAvatars;

    private final HttpClient client;
    private final Duration readTimeout;
    private final CircuitBreaker breaker;

    public SupabaseStorageProvider(
            @Value("${lumilivre.storage.connect-timeout:5s}") Duration connectTimeout,
            @Value("${lumilivre.storage.read-timeout:30s}") Duration readTimeout,
            CircuitBreakerRegistry breakers) {
        this.client = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
        this.readTimeout = readTimeout;
        this.breaker = breakers.circuitBreaker("supabaseStorage");
    }

    @Override
    public String name() {
        return "supabase";
    }

    /**
     * O arquivo é conferido antes de entrar no circuit breaker, que conta só o
     * pedido ao storage. O breaker é usado direto no código porque a anotação não
     * vale numa chamada a outro método do próprio objeto.
     */
    @Override
    public String upload(MultipartFile file, StorageBucket bucket) {
        StorableFile storable = StorableFile.of(file, bucket);
        // Só caracteres seguros em URL: o mesmo nome serve ao envio e ao endereço público.
        String objectName = StoredObject.newName(file.getOriginalFilename());
        try {
            breaker.executeRunnable(() -> store(storable, bucket, objectName));
        } catch (RuntimeException e) {
            log.error("Supabase Storage unavailable bucket={}: {}", bucket, e.getMessage());
            throw new StorageException("Storage service is temporarily unavailable. Try again.", e);
        }
        return publicFolderUrl(bucket) + objectName;
    }

    private void store(StorableFile file, StorageBucket bucket, String objectName) {
        HttpResponse<String> response = send(request(bucket, objectName)
                .header("Content-Type", file.contentType())
                .header("X-Content-Type-Options", "nosniff")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(file.content()))
                .build());

        if (response.statusCode() != 200 && response.statusCode() != 201) {
            throw new StorageException("Supabase upload failed: " + response.statusCode() + " - " + response.body());
        }
    }

    /** Fora do circuit breaker: falha de limpeza não pode suspender os envios. */
    @Override
    public void delete(String url, StorageBucket bucket) {
        String objectName = StoredObject.nameIn(url, publicFolderUrl(bucket), supabaseUrl + "/").orElse(null);
        if (objectName == null) {
            return;
        }
        HttpResponse<String> response = send(request(bucket, StoredObject.encode(objectName)).DELETE().build());
        // Um arquivo que já não existe chega ao mesmo resultado da remoção.
        if (response.statusCode() / 100 != 2 && !response.body().contains("Object not found")) {
            throw new StorageException("Supabase removal failed: " + response.statusCode() + " - " + response.body());
        }
    }

    private HttpRequest.Builder request(StorageBucket bucket, String objectName) {
        return HttpRequest.newBuilder()
                .uri(URI.create(supabaseUrl + "/storage/v1/object/" + bucketName(bucket) + "/"
                        + bucket.folder() + "/" + objectName))
                .header("apikey", supabaseKey)
                .header("Authorization", "Bearer " + supabaseKey);
    }

    private String publicFolderUrl(StorageBucket bucket) {
        return supabaseUrl + "/storage/v1/object/public/" + bucketName(bucket) + "/" + bucket.folder() + "/";
    }

    /**
     * O prazo cobre a resposta inteira. O {@code timeout} do {@link HttpRequest}
     * só vai até os cabeçalhos: um corpo que nunca termina prenderia a thread.
     */
    private HttpResponse<String> send(HttpRequest request) {
        CompletableFuture<HttpResponse<String>> pending =
                client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            return pending.get(readTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            pending.cancel(true);
            throw new StorageException("Supabase did not answer within " + readTimeout, e);
        } catch (ExecutionException e) {
            throw new StorageException("Supabase request error: " + e.getCause().getMessage(), e.getCause());
        } catch (InterruptedException e) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new StorageException("Supabase request interrupted", e);
        }
    }

    private String bucketName(StorageBucket bucket) {
        return switch (bucket) {
            case COVERS -> bucketCapas;
            case THESES -> bucketTccs;
            case AVATARS -> bucketAvatars;
        };
    }
}
