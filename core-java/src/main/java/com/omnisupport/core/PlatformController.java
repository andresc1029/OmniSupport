package com.omnisupport.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api")
public class PlatformController {

    private static final Logger logger = LoggerFactory.getLogger(PlatformController.class);

    private final JdbcTemplate jdbc;
    private final String workerApiKey;
    private final ApplicationEventPublisher eventPublisher;

    public PlatformController(
            JdbcTemplate jdbc,
            @Value("${omnisupport.worker.api-key}") String workerApiKey,
            ApplicationEventPublisher eventPublisher) {
        this.jdbc = jdbc;
        this.workerApiKey = workerApiKey;
        this.eventPublisher = eventPublisher;
    }

    @GetMapping("/organizations")
    List<Map<String, Object>> organizations(@AuthenticationPrincipal Jwt jwt) {
        return jdbc.queryForList("""
                SELECT o.id, o.name, o.created_at
                FROM organizations o
                JOIN organization_members m ON m.organization_id = o.id
                WHERE m.user_id = ?::uuid
                ORDER BY o.created_at
                """, jwt.getSubject());
    }

    @GetMapping("/organizations/{organizationId}")
    Map<String, Object> organization(
            @PathVariable UUID organizationId, @AuthenticationPrincipal Jwt jwt) {
        requireMember(organizationId, jwt.getSubject());
        return jdbc.queryForMap("""
                SELECT o.id, o.name, o.created_at, m.role
                FROM organizations o
                JOIN organization_members m ON m.organization_id = o.id
                WHERE o.id = ? AND m.user_id = ?::uuid
                """, organizationId, jwt.getSubject());
    }

    @PostMapping("/organizations")
    @Transactional
    public Map<String, Object> createOrganization(
            @AuthenticationPrincipal Jwt jwt, @RequestBody OrganizationRequest request) {
        String name = requiredText(request.name(), "Organization name is required.");
        UUID organizationId = jdbc.queryForObject(
                "INSERT INTO organizations (name) VALUES (?) RETURNING id", UUID.class, name);
        jdbc.update("""
                INSERT INTO organization_members (organization_id, user_id, role, email)
                VALUES (?, ?::uuid, 'owner', ?)
                """, organizationId, jwt.getSubject(), jwt.getClaimAsString("email"));
        return Map.of("id", organizationId, "name", name);
    }

    @PatchMapping("/organizations/{organizationId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void updateOrganization(
            @PathVariable UUID organizationId,
            @AuthenticationPrincipal Jwt jwt,
            @RequestBody OrganizationRequest request) {
        requireRole(organizationId, jwt.getSubject(), Set.of("owner"));
        String name = requiredText(request.name(), "Organization name is required.");
        int updated = jdbc.update("UPDATE organizations SET name = ? WHERE id = ?", name, organizationId);
        if (updated == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Organization not found.");
        }
    }

    @GetMapping("/organizations/{organizationId}/members")
    List<Map<String, Object>> organizationMembers(
            @PathVariable UUID organizationId, @AuthenticationPrincipal Jwt jwt) {
        requireMember(organizationId, jwt.getSubject());
        return jdbc.queryForList("""
                SELECT user_id, email, role, created_at
                FROM organization_members
                WHERE organization_id = ?
                ORDER BY created_at
                """, organizationId);
    }

