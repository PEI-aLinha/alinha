package pt.alinha.core.access.internal

import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.oauth2.core.OAuth2ErrorCodes
import org.springframework.security.oauth2.core.OAuth2TokenValidator
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult
import org.springframework.security.oauth2.jwt.Jwt
import pt.alinha.core.identity.UserDirectory

/**
 * Rejects a token whose `sub` is the audit trail's reserved actor for jobs and listeners (#79), so a person can never
 * be recorded, or named, as "Sistema". The decoder fails, and the request gets a 401.
 */
class ReservedSubjectValidator : OAuth2TokenValidator<Jwt> {
    override fun validate(token: Jwt): OAuth2TokenValidatorResult =
        if (token.subject == UserDirectory.SYSTEM_SUBJECT) {
            OAuth2TokenValidatorResult.failure(RESERVED_SUBJECT)
        } else {
            OAuth2TokenValidatorResult.success()
        }

    private companion object {
        val RESERVED_SUBJECT = OAuth2Error(OAuth2ErrorCodes.INVALID_TOKEN, "The token subject is reserved", null)
    }
}
