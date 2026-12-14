package com.clientintake.coreapi.support

import com.clientintake.coreapi.auth.InvalidTokenReason
import com.clientintake.coreapi.auth.TokenCheck
import com.clientintake.coreapi.auth.TokenVerifier
import io.micronaut.context.annotation.Requires
import jakarta.inject.Singleton

/** The email [FakeTokenVerifier] reports for a uid. */
fun fakeTokenEmail(uid: String) = "$uid@example.test"

/**
 * Stands in for Firebase in Micronaut tests (FirebaseTokenVerifier is off in the test environment). `valid-<uid>` is a
 * good token for that uid with a verified email ([fakeTokenEmail]); `unverified-<uid>` the same with an unverified
 * email; `no-email-<uid>` a good token with no email; `expired` and `revoked` fail for that reason; anything else is
 * invalid.
 */
@Singleton
@Requires(env = ["test"])
class FakeTokenVerifier : TokenVerifier {
    override fun verify(token: String): TokenCheck =
        when {
            token.startsWith("valid-") -> token.removePrefix("valid-").let { TokenCheck.Valid(it, fakeTokenEmail(it), true) }
            token.startsWith("unverified-") -> token.removePrefix("unverified-").let { TokenCheck.Valid(it, fakeTokenEmail(it), false) }
            token.startsWith("no-email-") -> TokenCheck.Valid(token.removePrefix("no-email-"), null, true)
            token == "expired" -> TokenCheck.Invalid(InvalidTokenReason.EXPIRED)
            token == "revoked" -> TokenCheck.Invalid(InvalidTokenReason.REVOKED)
            else -> TokenCheck.Invalid(InvalidTokenReason.INVALID)
        }
}
