package com.clientintake.coreapi.auth

/**
 * Checks a bearer token and says which identity-provider account it belongs to. Keeps Firebase out of the rest of
 * the code ([FirebaseTokenVerifier] in production, a fake in tests).
 */
interface TokenVerifier {
    fun verify(token: String): TokenCheck
}

sealed interface TokenCheck {
    /**
     * The token is genuine, current, and not revoked. [uid] is the Firebase user ID. The email may be unverified: only
     * `POST /auth/register` accepts that; [BearerTokenAuthenticationFetcher] refuses it for every other endpoint.
     */
    data class Valid(
        val uid: String,
        val email: String?,
        val emailVerified: Boolean,
    ) : TokenCheck {
        /** Leaves out the email (personal information). */
        override fun toString() = "Valid(uid=$uid, emailVerified=$emailVerified)"
    }

    /** The token was refused. Only [reason] may be logged: never the token or its claims. */
    data class Invalid(
        val reason: InvalidTokenReason,
    ) : TokenCheck
}

enum class InvalidTokenReason {
    EXPIRED,
    REVOKED,
    USER_DISABLED,
    EMAIL_NOT_VERIFIED,
    INVALID,
}