    @PostMapping("/organizations/{organizationId}/invitations")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public Map<String, Object> createInvitation(
            @PathVariable UUID organizationId,
            @AuthenticationPrincipal Jwt jwt,
            @RequestBody InvitationRequest request) {
        String actorRole = requireRole(organizationId, jwt.getSubject(), Set.of("owner", "admin"));
        String email = requiredText(request.email(), "Invitation email is required.").toLowerCase(Locale.ROOT);
        if (!email.matches("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A valid invitation email is required.");
        }
        String role = requiredText(request.role(), "Invitation role is required.").toLowerCase(Locale.ROOT);
        if (!Set.of("admin", "agent", "viewer").contains(role)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported invitation role.");
        }
        if ("admin".equals(actorRole) && "admin".equals(role)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Admins can only invite agents or viewers.");
        }
        Boolean alreadyMember = jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM organization_members
                    WHERE organization_id = ? AND lower(email) = ?
                )
                """, Boolean.class, organizationId, email);
        if (Boolean.TRUE.equals(alreadyMember)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This user is already a member.");
        }

        String token = UUID.randomUUID().toString();
        List<Map<String, Object>> invitations = jdbc.queryForList("""
                INSERT INTO organization_invitations
                    (organization_id, email, role, token_hash, invited_by, expires_at)
                VALUES (?, ?, ?, ?, ?::uuid, now() + interval '7 days')
                ON CONFLICT (organization_id, (lower(email))) WHERE accepted_at IS NULL
                DO UPDATE SET
                    email = EXCLUDED.email,
                    role = EXCLUDED.role,
                    token_hash = EXCLUDED.token_hash,
                    invited_by = EXCLUDED.invited_by,
                    expires_at = EXCLUDED.expires_at,
                    created_at = now()
                WHERE organization_invitations.expires_at <= now()
                RETURNING expires_at
                """, organizationId, email, role, hashToken(token), jwt.getSubject());
        if (invitations.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A pending invitation already exists for this email.");
        }
        return Map.of("email", email, "role", role, "token", token, "expiresAt", invitations.get(0).get("expires_at"));
    }

    @PostMapping("/invitations/accept")
    @Transactional
    public Map<String, Object> acceptInvitation(
            @AuthenticationPrincipal Jwt jwt, @RequestBody AcceptInvitationRequest request) {
        String token = requiredText(request.token(), "Invitation token is required.");
        List<Map<String, Object>> invitations = jdbc.queryForList("""
                SELECT organization_id, email, role, accepted_at, expires_at > now() AS not_expired
                FROM organization_invitations
                WHERE token_hash = ?
                FOR UPDATE
                """, hashToken(token));
        if (invitations.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Invitation not found.");
        }
        Map<String, Object> invitation = invitations.get(0);
        if (invitation.get("accepted_at") != null || !Boolean.TRUE.equals(invitation.get("not_expired"))) {
            throw new ResponseStatusException(HttpStatus.GONE, "Invitation has expired or was already accepted.");
        }
        String email = jwt.getClaimAsString("email");
        if (email == null || !email.equalsIgnoreCase((String) invitation.get("email"))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Sign in with the email address that was invited.");
        }

        UUID organizationId = (UUID) invitation.get("organization_id");
        jdbc.update("""
                INSERT INTO organization_members (organization_id, user_id, role, email)
                VALUES (?, ?::uuid, ?, ?)
                ON CONFLICT (organization_id, user_id) DO NOTHING
                """, organizationId, jwt.getSubject(), invitation.get("role"), email.toLowerCase(Locale.ROOT));
        jdbc.update("UPDATE organization_invitations SET accepted_at = now() WHERE token_hash = ?",
                hashToken(token));
        return Map.of("organizationId", organizationId, "role", invitation.get("role"));
    }

    @PatchMapping("/organizations/{organizationId}/members/{userId}/role")
    @Transactional
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void updateMemberRole(
            @PathVariable UUID organizationId,
            @PathVariable UUID userId,
            @AuthenticationPrincipal Jwt jwt,
            @RequestBody MemberRoleRequest request) {
        lockOrganization(organizationId);
        String actorRole = requireRole(organizationId, jwt.getSubject(), Set.of("owner", "admin"));
        String newRole = requiredText(request.role(), "Member role is required.").toLowerCase(Locale.ROOT);
        if (!Set.of("owner", "admin", "agent", "viewer").contains(newRole)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported member role.");
        }
        String targetRole = memberRole(organizationId, userId);
        if ("admin".equals(actorRole)
                && (!Set.of("agent", "viewer").contains(targetRole) || !Set.of("agent", "viewer").contains(newRole))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Admins can only manage agents and viewers.");
        }
        requireAnotherOwnerIfDemoting(organizationId, targetRole, newRole);
        int updated = jdbc.update("""
                UPDATE organization_members SET role = ?
                WHERE organization_id = ? AND user_id = ?
                """, newRole, organizationId, userId);
        if (updated == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Organization member not found.");
        }
    }

    @DeleteMapping("/organizations/{organizationId}/members/{userId}")
    @Transactional
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeMember(
            @PathVariable UUID organizationId,
            @PathVariable UUID userId,
            @AuthenticationPrincipal Jwt jwt) {
        lockOrganization(organizationId);
        String actorRole = requireRole(organizationId, jwt.getSubject(), Set.of("owner", "admin"));
        String targetRole = memberRole(organizationId, userId);
        if ("admin".equals(actorRole) && !Set.of("agent", "viewer").contains(targetRole)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Admins can only remove agents or viewers.");
        }
        requireAnotherOwnerIfDemoting(organizationId, targetRole, null);
        jdbc.update("DELETE FROM organization_members WHERE organization_id = ? AND user_id = ?",
                organizationId, userId);
    }

    @GetMapping("/organizations/{organizationId}/conversations")
    List<Map<String, Object>> conversations(
            @PathVariable UUID organizationId, @AuthenticationPrincipal Jwt jwt) {
        requireMember(organizationId, jwt.getSubject());
        return jdbc.queryForList("""
                SELECT id, channel, external_id, contact_name, status, human_takeover, created_at, updated_at
                FROM conversations
                WHERE organization_id = ?
                ORDER BY updated_at DESC
                """, organizationId);
    }

    @GetMapping("/organizations/{organizationId}/conversations/{conversationId}/messages")
    List<Map<String, Object>> messages(
            @PathVariable UUID organizationId,
            @PathVariable UUID conversationId,
            @AuthenticationPrincipal Jwt jwt) {
        requireMember(organizationId, jwt.getSubject());
        return jdbc.queryForList("""
                SELECT m.id, m.role, m.content, m.created_at,
                       o.status AS delivery_status, o.last_error AS delivery_error
                FROM messages m
                JOIN conversations c ON c.id = m.conversation_id
                LEFT JOIN evolution_outbox o ON o.message_id = m.id
                WHERE c.organization_id = ? AND c.id = ?
                ORDER BY m.created_at
                """, organizationId, conversationId);
    }

    @PostMapping("/organizations/{organizationId}/conversations/{conversationId}/messages")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    Map<String, Object> sendAgentMessage(
            @PathVariable UUID organizationId,
            @PathVariable UUID conversationId,
            @AuthenticationPrincipal Jwt jwt,
            @RequestBody ReplyRequest request) {
        requireRole(organizationId, jwt.getSubject(), Set.of("owner", "admin", "agent"));
        String content = requiredText(request.content(), "Message content is required.");
        List<Map<String, Object>> conversations = jdbc.queryForList("""
                SELECT id, organization_id, external_id, channel, human_takeover FROM conversations
                WHERE id = ? AND organization_id = ?
                FOR UPDATE
                """, conversationId, organizationId);
        if (conversations.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Conversation not found.");
        }
        Map<String, Object> conversation = conversations.get(0);
        String deliveryKey = request.deliveryKey() == null || request.deliveryKey().isBlank()
                ? "agent:" + UUID.randomUUID()
                : "agent:" + request.deliveryKey().trim();
        List<Map<String, Object>> existing = jdbc.queryForList("""
                SELECT m.id AS message_id, o.id AS outbox_id, o.status
                FROM messages m
                LEFT JOIN evolution_outbox o ON o.message_id = m.id
                WHERE m.delivery_key = ? AND m.conversation_id = ?
                """, deliveryKey, conversationId);
        if (!existing.isEmpty()) {
            return existingAgentReply(existing.get(0));
        }
        jdbc.update("""
                UPDATE conversations SET human_takeover = TRUE, updated_at = now()
                WHERE id = ? AND organization_id = ?
                """, conversationId, organizationId);
        jdbc.update("""
                UPDATE evolution_outbox
                SET status = 'cancelled', last_error = 'Human takeover activated.',
                    lease_token = NULL, lease_until = NULL, dispatch_started_at = NULL,
                    updated_at = now()
                WHERE conversation_id = ?
                  AND EXISTS (
                      SELECT 1 FROM messages m
                      WHERE m.id = evolution_outbox.message_id AND m.role = 'assistant'
                  )
                  AND (status = 'pending'
                       OR (status = 'sending' AND dispatch_started_at IS NULL))
                """, conversationId);
        List<UUID> messageIds = jdbc.query("""
                INSERT INTO messages (conversation_id, role, content, delivery_key)
                SELECT id, 'agent', ?, ? FROM conversations
                WHERE id = ? AND organization_id = ?
                ON CONFLICT (delivery_key) WHERE delivery_key IS NOT NULL DO NOTHING
                RETURNING id
                """, (result, row) -> result.getObject("id", UUID.class),
                content, deliveryKey, conversationId, organizationId);
        if (messageIds.isEmpty()) {
            List<Map<String, Object>> duplicate = jdbc.queryForList("""
                    SELECT m.id AS message_id, o.id AS outbox_id, o.status
                    FROM messages m
                    LEFT JOIN evolution_outbox o ON o.message_id = m.id
                    WHERE m.delivery_key = ? AND m.conversation_id = ?
                    """, deliveryKey, conversationId);
            if (!duplicate.isEmpty()) return existingAgentReply(duplicate.get(0));
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Agent message was not accepted.");
        }
        UUID messageId = messageIds.get(0);
        jdbc.update("UPDATE conversations SET updated_at = now() WHERE id = ? AND organization_id = ?",
                conversationId, organizationId);
        if (!"whatsapp".equalsIgnoreCase(String.valueOf(conversation.get("channel")).trim())) {
            return Map.of("id", messageId, "duplicate", false);
        }

        List<Map<String, Object>> sourceInstances = jdbc.queryForList("""
                SELECT source_instance FROM messages
                WHERE conversation_id = ? AND role = 'customer' AND source_instance <> ''
                ORDER BY created_at DESC LIMIT 1
                """, conversationId);
        String sourceInstance = sourceInstances.isEmpty()
                ? ""
                : nullToEmpty(String.valueOf(sourceInstances.get(0).get("source_instance")));
        List<Map<String, Object>> knownDestinations = jdbc.queryForList("""
                SELECT destination_instance, destination_number FROM evolution_outbox
                WHERE conversation_id = ? AND destination_instance <> '' AND destination_number <> ''
                ORDER BY created_at DESC LIMIT 1
                """, conversationId);
        String destinationInstance = !sourceInstance.isBlank()
                ? sourceInstance
                : knownDestinations.isEmpty()
                        ? ""
                        : nullToEmpty(String.valueOf(knownDestinations.get(0).get("destination_instance")));
        String destinationNumber = !knownDestinations.isEmpty()
                ? nullToEmpty(String.valueOf(knownDestinations.get(0).get("destination_number")))
                : nullToEmpty(String.valueOf(conversation.get("external_id")));
        boolean canDispatch = !destinationInstance.isBlank() && !destinationNumber.isBlank();
        String deliveryStatus = canDispatch ? "pending" : "failed";
        String deliveryError = canDispatch
                ? null
                : destinationInstance.isBlank()
                        ? "No Evolution instance was found for this conversation."
                        : "No recipient was found for this conversation.";
        Map<String, Object> outbox = jdbc.queryForMap("""
                INSERT INTO evolution_outbox (
                    message_id, conversation_id, organization_id, delivery_key,
                    destination_instance, destination_number, payload_text, status, last_error
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                RETURNING id, status, created_at::text AS created_at
                """, messageId, conversationId, organizationId,
                deliveryKey, destinationInstance, destinationNumber, content, deliveryStatus, deliveryError);
        UUID outboxId = (UUID) outbox.get("id");
        eventPublisher.publishEvent(new OutboxCreatedEvent(
                outboxId, String.valueOf(outbox.get("status")), String.valueOf(outbox.get("created_at"))));
        return Map.of("id", messageId, "outboxId", outboxId,
                "status", deliveryStatus, "duplicate", false);
    }

    @PatchMapping("/organizations/{organizationId}/conversations/{conversationId}/status")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void updateConversationStatus(
            @PathVariable UUID organizationId,
            @PathVariable UUID conversationId,
            @AuthenticationPrincipal Jwt jwt,
            @RequestBody StatusRequest request) {
        requireRole(organizationId, jwt.getSubject(), Set.of("owner", "admin", "agent"));
        if (!List.of("open", "pending", "closed").contains(request.status())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported conversation status.");
        }
        int updated = jdbc.update("""
                UPDATE conversations SET status = ?, updated_at = now()
                WHERE id = ? AND organization_id = ?
                """, request.status(), conversationId, organizationId);
        if (updated == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Conversation not found.");
        }
    }

    @PatchMapping("/organizations/{organizationId}/conversations/{conversationId}/human-takeover")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void updateHumanTakeover(
            @PathVariable UUID organizationId,
            @PathVariable UUID conversationId,
            @AuthenticationPrincipal Jwt jwt,
            @RequestBody HumanTakeoverRequest request) {
        requireRole(organizationId, jwt.getSubject(), Set.of("owner", "admin", "agent"));
        if (request.humanTakeover() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "humanTakeover is required.");
        }
        int updated = jdbc.update("""
                UPDATE conversations SET human_takeover = ?, updated_at = now()
                WHERE id = ? AND organization_id = ?
                """, request.humanTakeover(), conversationId, organizationId);
        if (updated == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Conversation not found.");
        }
        if (request.humanTakeover()) {
            jdbc.update("""
                    UPDATE evolution_outbox
                    SET status = 'cancelled', last_error = 'Human takeover activated.',
                        lease_token = NULL, lease_until = NULL, dispatch_started_at = NULL,
                        updated_at = now()
                    WHERE conversation_id = ?
                      AND EXISTS (
                          SELECT 1 FROM messages m
                          WHERE m.id = evolution_outbox.message_id AND m.role = 'assistant'
                      )
                      AND (status = 'pending'
                           OR (status = 'sending' AND dispatch_started_at IS NULL))
                    """, conversationId);
        }
    }

    @PostMapping("/organizations/{organizationId}/knowledge")
    Map<String, Object> addKnowledge(
            @PathVariable UUID organizationId,
            @AuthenticationPrincipal Jwt jwt,
            @RequestBody KnowledgeRequest request) {
        requireRole(organizationId, jwt.getSubject(), Set.of("owner", "admin"));
        String title = requiredText(request.title(), "Document title is required.");
        String content = requiredText(request.content(), "Document content is required.");
        UUID documentId = jdbc.queryForObject("""
                INSERT INTO knowledge_documents (organization_id, title, content)
                VALUES (?, ?, ?) RETURNING id
                """, UUID.class, organizationId, title, content);
        return Map.of("id", documentId, "title", title);
    }

    @GetMapping("/organizations/{organizationId}/knowledge/search")
    List<Map<String, Object>> searchKnowledge(
            @PathVariable UUID organizationId,
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam String q) {
        requireMember(organizationId, jwt.getSubject());
        String query = requiredText(q, "Search text is required.");
        return jdbc.queryForList("""
                SELECT id, title,
                       ts_headline('simple', content, plainto_tsquery('simple', ?)) AS excerpt,
                       ts_rank(to_tsvector('simple', title || ' ' || content),
                               plainto_tsquery('simple', ?)) AS rank
                FROM knowledge_documents
                WHERE organization_id = ?
                  AND to_tsvector('simple', title || ' ' || content)
                      @@ plainto_tsquery('simple', ?)
                ORDER BY rank DESC
                LIMIT 20
                """, query, query, organizationId, query);
    }

    @PostMapping("/internal/inbound")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Transactional
    Map<String, Object> inbound(
            @RequestHeader(value = "X-Worker-Key", required = false) String suppliedKey,
            @RequestBody InboundRequest request) {
        requireWorkerKey(suppliedKey);
        UUID organizationId = request.organizationId();
        String channel = requiredText(request.channel(), "Channel is required.");
        String externalId = requiredText(request.externalId(), "External message ID is required.");
        String content = requiredText(request.content(), "Message content is required.");
        String sourceInstance = nullToEmpty(request.sourceInstance());
        UUID conversationId = jdbc.queryForObject("""
                INSERT INTO conversations (organization_id, channel, external_id, contact_name)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (organization_id, channel, external_id)
                DO UPDATE SET
                    contact_name = CASE
                        WHEN conversations.contact_name = '' THEN EXCLUDED.contact_name
                        ELSE conversations.contact_name
                    END,
                    updated_at = now()
                RETURNING id
                """, UUID.class, organizationId, channel, externalId, nullToEmpty(request.contactName()));
        String externalMessageId = request.externalMessageId();
        if (externalMessageId != null && !externalMessageId.isBlank()) {
            List<UUID> inserted = jdbc.query("""
                    INSERT INTO messages (
                        conversation_id, role, content, external_message_id,
                        source_organization_id, source_channel, source_instance
                    )
                    VALUES (?, 'customer', ?, ?, ?, ?, ?)
                    ON CONFLICT (
                        source_organization_id, source_channel, source_instance, external_message_id
                    ) WHERE external_message_id IS NOT NULL DO NOTHING
                    RETURNING id
                    """, (result, row) -> result.getObject("id", UUID.class),
                    conversationId, content, externalMessageId.trim(), organizationId, channel, sourceInstance);
            if (inserted.isEmpty()) {
                Boolean humanTakeover = jdbc.queryForObject(
                        "SELECT human_takeover FROM conversations WHERE id = ?", Boolean.class, conversationId);
                return Map.of("conversationId", conversationId, "duplicate", true,
                        "humanTakeover", Boolean.TRUE.equals(humanTakeover));
            }
        } else {
            jdbc.update("INSERT INTO messages (conversation_id, role, content) VALUES (?, 'customer', ?)",
                    conversationId, content);
        }
        Boolean humanTakeover = jdbc.queryForObject(
                "SELECT human_takeover FROM conversations WHERE id = ?", Boolean.class, conversationId);
        return Map.of("conversationId", conversationId, "duplicate", false,
                "humanTakeover", Boolean.TRUE.equals(humanTakeover));
    }

    @PostMapping("/internal/conversations/{conversationId}/reply")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    Map<String, Object> addAssistantReply(
            @RequestHeader(value = "X-Worker-Key", required = false) String suppliedKey,
            @PathVariable UUID conversationId,
            @RequestBody ReplyRequest request) {
        requireWorkerKey(suppliedKey);
        String content = requiredText(request.content(), "Reply content is required.");
        Map<String, Object> conversation = jdbc.queryForMap("""
                SELECT organization_id, external_id, channel, human_takeover
                FROM conversations WHERE id = ? FOR UPDATE
                """, conversationId);
        if (Boolean.TRUE.equals(conversation.get("human_takeover"))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Human takeover is active.");
        }
        String deliveryKey = request.deliveryKey();
        if (deliveryKey != null && !deliveryKey.isBlank()) {
            List<Map<String, Object>> existing = jdbc.queryForList("""
                    SELECT m.id AS message_id, o.id AS outbox_id, o.status
                    FROM messages m
                    LEFT JOIN evolution_outbox o ON o.message_id = m.id
                    WHERE m.delivery_key = ?
                    """, deliveryKey.trim());
            if (!existing.isEmpty()) {
                Map<String, Object> row = existing.get(0);
                Map<String, Object> result = new java.util.HashMap<>();
                result.put("id", row.get("message_id"));
                result.put("duplicate", true);
                if (row.get("outbox_id") != null) {
                    result.put("outboxId", row.get("outbox_id"));
                    result.put("status", row.get("status"));
                }
                return result;
            }
        }
        List<UUID> messageIds = jdbc.query("""
                INSERT INTO messages (conversation_id, role, content, delivery_key)
                SELECT id, 'assistant', ?, ? FROM conversations
                WHERE id = ? AND human_takeover = FALSE
                ON CONFLICT (delivery_key) WHERE delivery_key IS NOT NULL DO NOTHING
                RETURNING id
                """, (result, row) -> result.getObject("id", UUID.class), content,
                deliveryKey == null || deliveryKey.isBlank() ? null : deliveryKey.trim(), conversationId);
        if (messageIds.isEmpty()) {
            List<Map<String, Object>> existing = jdbc.queryForList("""
                    SELECT m.id AS message_id, o.id AS outbox_id, o.status
                    FROM messages m
                    LEFT JOIN evolution_outbox o ON o.message_id = m.id
                    WHERE m.delivery_key = ?
                    """, deliveryKey == null ? "" : deliveryKey.trim());
            if (!existing.isEmpty()) {
                Map<String, Object> row = existing.get(0);
                Map<String, Object> result = new java.util.HashMap<>();
                result.put("id", row.get("message_id"));
                result.put("duplicate", true);
                if (row.get("outbox_id") != null) {
                    result.put("outboxId", row.get("outbox_id"));
                    result.put("status", row.get("status"));
                }
                return result;
            }
            throw new ResponseStatusException(HttpStatus.CONFLICT, "AI reply was not accepted.");
        }
        UUID messageId = messageIds.get(0);
        jdbc.update("UPDATE conversations SET updated_at = now() WHERE id = ?", conversationId);
        if (deliveryKey == null || deliveryKey.isBlank()
                || !"whatsapp".equalsIgnoreCase(String.valueOf(conversation.get("channel")).trim())) {
            return Map.of("id", messageId, "duplicate", false);
        }
        String destinationInstance = request.destinationInstance() == null
                ? ""
                : request.destinationInstance().trim();
        boolean hasDestination = request.destinationNumber() != null
                && !request.destinationNumber().isBlank();
        String destinationNumber = hasDestination
                ? request.destinationNumber().trim()
                : String.valueOf(conversation.get("external_id"));
        boolean canDispatch = !destinationInstance.isBlank() && hasDestination;
        String deliveryStatus = canDispatch ? "pending" : "failed";
        String deliveryError = canDispatch
                ? null
                : !hasDestination
                        ? "No valid Evolution recipient was resolved; AI reply was saved without delivery."
                        : "No Evolution instance was configured; AI reply was saved without delivery.";
        Map<String, Object> outbox = jdbc.queryForMap("""
                INSERT INTO evolution_outbox (
                    message_id, conversation_id, organization_id, delivery_key,
                    destination_instance, destination_number, payload_text, status, last_error
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                RETURNING id, status, created_at::text AS created_at
                """, messageId, conversationId, conversation.get("organization_id"),
                deliveryKey.trim(), destinationInstance, destinationNumber, content, deliveryStatus, deliveryError);
        UUID outboxId = (UUID) outbox.get("id");
        eventPublisher.publishEvent(new OutboxCreatedEvent(
                outboxId, String.valueOf(outbox.get("status")), String.valueOf(outbox.get("created_at"))));
        return Map.of("id", messageId, "outboxId", outboxId, "status", deliveryStatus, "duplicate", false);
    }

    @GetMapping("/internal/conversations/{conversationId}/control")
    Map<String, Object> conversationControl(
            @RequestHeader(value = "X-Worker-Key", required = false) String suppliedKey,
            @PathVariable UUID conversationId) {
        requireWorkerKey(suppliedKey);
        Map<String, Object> row = jdbc.queryForMap("""
                SELECT c.organization_id, c.external_id, c.human_takeover,
                       c.status, c.contact_name
                FROM conversations c WHERE c.id = ?
                """, conversationId);
        return Map.of(
                "organizationId", row.get("organization_id"),
                "externalId", row.get("external_id"),
                "humanTakeover", Boolean.TRUE.equals(row.get("human_takeover")),
                "status", row.get("status"),
                "contactName", row.get("contact_name"));
    }

    @PostMapping("/internal/outbox/{outboxId}/delivered")
    Map<String, String> markOutboxDelivered(
            @RequestHeader(value = "X-Worker-Key", required = false) String suppliedKey,
            @PathVariable UUID outboxId,
            @RequestBody OutboxResultRequest request) {
        requireWorkerKey(suppliedKey);
        List<Map<String, Object>> deliveries = jdbc.queryForList("""
                UPDATE evolution_outbox
                SET status = 'delivered', delivered_at = now(), last_error = NULL,
                    lease_token = NULL, lease_until = NULL, updated_at = now()
                WHERE id = ? AND status = 'sending'
                  AND lease_token::text = ? AND dispatch_started_at IS NOT NULL
                RETURNING status, delivered_at::text AS delivered_at
                """, outboxId, request.leaseToken());
        if (deliveries.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Outbox lease is no longer active.");
        }
        Map<String, Object> delivery = deliveries.get(0);
        logger.info("outbox.confirmed outboxId={} confirmedAt={}", outboxId, delivery.get("delivered_at"));
        return Map.of("status", String.valueOf(delivery.get("status")));
    }

    @PostMapping("/internal/outbox/{outboxId}/failed")
    @Transactional
    Map<String, String> markOutboxFailed(
            @RequestHeader(value = "X-Worker-Key", required = false) String suppliedKey,
            @PathVariable UUID outboxId,
            @RequestBody OutboxResultRequest request) {
        requireWorkerKey(suppliedKey);
        String error = safeOutboxError(request.error());
        boolean permanentFailure = isPermanentOutboxError(error);
        List<Map<String, Object>> outboxRows = jdbc.queryForList("""
                SELECT o.conversation_id, m.role
                FROM evolution_outbox o
                JOIN messages m ON m.id = o.message_id
                WHERE o.id = ?
                """, outboxId);
        if (outboxRows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Outbox lease is no longer active.");
        }
        UUID conversationId = (UUID) outboxRows.get(0).get("conversation_id");
        boolean agentMessage = "agent".equals(outboxRows.get(0).get("role"));
        List<Boolean> takeoverValues = jdbc.query("""
                SELECT human_takeover FROM conversations WHERE id = ? FOR UPDATE
                """, (result, row) -> result.getBoolean("human_takeover"), conversationId);
        if (takeoverValues.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Outbox lease is no longer active.");
        }
        List<String> statuses = jdbc.query("""
                UPDATE evolution_outbox
                SET status = CASE
                        WHEN ? THEN 'cancelled'
                        WHEN ? OR attempts >= 5 THEN 'failed'
                        ELSE 'pending'
                    END,
                    next_attempt_at = now() + (LEAST(power(2, attempts)::int, 30) * interval '1 minute'),
                    last_error = ?, lease_token = NULL, lease_until = NULL, updated_at = now()
                WHERE id = ? AND conversation_id = ? AND status = 'sending'
                  AND lease_token::text = ? AND dispatch_started_at IS NOT NULL
                RETURNING status
                """, (result, row) -> result.getString("status"),
                Boolean.TRUE.equals(takeoverValues.get(0)) && !agentMessage,
                permanentFailure, error, outboxId, conversationId, request.leaseToken());
        if (statuses.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Outbox lease is no longer active.");
        }
        return Map.of("status", statuses.get(0));
    }

    @PostMapping("/internal/outbox/{outboxId}/begin-dispatch")
    @Transactional
    Map<String, Object> beginOutboxDispatch(
            @RequestHeader(value = "X-Worker-Key", required = false) String suppliedKey,
            @PathVariable UUID outboxId,
            @RequestBody OutboxResultRequest request) {
        requireWorkerKey(suppliedKey);
        List<Map<String, Object>> outboxRows = jdbc.queryForList("""
                SELECT o.conversation_id, m.role
                FROM evolution_outbox o
                JOIN messages m ON m.id = o.message_id
                WHERE o.id = ?
                """, outboxId);
        if (outboxRows.isEmpty()) return Map.of("authorized", false);

        UUID conversationId = (UUID) outboxRows.get(0).get("conversation_id");
        boolean agentMessage = "agent".equals(outboxRows.get(0).get("role"));
        List<Boolean> takeoverValues = jdbc.query("""
                SELECT human_takeover FROM conversations WHERE id = ? FOR UPDATE
                """, (result, row) -> result.getBoolean("human_takeover"), conversationId);
        if (takeoverValues.isEmpty()) return Map.of("authorized", false);

        List<Map<String, Object>> deliveries = jdbc.queryForList("""
                SELECT status, lease_until > now() AS lease_active, dispatch_started_at
                FROM evolution_outbox
                WHERE id = ? AND conversation_id = ? AND lease_token::text = ?
                FOR UPDATE
                """, outboxId, conversationId, request.leaseToken());
        if (deliveries.isEmpty()) return Map.of("authorized", false);

        Map<String, Object> delivery = deliveries.get(0);
        if (!"sending".equals(delivery.get("status"))
                || !Boolean.TRUE.equals(delivery.get("lease_active"))) {
            return Map.of("authorized", false);
        }
        if (delivery.get("dispatch_started_at") != null) {
            return Map.of("authorized", true);
        }
        if (Boolean.TRUE.equals(takeoverValues.get(0)) && !agentMessage) {
            return Map.of("authorized", false);
        }

        int started = jdbc.update("""
                UPDATE evolution_outbox
                SET dispatch_started_at = now(), updated_at = now()
                WHERE id = ? AND conversation_id = ? AND status = 'sending'
                  AND lease_token::text = ? AND lease_until > now()
                  AND dispatch_started_at IS NULL
                """, outboxId, conversationId, request.leaseToken());
        logger.info("outbox.authorization outboxId={} authorized={}", outboxId, started == 1);
        return Map.of("authorized", started == 1);
    }

    @PostMapping("/internal/outbox/claim")
    @Transactional
    Map<String, Object> claimOutbox(
            @RequestHeader(value = "X-Worker-Key", required = false) String suppliedKey) {
        requireWorkerKey(suppliedKey);
        jdbc.update("""
                UPDATE evolution_outbox
                SET status = 'failed',
                    last_error = COALESCE(last_error, 'Delivery attempt limit reached.'),
                    lease_token = NULL, lease_until = NULL, updated_at = now()
                WHERE attempts >= 5
                  AND ((status = 'pending' AND next_attempt_at <= now())
                       OR (status = 'sending' AND lease_until <= now()))
                """);
        UUID leaseToken = UUID.randomUUID();
        List<Map<String, Object>> claimed = jdbc.queryForList("""
                WITH candidate AS (
                    SELECT o.id
                    FROM evolution_outbox o
                    JOIN conversations c ON c.id = o.conversation_id
                    JOIN messages m ON m.id = o.message_id
                    WHERE (c.human_takeover = FALSE OR m.role = 'agent')
                      AND o.attempts < 5
                      AND ((o.status = 'pending' AND o.next_attempt_at <= now())
                           OR (o.status = 'sending' AND o.lease_until <= now()))
                    ORDER BY o.next_attempt_at, o.created_at
                    LIMIT 1
                    FOR UPDATE OF c SKIP LOCKED
                )
                UPDATE evolution_outbox o
                SET status = 'sending', attempts = o.attempts + 1,
                    lease_token = ?::uuid, lease_until = now() + interval '2 minutes',
                    dispatch_started_at = NULL, updated_at = now()
                FROM candidate
                WHERE o.id = candidate.id
                  AND o.attempts < 5
                  AND ((o.status = 'pending' AND o.next_attempt_at <= now())
                       OR (o.status = 'sending' AND o.lease_until <= now()))
                RETURNING o.id, o.destination_instance, o.destination_number,
                          o.payload_text, o.lease_token, o.created_at,
                          EXTRACT(EPOCH FROM (clock_timestamp() - o.created_at)) * 1000
                              AS created_to_claim_ms
                """, leaseToken);
        if (claimed.isEmpty()) return Map.of("claimed", false);
        Map<String, Object> delivery = new java.util.HashMap<>(claimed.get(0));
        delivery.put("claimed", true);
        return delivery;
    }

    @PostMapping("/internal/knowledge/search")
    List<Map<String, Object>> internalKnowledgeSearch(
            @RequestHeader(value = "X-Worker-Key", required = false) String suppliedKey,
            @RequestBody InternalSearchRequest request) {
        requireWorkerKey(suppliedKey);
        String query = requiredText(request.query(), "Search text is required.");
        return jdbc.queryForList("""
                SELECT title, content
                FROM knowledge_documents
                WHERE organization_id = ?
                  AND to_tsvector('simple', title || ' ' || content)
                      @@ plainto_tsquery('simple', ?)
                ORDER BY ts_rank(to_tsvector('simple', title || ' ' || content),
                                 plainto_tsquery('simple', ?)) DESC
                LIMIT 5
                """, request.organizationId(), query, query);
    }

    private void requireMember(UUID organizationId, String userId) {
        Boolean isMember = jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM organization_members
                    WHERE organization_id = ? AND user_id = ?::uuid
                )
                """, Boolean.class, organizationId, userId);
        if (!Boolean.TRUE.equals(isMember)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Organization access denied.");
        }
    }

