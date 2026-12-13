package com.omnisupport.core;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.ResponseStatusException;
import org.mockito.ArgumentCaptor;

import java.util.HashMap;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PlatformControllerTest {

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final ApplicationEventPublisher eventPublisher = mock(ApplicationEventPublisher.class);
    private final PlatformController controller = new PlatformController(jdbc, "worker-key", eventPublisher);
    private final UUID organizationId = UUID.randomUUID();
    private final UUID userId = UUID.randomUUID();

    @Test
    void viewerCannotSendConversationReply() {
        when(jdbc.<String>query(anyString(), ArgumentMatchers.<RowMapper<String>>any(), any(Object[].class)))
                .thenReturn(List.of("viewer"));

        ResponseStatusException exception = assertThrows(ResponseStatusException.class, () ->
                controller.sendAgentMessage(organizationId, UUID.randomUUID(), jwt("viewer@example.com"),
                        new PlatformController.ReplyRequest("A reply")));

        assertEquals(HttpStatus.FORBIDDEN, exception.getStatusCode());
    }

    @Test
    void invitationCannotBeAcceptedByDifferentEmail() {
        Map<String, Object> invitation = new HashMap<>();
        invitation.put("organization_id", organizationId);
        invitation.put("email", "invited@example.com");
        invitation.put("role", "agent");
        invitation.put("not_expired", true);
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(invitation));

        ResponseStatusException exception = assertThrows(ResponseStatusException.class, () ->
                controller.acceptInvitation(jwt("different@example.com"),
                        new PlatformController.AcceptInvitationRequest(UUID.randomUUID().toString())));

        assertEquals(HttpStatus.FORBIDDEN, exception.getStatusCode());
    }

    @Test
    void ownerCannotInviteAnotherOwnerThroughInvitationFlow() {
        when(jdbc.<String>query(anyString(), ArgumentMatchers.<RowMapper<String>>any(), any(Object[].class)))
                .thenReturn(List.of("owner"));

        ResponseStatusException exception = assertThrows(ResponseStatusException.class, () ->
                controller.createInvitation(organizationId, jwt("owner@example.com"),
                        new PlatformController.InvitationRequest("new@example.com", "owner")));

        assertEquals(HttpStatus.BAD_REQUEST, exception.getStatusCode());
    }

    @Test
    void adminCannotPromoteMemberToOwner() {
        when(jdbc.<UUID>query(contains("SELECT id FROM organizations"),
                ArgumentMatchers.<RowMapper<UUID>>any(), any(Object[].class)))
                .thenReturn(List.of(organizationId));
        when(jdbc.<String>query(contains("SELECT role"),
                ArgumentMatchers.<RowMapper<String>>any(), any(Object[].class)))
                .thenReturn(List.of("admin"), List.of("agent"));

        ResponseStatusException exception = assertThrows(ResponseStatusException.class, () ->
                controller.updateMemberRole(organizationId, UUID.randomUUID(), jwt("admin@example.com"),
                        new PlatformController.MemberRoleRequest("owner")));

        assertEquals(HttpStatus.FORBIDDEN, exception.getStatusCode());
    }

    @Test
    void ownerCanPromoteAgentToAdmin() {
        stubOrganizationLock();
        when(jdbc.<String>query(contains("SELECT role"),
                ArgumentMatchers.<RowMapper<String>>any(), any(Object[].class)))
                .thenReturn(List.of("owner"), List.of("agent"));
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);

        assertDoesNotThrow(() ->
                controller.updateMemberRole(organizationId, UUID.randomUUID(), jwt("owner@example.com"),
                        new PlatformController.MemberRoleRequest("admin")));

        verify(jdbc).update(contains("UPDATE organization_members"), any(Object[].class));
    }

    @Test
    void adminCanInviteAgent() {
        when(jdbc.<String>query(contains("SELECT role"),
                ArgumentMatchers.<RowMapper<String>>any(), any(Object[].class)))
                .thenReturn(List.of("admin"));
        when(jdbc.queryForObject(anyString(), org.mockito.ArgumentMatchers.eq(Boolean.class),
                any(Object[].class))).thenReturn(false);
        when(jdbc.queryForList(contains("INSERT INTO organization_invitations"), any(Object[].class)))
                .thenReturn(List.of(Map.of("expires_at", OffsetDateTime.now())));

        Map<String, Object> invitation = controller.createInvitation(organizationId, jwt("admin@example.com"),
                new PlatformController.InvitationRequest("agent@example.com", "agent"));

        assertEquals("agent", invitation.get("role"));
        assertEquals("agent@example.com", invitation.get("email"));
    }

    @Test
    void agentCanSendConversationReply() {
        UUID messageId = UUID.randomUUID();
        when(jdbc.<String>query(contains("SELECT role"),
                ArgumentMatchers.<RowMapper<String>>any(), any(Object[].class)))
                .thenReturn(List.of("agent"));
        when(jdbc.queryForList(contains("FOR UPDATE"), any(Object[].class)))
                .thenReturn(List.of(Map.of("id", UUID.randomUUID(), "organization_id", organizationId,
                        "external_id", "15551234567", "channel", "web", "human_takeover", false)));
        when(jdbc.<UUID>query(contains("INSERT INTO messages (conversation_id"),
                ArgumentMatchers.<RowMapper<UUID>>any(), any(Object[].class)))
                .thenReturn(List.of(messageId));
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);

        Map<String, Object> result = controller.sendAgentMessage(organizationId, UUID.randomUUID(),
                jwt("agent@example.com"), new PlatformController.ReplyRequest("A reply"));

        assertEquals(messageId, result.get("id"));
        verify(jdbc).update(contains("dispatch_started_at IS NULL"), any(Object[].class));
    }

    @Test
    void agentReplyCreatesDurableOutboxAndPreservesHumanTakeover() {
        UUID conversationId = UUID.randomUUID();
        UUID messageId = UUID.randomUUID();
        UUID outboxId = UUID.randomUUID();
        when(jdbc.<String>query(contains("SELECT role"),
                ArgumentMatchers.<RowMapper<String>>any(), any(Object[].class)))
                .thenReturn(List.of("agent"));
        when(jdbc.queryForList(contains("FOR UPDATE"), any(Object[].class)))
                .thenReturn(List.of(Map.of(
                        "id", conversationId,
                        "organization_id", organizationId,
                        "external_id", "112755893895354@lid",
                        "channel", "whatsapp",
                        "human_takeover", false)));
        when(jdbc.queryForList(contains("WHERE m.delivery_key = ? AND m.conversation_id = ?"),
                any(Object[].class))).thenReturn(List.of());
        when(jdbc.<UUID>query(contains("INSERT INTO messages (conversation_id"),
                ArgumentMatchers.<RowMapper<UUID>>any(), any(Object[].class)))
                .thenReturn(List.of(messageId));
        when(jdbc.queryForList(contains("source_instance FROM messages"), any(Object[].class)))
                .thenReturn(List.of(Map.of("source_instance", "evolution-main")));
        when(jdbc.queryForList(contains("SELECT destination_instance, destination_number"),
                any(Object[].class))).thenReturn(List.of(Map.of(
                        "destination_instance", "evolution-main",
                        "destination_number", "15551234567")));
        when(jdbc.queryForMap(contains("INSERT INTO evolution_outbox"), any(Object[].class)))
                .thenReturn(Map.of("id", outboxId, "status", "pending", "created_at", "2026-12-13T21:00:00Z"));

        Map<String, Object> result = controller.sendAgentMessage(organizationId, conversationId,
                jwt("agent@example.com"), new PlatformController.ReplyRequest("A reply", "request-1", null, null));

        assertEquals(messageId, result.get("id"));
        assertEquals(outboxId, result.get("outboxId"));
        assertEquals("pending", result.get("status"));
        verify(jdbc).update(contains("SET human_takeover = TRUE"), any(Object[].class));
        verify(jdbc).update(contains("m.role = 'assistant'"), any(Object[].class));
        ArgumentCaptor<Object[]> outboxArguments = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).queryForMap(contains("INSERT INTO evolution_outbox"), outboxArguments.capture());
        verify(eventPublisher).publishEvent(ArgumentMatchers.any(OutboxCreatedEvent.class));
        assertEquals("agent:request-1", outboxArguments.getValue()[3]);
        assertEquals("evolution-main", outboxArguments.getValue()[4]);
        assertEquals("15551234567", outboxArguments.getValue()[5]);
        assertEquals("pending", outboxArguments.getValue()[7]);
    }

    @Test
    void duplicateAgentSubmissionReturnsExistingOutboxWithoutCreatingAnotherMessage() {
        UUID conversationId = UUID.randomUUID();
        UUID messageId = UUID.randomUUID();
        UUID outboxId = UUID.randomUUID();
        when(jdbc.<String>query(contains("SELECT role"),
                ArgumentMatchers.<RowMapper<String>>any(), any(Object[].class)))
                .thenReturn(List.of("agent"));
        when(jdbc.queryForList(contains("FOR UPDATE"), any(Object[].class)))
                .thenReturn(List.of(Map.of("id", conversationId, "organization_id", organizationId,
                        "external_id", "15551234567", "channel", "whatsapp", "human_takeover", true)));
        when(jdbc.queryForList(contains("WHERE m.delivery_key = ? AND m.conversation_id = ?"),
                any(Object[].class))).thenReturn(List.of(Map.of(
                        "message_id", messageId, "outbox_id", outboxId, "status", "pending")));

        Map<String, Object> result = controller.sendAgentMessage(organizationId, conversationId,
                jwt("agent@example.com"), new PlatformController.ReplyRequest("Retry", "request-1", null, null));

        assertEquals(messageId, result.get("id"));
        assertEquals(outboxId, result.get("outboxId"));
        assertEquals(true, result.get("duplicate"));
        verify(eventPublisher, never()).publishEvent(ArgumentMatchers.any(OutboxCreatedEvent.class));
        verify(jdbc, never()).update(contains("SET human_takeover = TRUE"), any(Object[].class));
        verify(jdbc, never()).query(contains("INSERT INTO messages (conversation_id"),
                ArgumentMatchers.<RowMapper<UUID>>any(), any(Object[].class));
    }

    @Test
    void agentReplyIsRetainedWithFailedOutboxWhenNoEvolutionInstanceIsKnown() {
        UUID conversationId = UUID.randomUUID();
        UUID messageId = UUID.randomUUID();
        UUID outboxId = UUID.randomUUID();
        when(jdbc.<String>query(contains("SELECT role"),
                ArgumentMatchers.<RowMapper<String>>any(), any(Object[].class)))
                .thenReturn(List.of("agent"));
        when(jdbc.queryForList(contains("FOR UPDATE"), any(Object[].class)))
                .thenReturn(List.of(Map.of("id", conversationId, "organization_id", organizationId,
                        "external_id", "15551234567", "channel", "whatsapp", "human_takeover", false)));
        when(jdbc.queryForList(contains("WHERE m.delivery_key = ? AND m.conversation_id = ?"),
                any(Object[].class))).thenReturn(List.of());
        when(jdbc.<UUID>query(contains("INSERT INTO messages (conversation_id"),
                ArgumentMatchers.<RowMapper<UUID>>any(), any(Object[].class)))
                .thenReturn(List.of(messageId));
        when(jdbc.queryForList(contains("source_instance FROM messages"), any(Object[].class)))
                .thenReturn(List.of());
        when(jdbc.queryForList(contains("SELECT destination_instance, destination_number"),
                any(Object[].class))).thenReturn(List.of());
        when(jdbc.queryForMap(contains("INSERT INTO evolution_outbox"), any(Object[].class)))
                .thenReturn(Map.of("id", outboxId, "status", "failed", "created_at", "2026-12-13T21:00:00Z"));

        Map<String, Object> result = controller.sendAgentMessage(organizationId, conversationId,
                jwt("agent@example.com"), new PlatformController.ReplyRequest("Saved reply", "request-no-instance",
                        null, null));

        assertEquals(messageId, result.get("id"));
        assertEquals(outboxId, result.get("outboxId"));
        assertEquals("failed", result.get("status"));
        ArgumentCaptor<Object[]> outboxArguments = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).queryForMap(contains("INSERT INTO evolution_outbox"), outboxArguments.capture());
        assertEquals("", outboxArguments.getValue()[4]);
        assertEquals("failed", outboxArguments.getValue()[7]);
    }

    @Test
    void inboundMessageUniquenessIsScopedToOrganizationChannelAndInstance() {
        UUID conversationId = UUID.randomUUID();
        UUID messageId = UUID.randomUUID();
        when(jdbc.queryForObject(anyString(), org.mockito.ArgumentMatchers.eq(UUID.class),
                any(Object[].class))).thenReturn(conversationId);
        when(jdbc.<UUID>query(contains("source_organization_id, source_channel, source_instance"),
                ArgumentMatchers.<RowMapper<UUID>>any(), any(Object[].class)))
                .thenReturn(List.of(messageId));
        when(jdbc.queryForObject(anyString(), org.mockito.ArgumentMatchers.eq(Boolean.class),
                any(Object[].class))).thenReturn(false);

        Map<String, Object> result = controller.inbound("worker-key",
                new PlatformController.InboundRequest(organizationId, "whatsapp", "15551234567",
                        "Customer", "Hello", "message-123", "evolution-main"));

        assertEquals(false, result.get("duplicate"));
        verify(jdbc).query(contains("source_organization_id, source_channel, source_instance, external_message_id"),
                ArgumentMatchers.<RowMapper<UUID>>any(), any(Object[].class));
    }

    @Test
    void duplicateInboundMessageDoesNotCreateAnotherMessage() {
        UUID conversationId = UUID.randomUUID();
        when(jdbc.queryForObject(anyString(), org.mockito.ArgumentMatchers.eq(UUID.class),
                any(Object[].class))).thenReturn(conversationId);
        when(jdbc.<UUID>query(contains("source_organization_id, source_channel, source_instance"),
                ArgumentMatchers.<RowMapper<UUID>>any(), any(Object[].class)))
                .thenReturn(List.of());
        when(jdbc.queryForObject(anyString(), org.mockito.ArgumentMatchers.eq(Boolean.class),
                any(Object[].class))).thenReturn(true);

        Map<String, Object> result = controller.inbound("worker-key",
                new PlatformController.InboundRequest(organizationId, "whatsapp", "15551234567",
                        "Customer", "Hello", "message-123", "evolution-main"));

        assertEquals(true, result.get("duplicate"));
        verify(jdbc, never()).update(contains("INSERT INTO messages"), any(Object[].class));
    }

    @Test
    void humanTakeoverPreventsSavingAiReply() {
        UUID conversationId = UUID.randomUUID();
        when(jdbc.queryForMap(contains("FOR UPDATE"), any(Object[].class)))
                .thenReturn(Map.of("organization_id", organizationId, "external_id", "15551234567",
                        "human_takeover", true));

        ResponseStatusException exception = assertThrows(ResponseStatusException.class, () ->
                controller.addAssistantReply("worker-key", conversationId,
                        new PlatformController.ReplyRequest("AI response", "delivery-1", "main", "15551234567")));

        assertEquals(HttpStatus.CONFLICT, exception.getStatusCode());
        verify(jdbc, never()).query(contains("INSERT INTO messages"),
                ArgumentMatchers.<RowMapper<UUID>>any(), any(Object[].class));
    }

    @Test
    void duplicateAssistantReplyReturnsExistingOutboxStatus() {
        UUID conversationId = UUID.randomUUID();
        UUID messageId = UUID.randomUUID();
        UUID outboxId = UUID.randomUUID();
        when(jdbc.queryForMap(contains("FOR UPDATE"), any(Object[].class)))
                .thenReturn(Map.of("organization_id", organizationId, "external_id", "15551234567",
                        "human_takeover", false));
        when(jdbc.queryForList(contains("WHERE m.delivery_key = ?"), any(Object[].class)))
                .thenReturn(List.of(Map.of("message_id", messageId, "outbox_id", outboxId, "status", "pending")));

        Map<String, Object> result = controller.addAssistantReply("worker-key", conversationId,
                new PlatformController.ReplyRequest("AI response", "delivery-1", "main", "15551234567"));

        assertEquals(messageId, result.get("id"));
        assertEquals(outboxId, result.get("outboxId"));
        assertEquals(true, result.get("duplicate"));
        verify(eventPublisher, never()).publishEvent(ArgumentMatchers.any(OutboxCreatedEvent.class));
        verify(jdbc, never()).query(contains("INSERT INTO messages"),
                ArgumentMatchers.<RowMapper<UUID>>any(), any(Object[].class));
    }

    @Test
    void assistantReplyQueuesAnExactLidRecipientWithoutConvertingIt() {
        UUID conversationId = UUID.randomUUID();
        UUID messageId = UUID.randomUUID();
        UUID outboxId = UUID.randomUUID();
        when(jdbc.queryForMap(contains("FOR UPDATE"), any(Object[].class)))
                .thenReturn(Map.of("organization_id", organizationId,
                        "external_id", "112755893895354@lid", "channel", "whatsapp",
                        "human_takeover", false));
        when(jdbc.queryForList(contains("WHERE m.delivery_key = ?"), any(Object[].class)))
                .thenReturn(List.of());
        when(jdbc.<UUID>query(contains("INSERT INTO messages (conversation_id"),
                ArgumentMatchers.<RowMapper<UUID>>any(), any(Object[].class)))
                .thenReturn(List.of(messageId));
        when(jdbc.queryForMap(contains("INSERT INTO evolution_outbox"), any(Object[].class)))
                .thenReturn(Map.of("id", outboxId, "status", "pending", "created_at", "2026-12-13T21:00:00Z"));

        Map<String, Object> result = controller.addAssistantReply("worker-key", conversationId,
                new PlatformController.ReplyRequest("AI response", "delivery-lid", "main",
                        "112755893895354@lid"));

        assertEquals(outboxId, result.get("outboxId"));
        assertEquals("pending", result.get("status"));
        ArgumentCaptor<Object[]> outboxArguments = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).queryForMap(contains("INSERT INTO evolution_outbox"), outboxArguments.capture());
        verify(eventPublisher).publishEvent(ArgumentMatchers.any(OutboxCreatedEvent.class));
        assertEquals("112755893895354@lid", outboxArguments.getValue()[5]);
        assertEquals("pending", outboxArguments.getValue()[7]);
    }

    @Test
    void assistantReplyIsSavedAndOutboxMarkedFailedWithoutAResolvedRecipient() {
        UUID conversationId = UUID.randomUUID();
        UUID messageId = UUID.randomUUID();
        UUID outboxId = UUID.randomUUID();
        when(jdbc.queryForMap(contains("FOR UPDATE"), any(Object[].class)))
                .thenReturn(Map.of("organization_id", organizationId,
                        "external_id", "opaque@unknown", "channel", "whatsapp",
                        "human_takeover", false));
        when(jdbc.queryForList(contains("WHERE m.delivery_key = ?"), any(Object[].class)))
                .thenReturn(List.of());
        when(jdbc.<UUID>query(contains("INSERT INTO messages (conversation_id"),
                ArgumentMatchers.<RowMapper<UUID>>any(), any(Object[].class)))
                .thenReturn(List.of(messageId));
        when(jdbc.queryForMap(contains("INSERT INTO evolution_outbox"), any(Object[].class)))
                .thenReturn(Map.of("id", outboxId, "status", "failed", "created_at", "2026-12-13T21:00:00Z"));

        Map<String, Object> result = controller.addAssistantReply("worker-key", conversationId,
                new PlatformController.ReplyRequest("AI response", "delivery-unresolved", "main", null));

        assertEquals(messageId, result.get("id"));
        assertEquals(outboxId, result.get("outboxId"));
        assertEquals("failed", result.get("status"));
        verify(jdbc).query(contains("INSERT INTO messages (conversation_id"),
                ArgumentMatchers.<RowMapper<UUID>>any(), any(Object[].class));
        ArgumentCaptor<Object[]> outboxArguments = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).queryForMap(contains("INSERT INTO evolution_outbox"), outboxArguments.capture());
        assertEquals("opaque@unknown", outboxArguments.getValue()[5]);
        assertEquals("failed", outboxArguments.getValue()[7]);
        assertTrue(String.valueOf(outboxArguments.getValue()[8]).contains("without delivery"));
    }

    @Test
    void outboxClaimUsesAtomicLeaseAndExhaustsRetryLimit() {
        UUID outboxId = UUID.randomUUID();
        UUID leaseToken = UUID.randomUUID();
        when(jdbc.queryForList(contains("WITH candidate"), any(Object[].class)))
                .thenReturn(List.of(Map.of(
                        "id", outboxId,
                        "destination_instance", "main",
                        "destination_number", "15551234567",
                        "payload_text", "Reply",
                        "lease_token", leaseToken)));

        Map<String, Object> result = controller.claimOutbox("worker-key");

        assertEquals(true, result.get("claimed"));
        assertEquals(outboxId, result.get("id"));
        verify(jdbc).update(contains("attempts >= 5"));
        verify(jdbc).queryForList(contains("FOR UPDATE OF c SKIP LOCKED"), any(Object[].class));
        verify(jdbc).queryForList(contains("c.human_takeover = FALSE OR m.role = 'agent'"),
                any(Object[].class));
        verify(jdbc).queryForList(contains("o.status = 'sending' AND o.lease_until <= now()"), any(Object[].class));
    }

    @Test
    void beginDispatchAuthorizesAndPersistsOnlyAnActiveLease() {
        UUID conversationId = UUID.randomUUID();
        UUID outboxId = UUID.randomUUID();
        Map<String, Object> delivery = new HashMap<>();
        delivery.put("status", "sending");
        delivery.put("lease_active", true);
        delivery.put("dispatch_started_at", null);
        stubDispatchLookup(conversationId, false, delivery);
        when(jdbc.update(contains("SET dispatch_started_at = now()"), any(Object[].class))).thenReturn(1);

        Map<String, Object> result = controller.beginOutboxDispatch("worker-key", outboxId,
                new PlatformController.OutboxResultRequest("lease-1", null));

        assertEquals(true, result.get("authorized"));
        verify(jdbc).query(contains("FOR UPDATE"), ArgumentMatchers.<RowMapper<Boolean>>any(),
                any(Object[].class));
        verify(jdbc).update(contains("lease_until > now()"), any(Object[].class));
    }

    @Test
    void beginDispatchAllowsAgentMessageWhileHumanTakeoverIsActive() {
        UUID conversationId = UUID.randomUUID();
        UUID outboxId = UUID.randomUUID();
        Map<String, Object> delivery = new HashMap<>();
        delivery.put("status", "sending");
        delivery.put("lease_active", true);
        delivery.put("dispatch_started_at", null);
        when(jdbc.queryForList(contains("SELECT o.conversation_id, m.role"), any(Object[].class)))
                .thenReturn(List.of(Map.of("conversation_id", conversationId, "role", "agent")));
        when(jdbc.<Boolean>query(contains("SELECT human_takeover"),
                ArgumentMatchers.<RowMapper<Boolean>>any(), any(Object[].class)))
                .thenReturn(List.of(true));
        when(jdbc.queryForList(contains("lease_until > now()"), any(Object[].class)))
                .thenReturn(List.of(delivery));
        when(jdbc.update(contains("SET dispatch_started_at = now()"), any(Object[].class))).thenReturn(1);

        Map<String, Object> result = controller.beginOutboxDispatch("worker-key", outboxId,
                new PlatformController.OutboxResultRequest("lease-1", null));

        assertEquals(true, result.get("authorized"));
        verify(jdbc).update(contains("SET dispatch_started_at = now()"), any(Object[].class));
    }

    @Test
    void failedAgentDeliveryRemainsRetryableDuringHumanTakeover() {
        UUID conversationId = UUID.randomUUID();
        UUID outboxId = UUID.randomUUID();
        when(jdbc.queryForList(contains("SELECT o.conversation_id, m.role"), any(Object[].class)))
                .thenReturn(List.of(Map.of("conversation_id", conversationId, "role", "agent")));
        when(jdbc.<Boolean>query(contains("SELECT human_takeover"),
                ArgumentMatchers.<RowMapper<Boolean>>any(), any(Object[].class)))
                .thenReturn(List.of(true));
        when(jdbc.<String>query(contains("UPDATE evolution_outbox"),
                ArgumentMatchers.<RowMapper<String>>any(), any(Object[].class)))
                .thenReturn(List.of("pending"));

        Map<String, String> result = controller.markOutboxFailed("worker-key", outboxId,
                new PlatformController.OutboxResultRequest("lease-1", "Evolution returned HTTP 503."));

        assertEquals("pending", result.get("status"));
        ArgumentCaptor<Object[]> outboxArguments = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).query(contains("UPDATE evolution_outbox"),
                ArgumentMatchers.<RowMapper<String>>any(), outboxArguments.capture());
        assertEquals(false, outboxArguments.getValue()[0]);
    }

    @Test
    void beginDispatchRejectsHumanTakeoverExpiredMismatchedAndCancelledLeases() {
        UUID conversationId = UUID.randomUUID();
        UUID outboxId = UUID.randomUUID();

        Map<String, Object> activeDelivery = new HashMap<>();
        activeDelivery.put("status", "sending");
        activeDelivery.put("lease_active", true);
        activeDelivery.put("dispatch_started_at", null);
        stubDispatchLookup(conversationId, true, activeDelivery);
        Map<String, Object> result = controller.beginOutboxDispatch("worker-key", outboxId,
                new PlatformController.OutboxResultRequest("lease-1", null));
        assertEquals(false, result.get("authorized"));
        verify(jdbc, never()).update(contains("SET dispatch_started_at = now()"), any(Object[].class));

        resetDispatchMocks();
        Map<String, Object> expiredDelivery = new HashMap<>();
        expiredDelivery.put("status", "sending");
        expiredDelivery.put("lease_active", false);
        expiredDelivery.put("dispatch_started_at", null);
        stubDispatchLookup(conversationId, false, expiredDelivery);
        result = controller.beginOutboxDispatch("worker-key", outboxId,
                new PlatformController.OutboxResultRequest("lease-1", null));
        assertEquals(false, result.get("authorized"));

        resetDispatchMocks();
        when(jdbc.queryForList(contains("SELECT o.conversation_id, m.role"), any(Object[].class)))
                .thenReturn(List.of(Map.of("conversation_id", conversationId, "role", "assistant")));
        when(jdbc.<Boolean>query(contains("SELECT human_takeover"),
                ArgumentMatchers.<RowMapper<Boolean>>any(), any(Object[].class)))
                .thenReturn(List.of(false));
        when(jdbc.queryForList(contains("lease_until > now()"), any(Object[].class)))
                .thenReturn(List.of());
        result = controller.beginOutboxDispatch("worker-key", outboxId,
                new PlatformController.OutboxResultRequest("wrong-lease", null));
        assertEquals(false, result.get("authorized"));

        resetDispatchMocks();
        Map<String, Object> cancelledDelivery = new HashMap<>();
        cancelledDelivery.put("status", "cancelled");
        cancelledDelivery.put("lease_active", true);
        cancelledDelivery.put("dispatch_started_at", null);
        stubDispatchLookup(conversationId, false, cancelledDelivery);
        result = controller.beginOutboxDispatch("worker-key", outboxId,
                new PlatformController.OutboxResultRequest("lease-1", null));
        assertEquals(false, result.get("authorized"));
    }

    @Test
    void alreadyStartedDispatchRemainsAuthorizedAfterHumanTakeover() {
        UUID conversationId = UUID.randomUUID();
        UUID outboxId = UUID.randomUUID();
        Map<String, Object> delivery = new HashMap<>();
        delivery.put("status", "sending");
        delivery.put("lease_active", true);
        delivery.put("dispatch_started_at", OffsetDateTime.now());
        stubDispatchLookup(conversationId, true, delivery);

        Map<String, Object> result = controller.beginOutboxDispatch("worker-key", outboxId,
                new PlatformController.OutboxResultRequest("lease-1", null));

        assertEquals(true, result.get("authorized"));
        verify(jdbc, never()).update(contains("SET dispatch_started_at = now()"), any(Object[].class));
    }

    @Test
    void viewerCanReadKnowledgeSearchResults() {
        when(jdbc.queryForObject(anyString(), org.mockito.ArgumentMatchers.eq(Boolean.class),
                any(Object[].class))).thenReturn(true);
        when(jdbc.queryForList(contains("SELECT id, title"), any(Object[].class)))
                .thenReturn(List.of(Map.of("id", UUID.randomUUID(), "title", "Support guide", "excerpt", "Account help")));

        List<Map<String, Object>> results = controller.searchKnowledge(
                organizationId, jwt("viewer@example.com"), "account");

        assertEquals(1, results.size());
    }

    @Test
    void lastOwnerCannotBeRemoved() {
        stubOrganizationLock();
        when(jdbc.<String>query(contains("SELECT role"),
                ArgumentMatchers.<RowMapper<String>>any(), any(Object[].class)))
                .thenReturn(List.of("owner"), List.of("owner"));
        when(jdbc.queryForObject(contains("SELECT count(*)"), org.mockito.ArgumentMatchers.eq(Integer.class),
                any(Object[].class))).thenReturn(1);

        ResponseStatusException exception = assertThrows(ResponseStatusException.class, () ->
                controller.removeMember(organizationId, UUID.randomUUID(), jwt("owner@example.com")));

        assertEquals(HttpStatus.CONFLICT, exception.getStatusCode());
        verify(jdbc, never()).update(contains("DELETE FROM organization_members"), any(Object[].class));
    }

    @Test
    void adminCannotModifyAnOwnerRole() {
        stubOrganizationLock();
        when(jdbc.<String>query(contains("SELECT role"),
                ArgumentMatchers.<RowMapper<String>>any(), any(Object[].class)))
                .thenReturn(List.of("admin"), List.of("owner"));

        ResponseStatusException exception = assertThrows(ResponseStatusException.class, () ->
                controller.updateMemberRole(organizationId, UUID.randomUUID(), jwt("admin@example.com"),
                        new PlatformController.MemberRoleRequest("viewer")));

        assertEquals(HttpStatus.FORBIDDEN, exception.getStatusCode());
    }

    private void stubOrganizationLock() {
        when(jdbc.<UUID>query(contains("SELECT id FROM organizations"),
                ArgumentMatchers.<RowMapper<UUID>>any(), any(Object[].class)))
                .thenReturn(List.of(organizationId));
    }

    private void stubDispatchLookup(UUID conversationId, boolean humanTakeover, Map<String, Object> delivery) {
        when(jdbc.queryForList(contains("SELECT o.conversation_id, m.role"), any(Object[].class)))
                .thenReturn(List.of(Map.of("conversation_id", conversationId, "role", "assistant")));
        when(jdbc.<Boolean>query(contains("SELECT human_takeover"),
                ArgumentMatchers.<RowMapper<Boolean>>any(), any(Object[].class)))
                .thenReturn(List.of(humanTakeover));
        when(jdbc.queryForList(contains("lease_until > now()"), any(Object[].class)))
                .thenReturn(List.of(delivery));
    }

    private void resetDispatchMocks() {
        org.mockito.Mockito.reset(jdbc);
    }

    private Jwt jwt(String email) {
        return Jwt.withTokenValue("test-token")
                .header("alg", "ES256")
                .claim("sub", userId.toString())
                .claim("email", email)
                .build();
    }
}
