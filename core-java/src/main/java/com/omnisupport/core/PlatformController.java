package com.omnisupport.core;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api")
public class PlatformController {

    private final JdbcTemplate jdbc;
    private final String workerApiKey;

    public PlatformController(JdbcTemplate jdbc, @Value("${omnisupport.worker.api-key}") String workerApiKey) {
        this.jdbc = jdbc;
        this.workerApiKey = workerApiKey;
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

    @PostMapping("/organizations")
    Map<String, Object> createOrganization(@AuthenticationPrincipal Jwt jwt, @RequestBody OrganizationRequest request) {
        String name = requiredText(request.name(), "Organization name is required.");
        UUID organizationId = jdbc.queryForObject(
                "INSERT INTO organizations (name) VALUES (?) RETURNING id", UUID.class, name);
        jdbc.update("INSERT INTO organization_members (organization_id, user_id) VALUES (?, ?::uuid)",
                organizationId, jwt.getSubject());
        return Map.of("id", organizationId, "name", name);
    }

    @GetMapping("/organizations/{organizationId}/conversations")
    List<Map<String, Object>> conversations(
            @PathVariable UUID organizationId, @AuthenticationPrincipal Jwt jwt) {
        requireMember(organizationId, jwt.getSubject());
        return jdbc.queryForList("""
                SELECT id, channel, external_id, contact_name, status, created_at, updated_at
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
                SELECT m.id, m.role, m.content, m.created_at
                FROM messages m
                JOIN conversations c ON c.id = m.conversation_id
                WHERE c.organization_id = ? AND c.id = ?
                ORDER BY m.created_at
                """, organizationId, conversationId);
    }

    @PostMapping("/organizations/{organizationId}/conversations/{conversationId}/messages")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> sendAgentMessage(
            @PathVariable UUID organizationId,
            @PathVariable UUID conversationId,
            @AuthenticationPrincipal Jwt jwt,
            @RequestBody ReplyRequest request) {
        requireMember(organizationId, jwt.getSubject());
        requireConversation(organizationId, conversationId);
        String content = requiredText(request.content(), "Message content is required.");
        UUID messageId = jdbc.queryForObject("""
                INSERT INTO messages (conversation_id, role, content)
                SELECT id, 'agent', ? FROM conversations
                WHERE id = ? AND organization_id = ?
                RETURNING id
                """, UUID.class, content, conversationId, organizationId);
        jdbc.update("UPDATE conversations SET updated_at = now() WHERE id = ? AND organization_id = ?",
                conversationId, organizationId);
        return Map.of("id", messageId);
    }

    @PatchMapping("/organizations/{organizationId}/conversations/{conversationId}/status")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void updateConversationStatus(
            @PathVariable UUID organizationId,
            @PathVariable UUID conversationId,
            @AuthenticationPrincipal Jwt jwt,
            @RequestBody StatusRequest request) {
        requireMember(organizationId, jwt.getSubject());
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

    @PostMapping("/organizations/{organizationId}/knowledge")
    Map<String, Object> addKnowledge(
            @PathVariable UUID organizationId,
            @AuthenticationPrincipal Jwt jwt,
            @RequestBody KnowledgeRequest request) {
        requireMember(organizationId, jwt.getSubject());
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
    Map<String, Object> inbound(
            @RequestHeader(value = "X-Worker-Key", required = false) String suppliedKey,
            @RequestBody InboundRequest request) {
        requireWorkerKey(suppliedKey);
        UUID organizationId = request.organizationId();
        String channel = requiredText(request.channel(), "Channel is required.");
        String externalId = requiredText(request.externalId(), "External message ID is required.");
        String content = requiredText(request.content(), "Message content is required.");
        UUID conversationId = jdbc.queryForObject("""
                INSERT INTO conversations (organization_id, channel, external_id, contact_name)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (organization_id, channel, external_id)
                DO UPDATE SET updated_at = now()
                RETURNING id
                """, UUID.class, organizationId, channel, externalId, nullToEmpty(request.contactName()));
        jdbc.update("INSERT INTO messages (conversation_id, role, content) VALUES (?, 'customer', ?)",
                conversationId, content);
        return Map.of("conversationId", conversationId);
    }

    @PostMapping("/internal/conversations/{conversationId}/reply")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> addAssistantReply(
            @RequestHeader(value = "X-Worker-Key", required = false) String suppliedKey,
            @PathVariable UUID conversationId,
            @RequestBody ReplyRequest request) {
        requireWorkerKey(suppliedKey);
        String content = requiredText(request.content(), "Reply content is required.");
        UUID messageId = jdbc.queryForObject("""
                INSERT INTO messages (conversation_id, role, content)
                VALUES (?, 'assistant', ?) RETURNING id
                """, UUID.class, conversationId, content);
        jdbc.update("UPDATE conversations SET updated_at = now() WHERE id = ?", conversationId);
        return Map.of("id", messageId);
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

    public record OrganizationRequest(String name) {}
    public record KnowledgeRequest(String title, String content) {}
    public record InboundRequest(UUID organizationId, String channel, String externalId, String contactName, String content) {}
    public record ReplyRequest(String content) {}
    public record InternalSearchRequest(UUID organizationId, String query) {}
    public record StatusRequest(String status) {}
}
