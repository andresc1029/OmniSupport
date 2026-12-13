package com.omnisupport.core;

import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class HumanTakeoverDispatchPostgresTest {

    @Test
    void postgresSerializesTakeoverAgainstDispatchAuthorization() throws Exception {
        String baseUrl = System.getenv("POSTGRES_TEST_URL");
        assumeTrue(baseUrl != null && !baseUrl.isBlank(), "Set POSTGRES_TEST_URL to run PostgreSQL locking test.");

        String user = System.getenv().getOrDefault("POSTGRES_TEST_USER", "postgres");
        String password = System.getenv().getOrDefault("POSTGRES_TEST_PASSWORD", "postgres");
        String schema = "takeover_test_" + UUID.randomUUID().toString().replace("-", "");
        createSchema(baseUrl, user, password, schema);
        String schemaUrl = baseUrl + (baseUrl.contains("?") ? "&" : "?") + "currentSchema=" + schema;

        try {
            DataSource dataSource = new DriverManagerDataSource(schemaUrl, user, password);
            JdbcTemplate jdbc = new JdbcTemplate(dataSource);
            JdbcTemplate observer = new JdbcTemplate(new DriverManagerDataSource(baseUrl, user, password));
            createFixtureSchema(jdbc);
            PlatformTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
            PlatformController controller = transactionalController(jdbc, transactionManager);
            UUID organizationId = UUID.randomUUID();
            UUID userId = UUID.randomUUID();
            jdbc.update("INSERT INTO organizations (id) VALUES (?)", organizationId);
            jdbc.update("INSERT INTO organization_members (organization_id, user_id, role) VALUES (?, ?, 'agent')",
                    organizationId, userId);
            Jwt jwt = Jwt.withTokenValue("integration-test")
                    .header("alg", "none")
                    .claim("sub", userId.toString())
                    .build();

            UUID takeoverFirstConversation = UUID.randomUUID();
            UUID takeoverFirstOutbox = UUID.randomUUID();
            UUID takeoverFirstLease = UUID.randomUUID();
            insertSendingOutbox(jdbc, organizationId, takeoverFirstConversation, takeoverFirstOutbox,
                    takeoverFirstLease);

            TransactionTemplate transaction = new TransactionTemplate(transactionManager);
            CountDownLatch authorizationStarted = new CountDownLatch(1);
            ExecutorService executor = Executors.newSingleThreadExecutor();
            try {
                Future<Map<String, Object>> authorization = transaction.execute(status -> {
                    jdbc.queryForObject("SELECT id FROM conversations WHERE id = ? FOR UPDATE",
                            UUID.class, takeoverFirstConversation);
                    Future<Map<String, Object>> pendingAuthorization = executor.submit(() -> {
                        authorizationStarted.countDown();
                        return controller.beginOutboxDispatch("worker-key", takeoverFirstOutbox,
                                new PlatformController.OutboxResultRequest(takeoverFirstLease.toString(), null));
                    });
                    try {
                        assertTrue(authorizationStarted.await(2, TimeUnit.SECONDS));
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError("Interrupted while waiting for begin-dispatch.", exception);
                    }
                    awaitConversationLockWait(observer);
                    assertFalse(pendingAuthorization.isDone(),
                            "begin-dispatch must wait while takeover owns the conversation row");
                    controller.updateHumanTakeover(organizationId, takeoverFirstConversation, jwt,
                            new PlatformController.HumanTakeoverRequest(true));
                    return pendingAuthorization;
                });
                assertEquals(false, authorization.get(5, TimeUnit.SECONDS).get("authorized"));
                assertEquals("cancelled", jdbc.queryForObject(
                        "SELECT status FROM evolution_outbox WHERE id = ?", String.class, takeoverFirstOutbox));

                UUID dispatchFirstConversation = UUID.randomUUID();
                UUID dispatchFirstOutbox = UUID.randomUUID();
                UUID dispatchFirstLease = UUID.randomUUID();
                insertSendingOutbox(jdbc, organizationId, dispatchFirstConversation, dispatchFirstOutbox,
                        dispatchFirstLease);
                Map<String, Object> started = controller.beginOutboxDispatch("worker-key", dispatchFirstOutbox,
                        new PlatformController.OutboxResultRequest(dispatchFirstLease.toString(), null));
                assertEquals(true, started.get("authorized"));

                UUID pendingOutbox = UUID.randomUUID();
                UUID unstartedOutbox = UUID.randomUUID();
                UUID unstartedLease = UUID.randomUUID();
                insertPendingOutboxRow(jdbc, organizationId, dispatchFirstConversation, pendingOutbox);
                insertSendingOutboxRow(jdbc, organizationId, dispatchFirstConversation, unstartedOutbox,
                        unstartedLease);
                controller.updateHumanTakeover(organizationId, dispatchFirstConversation, jwt,
                        new PlatformController.HumanTakeoverRequest(true));
                Map<String, Object> persisted = jdbc.queryForMap("""
                        SELECT status, dispatch_started_at
                        FROM evolution_outbox WHERE id = ?
                        """, dispatchFirstOutbox);
                assertEquals("sending", persisted.get("status"));
                assertTrue(persisted.get("dispatch_started_at") != null,
                        "takeover must not cancel an already-authorized dispatch");
                assertEquals("cancelled", jdbc.queryForObject(
                        "SELECT status FROM evolution_outbox WHERE id = ?", String.class, pendingOutbox));
                assertEquals("cancelled", jdbc.queryForObject(
                        "SELECT status FROM evolution_outbox WHERE id = ?", String.class, unstartedOutbox));
                assertEquals("cancelled", controller.markOutboxFailed("worker-key", dispatchFirstOutbox,
                        new PlatformController.OutboxResultRequest(dispatchFirstLease.toString(), "send failed"))
                        .get("status"));

                UUID preclaimConversation = UUID.randomUUID();
                UUID preclaimOutbox = UUID.randomUUID();
                insertPendingOutbox(jdbc, organizationId, preclaimConversation, preclaimOutbox);
                jdbc.update("UPDATE conversations SET human_takeover = TRUE WHERE id = ?", preclaimConversation);
                assertEquals(false, controller.claimOutbox("worker-key").get("claimed"));
                assertEquals("pending", jdbc.queryForObject(
                        "SELECT status FROM evolution_outbox WHERE id = ?", String.class, preclaimOutbox));

                UUID agentConversation = UUID.randomUUID();
                UUID agentOutbox = UUID.randomUUID();
                insertPendingOutbox(jdbc, organizationId, agentConversation, agentOutbox);
                jdbc.update("UPDATE messages SET role = 'agent' WHERE id = ?", agentOutbox);
                jdbc.update("UPDATE conversations SET human_takeover = TRUE WHERE id = ?", agentConversation);
                assertEquals(agentOutbox, controller.claimOutbox("worker-key").get("id"));
                assertEquals(false, controller.claimOutbox("worker-key").get("claimed"),
                        "a duplicate wake must not reclaim a row with an active lease");
                assertEquals(1, jdbc.queryForObject(
                        "SELECT attempts FROM evolution_outbox WHERE id = ?", Integer.class, agentOutbox));
                assertEquals(true, controller.beginOutboxDispatch("worker-key", agentOutbox,
                        new PlatformController.OutboxResultRequest(
                                jdbc.queryForObject("SELECT lease_token FROM evolution_outbox WHERE id = ?",
                                        UUID.class, agentOutbox).toString(), null)).get("authorized"));
                assertEquals("pending", controller.markOutboxFailed("worker-key", agentOutbox,
                        new PlatformController.OutboxResultRequest(
                                jdbc.queryForObject("SELECT lease_token FROM evolution_outbox WHERE id = ?",
                                        UUID.class, agentOutbox).toString(), "send failed")).get("status"));

                UUID expiredConversation = UUID.randomUUID();
                UUID expiredOutbox = UUID.randomUUID();
                UUID expiredLease = UUID.randomUUID();
                insertSendingOutbox(jdbc, organizationId, expiredConversation, expiredOutbox, expiredLease);
                jdbc.update("UPDATE evolution_outbox SET lease_until = now() - interval '1 second' WHERE id = ?",
                        expiredOutbox);
                assertEquals(false, controller.beginOutboxDispatch("worker-key", expiredOutbox,
                        new PlatformController.OutboxResultRequest(expiredLease.toString(), null)).get("authorized"));
                assertEquals(expiredOutbox, controller.claimOutbox("worker-key").get("id"));

                UUID exhaustedConversation = UUID.randomUUID();
                UUID exhaustedOutbox = UUID.randomUUID();
                UUID exhaustedLease = UUID.randomUUID();
                insertSendingOutbox(jdbc, organizationId, exhaustedConversation, exhaustedOutbox, exhaustedLease);
                jdbc.update("""
                        UPDATE evolution_outbox
                        SET attempts = 5, lease_until = now() - interval '1 second'
                        WHERE id = ?
                        """, exhaustedOutbox);
                assertEquals(false, controller.claimOutbox("worker-key").get("claimed"));
                assertEquals("failed", jdbc.queryForObject(
                        "SELECT status FROM evolution_outbox WHERE id = ?", String.class, exhaustedOutbox));

                UUID failedConversation = UUID.randomUUID();
                UUID failedOutbox = UUID.randomUUID();
                UUID failedLease = UUID.randomUUID();
                insertSendingOutbox(jdbc, organizationId, failedConversation, failedOutbox, failedLease);
                jdbc.update("""
                        UPDATE evolution_outbox
                        SET attempts = 5, dispatch_started_at = now()
                        WHERE id = ?
                        """, failedOutbox);
                assertEquals("failed", controller.markOutboxFailed("worker-key", failedOutbox,
                        new PlatformController.OutboxResultRequest(failedLease.toString(), "send failed"))
                        .get("status"));
            } finally {
                executor.shutdownNow();
            }
        } finally {
            dropSchema(baseUrl, user, password, schema);
        }
    }

    private static PlatformController transactionalController(
            JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        ProxyFactory proxyFactory = new ProxyFactory(new PlatformController(
                jdbc, "worker-key", org.mockito.Mockito.mock(ApplicationEventPublisher.class)));
        proxyFactory.setProxyTargetClass(true);
        proxyFactory.addAdvice(new TransactionInterceptor(
                transactionManager, new AnnotationTransactionAttributeSource(false)));
        return (PlatformController) proxyFactory.getProxy();
    }

    private static void createFixtureSchema(JdbcTemplate jdbc) {
        jdbc.execute("""
                CREATE TABLE organizations (
                    id UUID PRIMARY KEY
                )
                """);
        jdbc.execute("""
                CREATE TABLE organization_members (
                    organization_id UUID NOT NULL REFERENCES organizations(id),
                    user_id UUID NOT NULL,
                    role TEXT NOT NULL,
                    PRIMARY KEY (organization_id, user_id)
                )
                """);
        jdbc.execute("""
                CREATE TABLE conversations (
                    id UUID PRIMARY KEY,
                    organization_id UUID NOT NULL REFERENCES organizations(id),
                    external_id TEXT NOT NULL,
                    human_takeover BOOLEAN NOT NULL DEFAULT FALSE,
                    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
                )
                """);
        jdbc.execute("""
                CREATE TABLE messages (
                    id UUID PRIMARY KEY,
                    role TEXT NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE evolution_outbox (
                    id UUID PRIMARY KEY,
                    message_id UUID NOT NULL UNIQUE REFERENCES messages(id),
                    conversation_id UUID NOT NULL REFERENCES conversations(id),
                    organization_id UUID NOT NULL REFERENCES organizations(id),
                    destination_instance TEXT NOT NULL DEFAULT 'main',
                    destination_number TEXT NOT NULL DEFAULT '15551234567',
                    payload_text TEXT NOT NULL DEFAULT 'reply',
                    status TEXT NOT NULL,
                    attempts INTEGER NOT NULL DEFAULT 0,
                    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                    lease_token UUID,
                    lease_until TIMESTAMPTZ,
                    dispatch_started_at TIMESTAMPTZ,
                    last_error TEXT,
                    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
                )
                """);
    }

    private static void insertSendingOutbox(
            JdbcTemplate jdbc, UUID organizationId, UUID conversationId, UUID outboxId, UUID leaseToken) {
        jdbc.update("INSERT INTO conversations (id, organization_id, external_id) VALUES (?, ?, '15551234567')",
                conversationId, organizationId);
        insertSendingOutboxRow(jdbc, organizationId, conversationId, outboxId, leaseToken);
    }

    private static void insertSendingOutboxRow(
            JdbcTemplate jdbc, UUID organizationId, UUID conversationId, UUID outboxId, UUID leaseToken) {
        jdbc.update("INSERT INTO messages (id, role) VALUES (?, 'assistant')", outboxId);
        jdbc.update("""
                INSERT INTO evolution_outbox (
                    id, message_id, conversation_id, organization_id, status, attempts, lease_token, lease_until
                )
                VALUES (?, ?, ?, ?, 'sending', 1, ?, now() + interval '1 minute')
                """, outboxId, outboxId, conversationId, organizationId, leaseToken);
    }

    private static void insertPendingOutbox(
            JdbcTemplate jdbc, UUID organizationId, UUID conversationId, UUID outboxId) {
        jdbc.update("INSERT INTO conversations (id, organization_id, external_id) VALUES (?, ?, '15551234567')",
                conversationId, organizationId);
        insertPendingOutboxRow(jdbc, organizationId, conversationId, outboxId);
    }

    private static void insertPendingOutboxRow(
            JdbcTemplate jdbc, UUID organizationId, UUID conversationId, UUID outboxId) {
        jdbc.update("INSERT INTO messages (id, role) VALUES (?, 'assistant')", outboxId);
        jdbc.update("""
                INSERT INTO evolution_outbox (
                    id, message_id, conversation_id, organization_id, status, attempts, next_attempt_at
                )
                VALUES (?, ?, ?, ?, 'pending', 0, now())
                """, outboxId, outboxId, conversationId, organizationId);
    }

    private static void createSchema(String url, String user, String password, String schema) throws Exception {
        try (Connection connection = DriverManager.getConnection(url, user, password);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
        }
    }

    private static void dropSchema(String url, String user, String password, String schema) throws Exception {
        try (Connection connection = DriverManager.getConnection(url, user, password);
             Statement statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    private static void awaitConversationLockWait(JdbcTemplate observer) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        try {
            while (System.nanoTime() < deadline) {
                Boolean blocked = observer.queryForObject("""
                        SELECT EXISTS (
                            SELECT 1
                            FROM pg_stat_activity
                            WHERE datname = current_database()
                              AND wait_event_type = 'Lock'
                              AND query ILIKE '%human_takeover FROM conversations%'
                        )
                        """, Boolean.class);
                if (Boolean.TRUE.equals(blocked)) return;
                Thread.sleep(25);
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while waiting for PostgreSQL row-lock evidence.", exception);
        }
        throw new AssertionError("begin-dispatch did not block on the conversation row.");
    }
}
