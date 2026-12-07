package pt.alinha.core.tenant

import pt.alinha.pluginapi.TenantId
import java.time.Instant
import java.util.UUID

/** A new invitation. [token] is the secret for the link; it is shown once and only its hash is stored. */
data class IssuedInvitation(val id: UUID, val email: String, val token: String, val createdAt: Instant, val expiresAt: Instant)

/** An invitation that was neither accepted nor revoked. [expired] ones stay listed so they can be sent again. */
data class PendingInvitation(val id: UUID, val email: String, val createdAt: Instant, val expiresAt: Instant, val expired: Boolean)

/** An invitation as its invitee sees it before accepting (organization#38): who invited them, and until when. */
data class InvitationPreview(val invitedBy: String, val expiresAt: Instant)

/** A person with an account in the organization. [role] is `responsible` or `analyst`. */
data class TenantMember(val subject: String, val email: String?, val name: String?, val role: String)

/**
 * Who belongs to the current organization, and analyst invitations (ADR 0007, organization#6). The organization
 * plugin owns the endpoints and their permissions; the core owns the invitation secrets and the one step a plugin
 * cannot take: giving an account a tenant.
 *
 * **The core checks the tenant, not the caller's role.** Only the Designated Officer may invite, revoke and remove:
 * the calling plugin's endpoints must enforce it with `@RequiresPermission`, and test that an analyst is refused.
 *
 * Refusals are [org.springframework.web.ErrorResponseException]s whose Problem Details body has a `code`, as in
 * [TenantProvisioning]: the calling plugin must render `e.body` with `e.headers` and `e.statusCode`.
 */
interface TenantMembership {
    /**
     * Invites [email] to the current tenant as an analyst. Valid for `alinha.invitations.ttl` (7 days) and once. A
     * pending invitation to the same email is revoked: inviting again is how an invitation is sent again.
     *
     * @throws org.springframework.web.ErrorResponseException 422 `INVALID_EMAIL`; 409 `ALREADY_MEMBER` when the
     *   email's account is already in this organization; 409 `INVITEE_HAS_ORGANIZATION` when it belongs to another one
     *   or is a consultant, so it could never accept; 429 `TOO_MANY_INVITATIONS` with `Retry-After` over
     *   `alinha.invitations.max-per-hour` (20) for the organization; 503 `IDENTITY_UNAVAILABLE` with `Retry-After`
     *   when the identity provider cannot tell.
     */
    fun invite(email: String): IssuedInvitation

    /** The current tenant's pending invitations, newest first. */
    fun pendingInvitations(): List<PendingInvitation>

    /** @throws org.springframework.web.ErrorResponseException 404 `INVITATION_NOT_FOUND` (not pending in this tenant). */
    fun revokeInvitation(invitationId: UUID)

    /**
     * The calling account accepts the invitation of [token] and joins its tenant as an analyst. Call it from a
     * [TenantAgnostic] endpoint, outside any transaction. The caller must be a `registrant` with no tenant and a
     * verified email equal to the invited one. Its token stays stale until the client refreshes it.
     *
     * @throws org.springframework.web.ErrorResponseException 404 `INVITATION_NOT_FOUND` (unknown or revoked),
     *   410 `INVITATION_EXPIRED`, 409 `INVITATION_ALREADY_USED`, 403 `INVITATION_FOR_ANOTHER_EMAIL`,
     *   409 `ORGANIZATION_ALREADY_EXISTS` (the account already has an organization), 503 `REGISTRATION_BUSY` or
     *   `IDENTITY_UNAVAILABLE` with `Retry-After`.
     * @throws org.springframework.security.access.AccessDeniedException when the caller is not a `registrant`.
     */
    fun acceptForCurrentUser(token: String): TenantId

    /**
     * The invitation of [token], before the calling account accepts it (organization#38): runs [read] as the
     * invitation's tenant, in a read-only transaction, so the calling plugin can name the organization and who invited.
     * Changes nothing. The same caller checks and refusals as [acceptForCurrentUser], in the same order, so whoever
     * holds a forwarded link learns nothing (403 `INVITATION_FOR_ANOTHER_EMAIL` before any state). Call it from a
     * [TenantAgnostic] endpoint, outside any transaction; [read] must only read, and only its own plugin's data.
     *
     * The default refuses, so test doubles that plugins wrote before this method keep compiling; the core implements it.
     */
    fun <T> previewForCurrentUser(token: String, read: (InvitationPreview) -> T): T =
        throw UnsupportedOperationException("previewForCurrentUser is not implemented by ${this::class.simpleName}")

    /** Everyone with an account in the current tenant. Consultants are not members: they are assigned. */
    fun members(): List<TenantMember>

    /**
     * Removes an analyst from the current tenant and ends their sessions. The account itself stays, as a new account
     * that may accept another invitation or register an organization of its own.
     *
     * @throws org.springframework.web.ErrorResponseException 404 `MEMBER_NOT_FOUND` (not an analyst of this tenant),
     *   503 `IDENTITY_UNAVAILABLE`.
     */
    fun removeAnalyst(subject: String)
}
