package dev.agentworkbench.service;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.exception.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class AiRuntimeClient {
    private final RestClient client;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private final String baseUrl;
    private final String apiKey;

    public AiRuntimeClient(
            RestClient.Builder builder,
            @Value("${ai-runtime.base-url}") String baseUrl,
            @Value("${ai-runtime.internal-api-key}") String apiKey,
            ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey;
        this.client = builder.baseUrl(this.baseUrl)
                .defaultHeader("X-Internal-Api-Key", apiKey)
                .build();
    }

    public Map<String, Object> startRun(Map<String, Object> request) {
        return postJson("/internal/runs", request);
    }

    public Map<String, Object> decideApproval(String runId, String approvalId, Map<String, Object> decision) {
        return postJson("/internal/runs/" + encode(runId) + "/approvals/" + encode(approvalId), decision);
    }

    public Map<String, Object> getRun(String runId, String tenantId) {
        return client.get()
                .uri(uri -> uri.path("/internal/runs/{runId}").queryParam("tenant_id", tenantId).build(runId))
                .retrieve()
                .body(new ParameterizedTypeReference<>() {});
    }

    /**
     * Opens a real-time Server-Sent Events stream from the Python Execution Plane.
     */
    public InputStream openRunStream(String runId, String tenantId) throws IOException, InterruptedException {
        URI uri = URI.create(baseUrl + "/internal/runs/" + encode(runId) + "/stream?tenant_id=" + encode(tenantId));
        HttpRequest request = HttpRequest.newBuilder(uri)
                .header("X-Internal-Api-Key", apiKey)
                .header("Accept", MediaType.TEXT_EVENT_STREAM_VALUE)
                .GET()
                .build();
        HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            try (InputStream body = response.body()) {
                String msg = body != null ? new String(body.readAllBytes(), StandardCharsets.UTF_8) : "";
                throw new ApiException(HttpStatus.BAD_GATEWAY, "runtime_stream_error",
                        "AI Runtime stream returned HTTP " + response.statusCode() + ": " + msg);
            }
        }
        return response.body();
    }

    public List<Map<String, Object>> getMessages(String sessionId, String workspaceId, String tenantId) {
        return client.get()
                .uri(uri -> uri.path("/internal/sessions/{sessionId}/messages")
                        .queryParam("workspace_id", workspaceId)
                        .queryParam("tenant_id", tenantId)
                        .build(sessionId))
                .retrieve()
                .body(new ParameterizedTypeReference<>() {});
    }

    public List<Map<String, Object>> listFiles(String workspaceId, String path, String tenantId) {
        return client.get()
                .uri(uri -> uri.path("/internal/workspaces/{workspaceId}/files")
                        .queryParam("tenant_id", tenantId)
                        .queryParam("path", path)
                        .build(workspaceId))
                .retrieve()
                .body(new ParameterizedTypeReference<>() {});
    }

    public Map<String, Object> readFile(String workspaceId, String path, String tenantId) {
        return client.get()
                .uri(uri -> uri.path("/internal/workspaces/{workspaceId}/file")
                        .queryParam("tenant_id", tenantId)
                        .queryParam("path", path)
                        .build(workspaceId))
                .retrieve()
                .body(new ParameterizedTypeReference<>() {});
    }

    public Map<String, Object> models() {
        return client.get().uri("/internal/models").retrieve()
                .body(new ParameterizedTypeReference<>() {});
    }

    public void syncSkillBestEffort(String tenantId, Map<String, Object> skillPayload) {
        try {
            postJson("/internal/skills?tenant_id=" + encode(tenantId), skillPayload);
        } catch (RuntimeException ignored) {
            // Skills are also injected per-run; best-effort hot sync avoids failing CRUD if runtime restarts.
        }
    }

    public void deleteSkillBestEffort(String tenantId, String slug) {
        try {
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create(baseUrl + "/internal/skills/" + encode(slug) + "?tenant_id=" + encode(tenantId)))
                    .header("X-Internal-Api-Key", apiKey)
                    .DELETE()
                    .build();
            httpClient.send(request, HttpResponse.BodyHandlers.discarding());
        } catch (Exception ignored) {
            // Best-effort hot sync
        }
    }

    private String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private String serialize(Map<String, Object> payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException error) {
            throw new IllegalArgumentException("Could not serialize internal AI request", error);
        }
    }

    private Map<String, Object> postJson(String path, Map<String, Object> payload) {
        String json = serialize(payload);
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("X-Internal-Api-Key", apiKey)
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new ApiException(HttpStatus.BAD_GATEWAY, "runtime_error",
                        "AI Runtime returned HTTP " + response.statusCode() + ": " + response.body());
            }
            return objectMapper.readValue(response.body(), new TypeReference<>() {});
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new ApiException(HttpStatus.BAD_GATEWAY, "runtime_interrupted", "AI Runtime request was interrupted", error);
        } catch (IOException error) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "runtime_unreachable", "Could not reach AI Runtime", error);
        }
    }
}
