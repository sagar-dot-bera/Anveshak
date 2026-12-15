package com.anveshak.client;

import com.anveshak.DTOs.EmbedRequest;
import com.anveshak.DTOs.EmbedResponse;
import com.anveshak.Exception.EmbeddingServiceException;
import com.anveshak.config.CacheConfiguration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

@Component
public class EmbeddingServiceClient {
    private static final int DIMENSION = 384;
    public static final int BATCH_SIZE = 16;

    private final RestTemplate restTemplate;
    private final String url;

    public EmbeddingServiceClient(@Value("${embedding.service.url:http://localhost:8001}") String url) {
        this.url = url;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(30));
        this.restTemplate = new RestTemplate(factory);
    }

    @Cacheable(cacheNames = CacheConfiguration.QUERY_EMBEDDINGS, sync = true)
    public float[] getQueryEmbedding(String query) {
        if (query == null || query.isBlank() || query.length() > 4_000) {
            throw new IllegalArgumentException("Query must contain between 1 and 4000 characters");
        }
        return vector(post("/embed", new EmbedRequest(query), EmbedResponse.class, true));
    }

    public float[] getDocumentEmbedding(String title, String abstractText) {
        return vector(post("/embed/document",
                new DocumentRequest(title, abstractText == null ? "" : abstractText),
                EmbedResponse.class, false));
    }

    public List<String> chunkPage(String text) {
        var response = post("/chunk", new EmbedRequest(text), PageChunks.class, false);
        if (response.chunks() == null || response.chunks().isEmpty()
                || response.chunks().stream().anyMatch(chunk -> chunk == null || chunk.isBlank())) {
            throw invalidResponse();
        }
        return response.chunks();
    }

    public List<float[]> embedBatch(List<String> texts) {
        if (texts.isEmpty() || texts.size() > BATCH_SIZE) {
            throw new IllegalArgumentException("Invalid embedding batch size");
        }
        var response = post("/embed/batch", new BatchRequest(texts), BatchResponse.class, false);
        if (response.items() == null || response.items().size() != texts.size()) {
            throw invalidResponse();
        }
        List<float[]> vectors = new ArrayList<>(texts.size());
        for (int i = 0; i < texts.size(); i++) {
            var item = response.items().get(i);
            if (item == null || item.index() == null || item.index() != i) {
                throw invalidResponse();
            }
            vectors.add(vector(new EmbedResponse(item.embedding(), item.dimension())));
        }
        return vectors;
    }

    private <T> T post(String path, Object request, Class<T> responseType, boolean query) {
        try {
            T response = restTemplate.postForObject(url + path, request, responseType);
            if (response == null) {
                throw invalidResponse();
            }
            return response;
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 422) {
                if (query) {
                    throw new IllegalArgumentException("Query exceeds the embedding model input limit");
                }
                throw new EmbeddingServiceException("Encoder rejected document input");
            }
            throw new EmbeddingServiceException("Encoder request failed");
        } catch (RestClientException e) {
            throw new EmbeddingServiceException("Encoder request failed");
        }
    }

    private static float[] vector(EmbedResponse response) {
        if (response.dimension() != DIMENSION || response.embedding() == null
                || response.embedding().size() != DIMENSION) {
            throw invalidResponse();
        }
        float[] result = new float[DIMENSION];
        double normSquared = 0;
        for (int i = 0; i < DIMENSION; i++) {
            Float value = response.embedding().get(i);
            if (value == null || !Float.isFinite(value)) {
                throw invalidResponse();
            }
            result[i] = value;
            normSquared += (double) value * value;
        }
        if (Math.abs(normSquared - 1) > 1e-3) {
            throw invalidResponse();
        }
        return result;
    }

    private static EmbeddingServiceException invalidResponse() {
        return new EmbeddingServiceException("Invalid encoder response");
    }

    private record DocumentRequest(String title, String abstractText) {}
    private record PageChunks(List<String> chunks) {}
    private record BatchRequest(List<String> texts) {}
    private record BatchItem(Integer index, List<Float> embedding, int dimension) {}
    private record BatchResponse(List<BatchItem> items) {}
}
