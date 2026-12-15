package com.anveshak.service;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class SupabaseFileStoreService implements FileStorageService {
    @Value("${supabase.url}")
    private String supabaseUrl;
    @Value("${supabase.service-role-key}")
    private String serviceRoleKey;
    @Value("${supabase.bucket-name}")
    private String bucketName;

    private final RestTemplate restTemplate;

    @Override
    public String upload(MultipartFile file) throws IOException {
        // Never overwrite a user-provided filename (possibly another user's PDF).
        String key = "papers/" + UUID.randomUUID() + ".pdf";
        HttpHeaders headers = headers();
        headers.setContentType(MediaType.APPLICATION_PDF);
        byte[] bytes = file.getBytes();
        exchange(key, HttpMethod.POST, new HttpEntity<>(bytes, headers), Void.class);
        return key;
    }

    @Override
    public InputStream download(String key) {
        byte[] bytes = exchange(key, HttpMethod.GET, new HttpEntity<>(headers()), byte[].class);
        if (bytes == null || bytes.length == 0) {
            throw unavailable();
        }
        return new ByteArrayInputStream(bytes);
    }

    @Override
    public void delete(String key) {
        exchange(key, HttpMethod.DELETE, new HttpEntity<>(headers()), Void.class);
    }

    private HttpHeaders headers() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(serviceRoleKey);
        headers.set("apikey", serviceRoleKey);
        return headers;
    }

    private <T> T exchange(String key, HttpMethod method, HttpEntity<?> request, Class<T> type) {
        try {
            return restTemplate.exchange(supabaseUrl + "/storage/v1/object/" + bucketName + "/" + key,
                    method, request, type).getBody();
        } catch (RestClientException e) {
            throw unavailable();
        }
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "PDF storage is unavailable");
    }
}
