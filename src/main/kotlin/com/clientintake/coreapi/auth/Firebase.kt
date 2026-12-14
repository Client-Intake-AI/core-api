package com.clientintake.coreapi.auth

import com.clientintake.coreapi.auth.provisioning.FirebaseIdentityAdmin
import com.clientintake.coreapi.auth.provisioning.IdentityAdmin
import com.google.auth.oauth2.AccessToken
import com.google.auth.oauth2.GoogleCredentials
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.auth.AuthErrorCode
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import io.micronaut.context.annotation.Context
import io.micronaut.context.annotation.Factory
import io.micronaut.context.annotation.Requires
import io.micronaut.context.annotation.Value
import io.micronaut.context.env.Environment
import io.micronaut.context.exceptions.ConfigurationException
import jakarta.inject.Singleton
import java.util.Base64

/** When set, the Admin SDK talks to the Firebase Auth emulator, which accepts unsigned tokens. */
const val AUTH_EMULATOR_HOST_ENV = "FIREBASE_AUTH_EMULATOR_HOST"

/** The service account JSON, base64-encoded, in one env var. Never logged, never in the repo. */
const val SERVICE_ACCOUNT_ENV = "FIREBASE_SERVICE_ACCOUNT"

/**
 * Starts the Firebase Admin SDK for [projectId]. Credentials come from [serviceAccountBase64] (the
 * [SERVICE_ACCOUNT_ENV] value) unless the emulator is in use. Errors name the variable, never its value.
 */
fun initFirebase(
    projectId: String,
    serviceAccountBase64: String?,
    emulatorHost: String?,
    appName: String = FirebaseApp.DEFAULT_APP_NAME,
): FirebaseApp {
    val credentials =
        if (!emulatorHost.isNullOrBlank()) {
            // The emulator ignores credentials but the SDK requires some.
            GoogleCredentials.create(AccessToken("owner", null))
        } else {
            if (serviceAccountBase64.isNullOrBlank()) throw ConfigurationException("$SERVICE_ACCOUNT_ENV is not set")
            try {
                Base64
                    .getDecoder()
                    .decode(serviceAccountBase64.trim())
                    .inputStream()
                    .use { GoogleCredentials.fromStream(it) }
            } catch (_: Exception) {
                throw ConfigurationException("$SERVICE_ACCOUNT_ENV is not a base64-encoded service account JSON")
            }
        }
    val options =
        FirebaseOptions
            .builder()
            .setProjectId(projectId)
            .setCredentials(credentials)
            .build()
    return FirebaseApp.initializeApp(options, appName)
}

/** The API's Firebase beans, started once. */
@Factory
class FirebaseFactory {
    @Singleton
    fun firebaseApp(
        @Value("\${firebase.project-id}") projectId: String,
        @Value("\${firebase.service-account:}") serviceAccount: String?,
        environment: Environment,
    ): FirebaseApp {
        val emulatorHost = System.getenv(AUTH_EMULATOR_HOST_ENV)
        // The emulator accepts forged tokens: outside dev and test it would let anyone in.
        if (!emulatorHost.isNullOrBlank() && environment.activeNames.none { it == "dev" || it == "test" }) {
            throw ConfigurationException("$AUTH_EMULATOR_HOST_ENV is set: allowed only in the dev or test environment")
        }
        return initFirebase(projectId, serviceAccount, emulatorHost)
    }

    @Singleton
    fun firebaseAuth(app: FirebaseApp): FirebaseAuth = FirebaseAuth.getInstance(app)

    /** Account changes for approve and reject (PRI-63). Micronaut tests get a fake instead. */
    @Singleton
    @Requires(notEnv = ["test"])
    fun identityAdmin(auth: FirebaseAuth): IdentityAdmin = FirebaseIdentityAdmin(auth)
}

/**
 * Verifies Firebase ID tokens, with the revocation check on so disabled and signed-out users are refused at once.
 * Reports whether the email is verified; the caller decides whether that matters (see [TokenCheck.Valid]).
 * Created at startup (@Context) so missing or bad credentials stop the service from starting.
 */
@Context
@Singleton
// Not in the worker (no HTTP), nor in Micronaut tests, which use a fake TokenVerifier.
@Requires(notEnv = ["worker", "test"])
class FirebaseTokenVerifier(
    private val auth: FirebaseAuth,
) : TokenVerifier {
    override fun verify(token: String): TokenCheck =
        try {
            val decoded = auth.verifyIdToken(token, true)
            TokenCheck.Valid(decoded.uid, decoded.email, decoded.isEmailVerified)
        } catch (e: FirebaseAuthException) {
            TokenCheck.Invalid(reasonFor(e.authErrorCode))
        } catch (_: IllegalArgumentException) {
            TokenCheck.Invalid(InvalidTokenReason.INVALID) // blank or unparseable token
        }

    private fun reasonFor(code: AuthErrorCode?) =
        when (code) {
            AuthErrorCode.EXPIRED_ID_TOKEN -> InvalidTokenReason.EXPIRED
            AuthErrorCode.REVOKED_ID_TOKEN -> InvalidTokenReason.REVOKED
            AuthErrorCode.USER_DISABLED -> InvalidTokenReason.USER_DISABLED
            else -> InvalidTokenReason.INVALID
        }
}
