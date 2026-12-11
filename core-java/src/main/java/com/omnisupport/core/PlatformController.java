package com.omnisupport.core;

import org.springframework.beans.factory.annotation.Value;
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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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
        requireRole(organizationId, jwt.getSubject(), Set.of("owner", "admin", "agent"));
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

    public record OrganizationRequest(String name) {}
    public record InvitationRequest(String email, String role) {}
    public record AcceptInvitationRequest(String token) {}
    public record MemberRoleRequest(String role) {}
    public record KnowledgeRequest(String title, String content) {}
    public record InboundRequest(UUID organizationId, String channel, String externalId, String contactName, String content) {}
    public record ReplyRequest(String content) {}
    public record InternalSearchRequest(UUID organizationId, String query) {}
    public record StatusRequest(String status) {}
}
