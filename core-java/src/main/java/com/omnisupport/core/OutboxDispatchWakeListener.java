package com.omnisupport.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

@Component
public class OutboxDispatchWakeListener {

    private static final Logger logger = LoggerFactory.getLogger(OutboxDispatchWakeListener.class);

    private final HttpClient httpClient;
    private final URI wakeUri;
    private final String workerApiKey;

    public OutboxDispatchWakeListener(
            @Value("${omnisupport.worker.base-url:http://localhost:3001}") String workerBaseUrl,
            @Value("${omnisupport.worker.api-key}") String workerApiKey) {
        String baseUrl = workerBaseUrl.endsWith("/")
                ? workerBaseUrl.substring(0, workerBaseUrl.length() - 1)
                : workerBaseUrl;
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
        this.wakeUri = URI.create(baseUrl + "/internal/outbox/wake");
        this.workerApiKey = workerApiKey;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOutboxCreated(OutboxCreatedEvent event) {
        logger.info("outbox.created outboxId={} status={} createdAt={}",
                event.outboxId(), event.status(), event.createdAt());
        if (!"pending".equals(event.status())) return;
        if (workerApiKey.isBlank()) {
            logger.warn("outbox.wake_failed outboxId={} reason=worker_api_key_missing", event.outboxId());
            return;
        }

        HttpRequest request = HttpRequest.newBuilder(wakeUri)
                .timeout(Duration.ofSeconds(2))
                .header("content-type", "application/json")
                .header("x-worker-key", workerApiKey)
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"outboxId\":\"" + event.outboxId() + "\"}"))
                .build();
        try {
            HttpResponse<Void> response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                logger.warn("outbox.wake_failed outboxId={} workerStatus={}",
                        event.outboxId(), response.statusCode());
                return;
            }
            logger.info("outbox.wake_sent outboxId={} workerStatus={}",
                    event.outboxId(), response.statusCode());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            logger.warn("outbox.wake_failed outboxId={} reason=interrupted", event.outboxId());
        } catch (IOException | IllegalArgumentException exception) {
            logger.warn("outbox.wake_failed outboxId={} reason={}",
                    event.outboxId(), exception.getClass().getSimpleName());
        }
    }
}