    private String requireRole(UUID organizationId, String userId, Set<String> allowedRoles) {
        List<String> roles = jdbc.query("""
                SELECT role FROM organization_members
                WHERE organization_id = ? AND user_id = ?::uuid
                """, (result, row) -> result.getString("role"), organizationId, userId);
        if (roles.isEmpty() || !allowedRoles.contains(roles.get(0))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Organization access denied.");
        }
        return roles.get(0);
    }

    private String memberRole(UUID organizationId, UUID userId) {
        List<String> roles = jdbc.query("""
                SELECT role FROM organization_members
                WHERE organization_id = ? AND user_id = ?
                """, (result, row) -> result.getString("role"), organizationId, userId);
        if (roles.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Organization member not found.");
        }
        return roles.get(0);
    }

    private void requireAnotherOwnerIfDemoting(UUID organizationId, String currentRole, String newRole) {
        if (!"owner".equals(currentRole) || "owner".equals(newRole)) return;
        Integer owners = jdbc.queryForObject("""
                SELECT count(*) FROM organization_members
                WHERE organization_id = ? AND role = 'owner'
                """, Integer.class, organizationId);
        if (owners != null && owners <= 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The organization must have at least one owner.");
        }
    }

    private void lockOrganization(UUID organizationId) {
        List<UUID> organizations = jdbc.query("""
                SELECT id FROM organizations WHERE id = ? FOR UPDATE
                """, (result, row) -> result.getObject("id", UUID.class), organizationId);
        if (organizations.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Organization not found.");
        }
    }

