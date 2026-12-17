package dev.agentworkbench.service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Relays Server-Sent Events from the Python Execution Plane to browser clients in real time
 * and triggers exact billing settlement or reservation release upon terminal events.
 */
@Service
public class RunStreamService {
    private static final Logger log = LoggerFactory.getLogger(RunStreamService.class);
    private static final long SSE_TIMEOUT_MS = 10 * 60 * 1000L;

    private final AiRuntimeClient aiRuntimeClient;
    private final BillingService billingService;
    private final ObjectMapper objectMapper;
    private final ExecutorService streamExecutor = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "sse-relay");
        thread.setDaemon(true);
        return thread;
    });

    public RunStreamService(
            AiRuntimeClient aiRuntimeClient,
            BillingService billingService,
            ObjectMapper objectMapper) {
        this.aiRuntimeClient = aiRuntimeClient;
        this.billingService = billingService;
        this.objectMapper = objectMapper;
    }

    @PreDestroy
    public void shutdown() {
        streamExecutor.shutdownNow();
    }

    public SseEmitter streamRun(String runId, String tenantId, String userId) {
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        AtomicBoolean closed = new AtomicBoolean(false);
        emitter.onCompletion(() -> closed.set(true));
        emitter.onTimeout(() -> {
            closed.set(true);
            emitter.complete();
        });
        emitter.onError(err -> closed.set(true));

        streamExecutor.submit(() -> relayLoop(runId, tenantId, userId, emitter, closed));
        return emitter;
    }

    private void relayLoop(
            String runId, String tenantId, String userId, SseEmitter emitter, AtomicBoolean closed) {
        try (InputStream stream = aiRuntimeClient.openRunStream(runId, tenantId);
             BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {

            String eventName = null;
            StringBuilder dataBuffer = new StringBuilder();
            String line;

            while (!closed.get() && (line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    if (dataBuffer.length() > 0) {
                        String effectiveEvent = eventName != null ? eventName : "message";
                        String payload = dataBuffer.toString();
                        boolean terminal = handleAndForward(
                                runId, tenantId, userId, emitter, effectiveEvent, payload);
                        eventName = null;
                        dataBuffer.setLength(0);
                        if (terminal) {
                            break;
                        }
                    } else {
                        eventName = null;
                    }
                    continue;
                }
                if (line.startsWith(":")) {
                    // SSE heartbeat comment — forward keepalive if needed
                    continue;
                }
                if (line.startsWith("event:")) {
                    eventName = line.substring(6).trim();
                } else if (line.startsWith("data:")) {
                    if (dataBuffer.length() > 0) {
                        dataBuffer.append('\n');
                    }
                    String part = line.substring(5);
                    if (part.startsWith(" ")) {
                        part = part.substring(1);
                    }
                    dataBuffer.append(part);
                }
            }

            // Flush any trailing frame without final blank line
            if (!closed.get() && dataBuffer.length() > 0) {
                String effectiveEvent = eventName != null ? eventName : "message";
                handleAndForward(runId, tenantId, userId, emitter, effectiveEvent, dataBuffer.toString());
            }

            if (!closed.get()) {
                emitter.complete();
            }
        } catch (IOException | InterruptedException error) {
            if (error instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            if (!closed.get()) {
                log.debug("SSE relay ended for run {}: {}", runId, error.getMessage());
                try {
                    String errJson = objectMapper.writeValueAsString(Map.of(
                            "run_id", runId,
                            "status", "error",
                            "message", "Stream disconnected: " + error.getMessage()));
                    emitter.send(SseEmitter.event().name("error").data(errJson, MediaType.TEXT_PLAIN));
                    emitter.complete();
                } catch (Exception ignored) {
                    emitter.completeWithError(error);
                }
            }
        } catch (RuntimeException error) {
            if (!closed.get()) {
                log.warn("Unexpected SSE relay failure for run {}: {}", runId, error.getMessage());
                try {
                    String errJson = objectMapper.writeValueAsString(Map.of(
                            "run_id", runId,
                            "status", "error",
                            "message", error.getMessage() != null ? error.getMessage() : "Stream error"));
                    emitter.send(SseEmitter.event().name("error").data(errJson, MediaType.TEXT_PLAIN));
                    emitter.complete();
                } catch (Exception ignored) {
                    emitter.completeWithError(error);
                }
            }
        }
    }

    private boolean handleAndForward(
            String runId, String tenantId, String userId,
            SseEmitter emitter, String eventName, String payload) throws IOException {
        if ("done".equals(eventName) || "error".equals(eventName)) {
            Map<String, Object> parsed = parseJsonQuietly(payload);
            Map<String, Object> billingSnapshot = settleFromTerminalPayload(runId, tenantId, userId, eventName, parsed);
            if (parsed != null && billingSnapshot != null) {
                parsed.put("billing", billingSnapshot);
                String enriched = objectMapper.writeValueAsString(parsed);
                emitter.send(SseEmitter.event().name(eventName).data(enriched, MediaType.TEXT_PLAIN));
            } else {
                emitter.send(SseEmitter.event().name(eventName).data(payload, MediaType.TEXT_PLAIN));
            }
            return true;
        }

        emitter.send(SseEmitter.event().name(eventName).data(payload, MediaType.TEXT_PLAIN));
        return "approval_required".equals(eventName);
    }

    private Map<String, Object> settleFromTerminalPayload(
            String runId, String tenantId, String userId, String eventName, Map<String, Object> payload) {
        try {
            String status = payload != null && payload.get("status") != null
                    ? String.valueOf(payload.get("status"))
                    : ("error".equals(eventName) ? "failed" : "completed");

            if ("failed".equals(status) || "cancelled".equals(status) || "error".equals(eventName)) {
                billingService.release(tenantId, userId, runId, "run " + status);
            } else if ("completed".equals(status)) {
                Object rawUsage = payload != null ? payload.get("usage") : null;
                if (rawUsage instanceof Map<?, ?> usageMap) {
                    Map<String, Object> usage = new HashMap<>();
                    usageMap.forEach((k, v) -> usage.put(String.valueOf(k), v));
                    if (payload.get("served_provider") != null) {
                        usage.putIfAbsent("served_provider", payload.get("served_provider"));
                    }
                    if (payload.get("served_model") != null) {
                        usage.putIfAbsent("served_model", payload.get("served_model"));
                    }
                    billingService.settle(tenantId, userId, runId, usage);
                } else {
                    billingService.markReconciling(tenantId, userId, runId);
                }
            }
            return billingService.runBilling(tenantId, userId, runId);
        } catch (RuntimeException error) {
            log.warn("Real-time SSE billing settlement failed for run {}: {}", runId, error.getMessage());
            billingService.markReconciling(tenantId, userId, runId);
            return billingService.runBilling(tenantId, userId, runId);
        }
    }

    private Map<String, Object> parseJsonQuietly(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception ignored) {
            return null;
        }
    }
}
