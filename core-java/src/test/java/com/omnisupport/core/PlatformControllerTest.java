package com.omnisupport.core;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.ResponseStatusException;

import java.util.HashMap;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PlatformControllerTest {

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PlatformController controller = new PlatformController(jdbc, "worker-key");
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
        when(jdbc.queryForObject(anyString(), org.mockito.ArgumentMatchers.eq(Boolean.class),
                any(Object[].class))).thenReturn(true);
        when(jdbc.queryForObject(anyString(), org.mockito.ArgumentMatchers.eq(UUID.class),
                any(Object[].class))).thenReturn(messageId);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);

        Map<String, Object> result = controller.sendAgentMessage(organizationId, UUID.randomUUID(),
                jwt("agent@example.com"), new PlatformController.ReplyRequest("A reply"));

        assertEquals(messageId, result.get("id"));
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

    private Jwt jwt(String email) {
        return Jwt.withTokenValue("test-token")
                .header("alg", "ES256")
                .claim("sub", userId.toString())
                .claim("email", email)
                .build();
    }
}