    private static String hashToken(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable.", exception);
        }
    }

    private void requireConversation(UUID organizationId, UUID conversationId) {
        Boolean exists = jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM conversations
                    WHERE organization_id = ? AND id = ?
                )
                """, Boolean.class, organizationId, conversationId);
        if (!Boolean.TRUE.equals(exists)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Conversation not found.");
        }
    }

    private void requireWorkerKey(String suppliedKey) {
        if (workerApiKey.isBlank() || suppliedKey == null
                || !MessageDigest.isEqual(workerApiKey.getBytes(StandardCharsets.UTF_8),
                suppliedKey.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid worker credentials.");
        }
    }

    private static String requiredText(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
        }
        return value.trim();
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private static boolean isPermanentOutboxError(String error) {
        return error != null
                && error.matches("(?is).*\\bHTTP\\s+(400|401|403|404)\\b.*");
    }

    private static Map<String, Object> existingAgentReply(Map<String, Object> row) {
        Map<String, Object> result = new java.util.HashMap<>();
        result.put("id", row.get("message_id"));
        result.put("duplicate", true);
        if (row.get("outbox_id") != null) {
            result.put("outboxId", row.get("outbox_id"));
            result.put("status", row.get("status"));
        }
        return result;
    }

    private static String safeOutboxError(String value) {
        if (value == null || value.isBlank()) return "Evolution delivery failed.";
        String sanitized = value.trim()
                .replaceAll("(?i)(apikey|authorization|token|secret)\\s*[:=]\\s*\\S+", "$1=[redacted]")
                .replaceAll("https?://\\S+", "[url]")
                .replaceAll("(?<!\\w)\\+?\\d[\\d\\s().-]{6,}\\d(?!\\w)", "[number]");
        return sanitized.substring(0, Math.min(sanitized.length(), 300));
    }

    public record OrganizationRequest(String name) {}
    public record InvitationRequest(String email, String role) {}
    public record AcceptInvitationRequest(String token) {}
    public record MemberRoleRequest(String role) {}
    public record KnowledgeRequest(String title, String content) {}
    public record InboundRequest(UUID organizationId, String channel, String externalId, String contactName,
                                 String content, String externalMessageId, String sourceInstance) {
        public InboundRequest(UUID organizationId, String channel, String externalId,
                              String contactName, String content) {
            this(organizationId, channel, externalId, contactName, content, null, null);
        }
    }
    public record ReplyRequest(String content, String deliveryKey, String destinationInstance,
                               String destinationNumber) {
        public ReplyRequest(String content) {
            this(content, null, null, null);
        }
    }
    public record InternalSearchRequest(UUID organizationId, String query) {}
    public record StatusRequest(String status) {}
    public record HumanTakeoverRequest(Boolean humanTakeover) {}
    public record OutboxResultRequest(String leaseToken, String error) {}
}
