package com.clientintake.coreapi.support

import com.clientintake.coreapi.auth.InvalidTokenReason
import com.clientintake.coreapi.auth.TokenCheck
import com.clientintake.coreapi.auth.TokenVerifier
import io.micronaut.context.annotation.Requires
import jakarta.inject.Singleton

/**
 * Stands in for Firebase in Micronaut tests (FirebaseTokenVerifier is off in the test environment). `valid-<uid>` is a good token for that uid; `expired`, `revoked`,
 * and `unverified-email` fail for that reason; anything else is invalid.
 */
@Singleton
@Requires(env = ["test"])
class FakeTokenVerifier : TokenVerifier {
    override fun verify(token: String): TokenCheck =
        when {
            token.startsWith("valid-") -> TokenCheck.Valid(token.removePrefix("valid-"))
            token == "expired" -> TokenCheck.Invalid(InvalidTokenReason.EXPIRED)
            token == "revoked" -> TokenCheck.Invalid(InvalidTokenReason.REVOKED)
            token == "unverified-email" -> TokenCheck.Invalid(InvalidTokenReason.EMAIL_NOT_VERIFIED)
            else -> TokenCheck.Invalid(InvalidTokenReason.INVALID)
        }
}
