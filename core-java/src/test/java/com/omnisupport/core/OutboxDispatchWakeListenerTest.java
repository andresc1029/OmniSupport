package com.omnisupport.core;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.event.TransactionPhase;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;

class OutboxDispatchWakeListenerTest {

    @Test
    void publishesWakeOnlyAfterTheCreatingTransactionCommits() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/outbox/wake", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
        });
        server.start();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(TestTransactionConfiguration.class);
            String workerUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            context.registerBean("outboxDispatchWakeListener", OutboxDispatchWakeListener.class,
                    () -> new OutboxDispatchWakeListener(workerUrl, "worker-key"));
            context.registerBean(PlatformTransactionManager.class, TestTransactionManager::new);
            context.refresh();

            TransactionTemplate transaction = new TransactionTemplate(
                    context.getBean(PlatformTransactionManager.class));
            transaction.execute(status -> {
                context.publishEvent(new OutboxCreatedEvent(
                        UUID.randomUUID(), "pending", "2026-12-13 21:00:00+00"));
                assertEquals(0, requests.get());
                return null;
            });

            assertEquals(1, requests.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void wakesWorkerForPendingOutboxAfterCommitEvent() throws Exception {
        UUID outboxId = UUID.randomUUID();
        AtomicReference<String> receivedKey = new AtomicReference<>();
        AtomicReference<String> receivedBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/outbox/wake", exchange -> {
            receivedKey.set(exchange.getRequestHeaders().getFirst("x-worker-key"));
            receivedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
        });
        server.start();
        try {
            OutboxDispatchWakeListener listener = new OutboxDispatchWakeListener(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "worker-key");

            listener.onOutboxCreated(new OutboxCreatedEvent(
                    outboxId, "pending", "2026-12-13 21:00:00+00"));

            assertEquals("worker-key", receivedKey.get());
            assertEquals("{\"outboxId\":\"" + outboxId + "\"}", receivedBody.get());
            assertEquals(TransactionPhase.AFTER_COMMIT,
                    OutboxDispatchWakeListener.class
                            .getMethod("onOutboxCreated", OutboxCreatedEvent.class)
                            .getAnnotation(TransactionalEventListener.class).phase());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void doesNotWakeWorkerForOutboxThatCannotBeDispatched() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/outbox/wake", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
        });
        server.start();
        try {
            OutboxDispatchWakeListener listener = new OutboxDispatchWakeListener(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "worker-key");

            listener.onOutboxCreated(new OutboxCreatedEvent(
                    UUID.randomUUID(), "failed", "2026-12-13 21:00:00+00"));

            assertEquals(0, requests.get());
        } finally {
            server.stop(0);
        }
    }

    private static final class TestTransactionManager extends AbstractPlatformTransactionManager {

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
        }

        @Override
        protected void doCommit(org.springframework.transaction.support.DefaultTransactionStatus status) {
        }

        @Override
        protected void doRollback(org.springframework.transaction.support.DefaultTransactionStatus status) {
        }
    }

    @Configuration
    @EnableTransactionManagement
    static class TestTransactionConfiguration {
    }
}
