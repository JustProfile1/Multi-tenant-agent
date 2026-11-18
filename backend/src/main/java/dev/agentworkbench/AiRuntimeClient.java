package dev.agentworkbench;

import java.util.List;
import java.util.Map;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class AiRuntimeClient {
    private final RestClient client;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .build();
    private final String baseUrl;
    private final String apiKey;

    public AiRuntimeClient(RestClient.Builder builder,
                           @Value("${ai-runtime.base-url}") String baseUrl,
                           @Value("${ai-runtime.internal-api-key}") String apiKey,
                           ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.baseUrl = baseUrl;
        this.apiKey = apiKey;
        this.client = builder.baseUrl(baseUrl)
                .defaultHeader("X-Internal-Api-Key", apiKey)
                .build();
    }

    public Map<String, Object> startRun(Map<String, Object> request) {
        return postJson("/internal/runs", request);
    }

    public Map<String, Object> decideApproval(String runId, String approvalId, Map<String, Object> decision) {
        return postJson("/internal/runs/" + runId + "/approvals/" + approvalId, decision);
    }

    public Map<String, Object> getRun(String runId, String tenantId) {
        return client.get().uri(uri -> uri.path("/internal/runs/{runId}")
                .queryParam("tenant_id", tenantId).build(runId)).retrieve()
                .body(new ParameterizedTypeReference<>() {});
    }

    public List<Map<String, Object>> getMessages(String sessionId, String workspaceId, String tenantId) {
        return client.get().uri(uri -> uri.path("/internal/sessions/{sessionId}/messages")
                .queryParam("workspace_id", workspaceId).queryParam("tenant_id", tenantId)
                .build(sessionId)).retrieve().body(new ParameterizedTypeReference<>() {});
    }

    public List<Map<String, Object>> listFiles(String workspaceId, String path, String tenantId) {
        return client.get().uri(uri -> uri.path("/internal/workspaces/{workspaceId}/files")
                .queryParam("tenant_id", tenantId).queryParam("path", path).build(workspaceId))
                .retrieve().body(new ParameterizedTypeReference<>() {});
    }

    public Map<String, Object> readFile(String workspaceId, String path, String tenantId) {
        return client.get().uri(uri -> uri.path("/internal/workspaces/{workspaceId}/file")
                .queryParam("tenant_id", tenantId).queryParam("path", path).build(workspaceId))
                .retrieve().body(new ParameterizedTypeReference<>() {});
    }

    public Map<String, Object> models() {
        return client.get().uri("/internal/models").retrieve()
                .body(new ParameterizedTypeReference<>() {});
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
                throw new IllegalStateException("AI Runtime returned HTTP " + response.statusCode() + ": " + response.body());
            }
            return objectMapper.readValue(response.body(), new TypeReference<>() {});
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("AI Runtime request was interrupted", error);
        } catch (java.io.IOException error) {
            throw new IllegalStateException("Could not call AI Runtime", error);
        }
    }
}
