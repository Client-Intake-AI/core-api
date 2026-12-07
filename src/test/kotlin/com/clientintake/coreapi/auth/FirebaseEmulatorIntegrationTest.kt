package com.clientintake.coreapi.auth

import com.clientintake.coreapi.auth.provisioning.FirebaseIdentityAdmin
import com.clientintake.coreapi.auth.provisioning.NewUser
import com.clientintake.coreapi.auth.provisioning.UserProvisioning
import com.clientintake.coreapi.db.jooq.enums.UserRole
import com.clientintake.coreapi.db.jooq.tables.references.APP_USER
import com.clientintake.coreapi.db.migrate
import com.clientintake.coreapi.support.Fixtures
import com.clientintake.coreapi.support.connect
import com.clientintake.coreapi.support.postgresContainer
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.UserRecord
import com.google.firebase.internal.FirebaseProcessEnvironment
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.ImageFromDockerfile
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.util.UUID

private const val PROJECT_ID = "demo-core-api"

/** The real Admin SDK against the Firebase Auth emulator (docker/firebase-auth-emulator): token check and provisioning. */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FirebaseEmulatorIntegrationTest {
    private val emulator =
        GenericContainer(
            ImageFromDockerfile("core-api-firebase-auth-emulator", false)
                .withFileFromPath(".", Path.of("docker/firebase-auth-emulator")),
        ).withExposedPorts(9099)
            .waitingFor(Wait.forLogMessage(".*All emulators ready.*", 1))
            .apply { start() }
    private val emulatorHost = "${emulator.host}:${emulator.getMappedPort(9099)}"

    private val app: FirebaseApp =
        run {
            // The SDK reads the emulator host through this hook; System.getenv can't be set from a test.
            FirebaseProcessEnvironment.setenv(AUTH_EMULATOR_HOST_ENV, emulatorHost)
            initFirebase(PROJECT_ID, serviceAccountBase64 = null, emulatorHost = emulatorHost, appName = "emulator-test")
        }
    private val auth = FirebaseAuth.getInstance(app)
    private val verifier = FirebaseTokenVerifier(auth)

    private val postgres = postgresContainer().apply { start() }
    private val connection = postgres.connect().also { migrate(it) }
    private val dsl = DSL.using(connection, SQLDialect.POSTGRES)
    private val provisioning = UserProvisioning(dsl, FirebaseIdentityAdmin(auth))
    private val http = HttpClient.newHttpClient()

    @AfterAll
    fun stop() {
        app.delete()
        FirebaseProcessEnvironment.clearCache()
        connection.close()
        postgres.stop()
        emulator.stop()
    }

    private fun emulatorCall(
        method: String,
        path: String,
        json: String? = null,
    ): String {
        val body = json?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody()
        val request =
            HttpRequest
                .newBuilder(URI("http://$emulatorHost$path"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer owner")
                .method(method, body)
                .build()
        return http.send(request, HttpResponse.BodyHandlers.ofString()).body()
    }

    /** Signs in like the browser's Firebase JS SDK and returns the ID token. */
    private fun signIn(
        email: String,
        password: String,
    ): String {
        val response =
            emulatorCall(
                "POST",
                "/identitytoolkit.googleapis.com/v1/accounts:signInWithPassword?key=fake",
                """{"email":"$email","password":"$password","returnSecureToken":true}""",
            )
        return Regex("\"idToken\":\\s*\"([^\"]+)\"").find(response)?.groupValues?.get(1) ?: error("Sign-in failed")
    }

    @Test
    fun `a provisioned user can sign in, is accepted, and is refused once disabled`() {
        val firm = Fixtures(dsl).firm()
        val email = "${UUID.randomUUID()}@example.test"
        val created = provisioning.create(NewUser(firm, email, "Jane Lawyer", UserRole.LAWYER, "12345A"))

        val firebaseUser = auth.getUser(created.firebaseUid)
        assertEquals(email, firebaseUser.email)
        assertTrue(firebaseUser.isEmailVerified)
        assertEquals(
            created.firebaseUid,
            dsl
                .select(APP_USER.FIREBASE_UID)
                .from(APP_USER)
                .where(APP_USER.ID.eq(created.id))
                .fetchSingle()
                .value1(),
        )

        val token = signIn(email, created.temporaryPassword)
        assertEquals(TokenCheck.Valid(created.firebaseUid), verifier.verify(token))

        provisioning.disable(email)

        assertTrue(auth.getUser(created.firebaseUid).isDisabled)
        val after = verifier.verify(token)
        assertTrue(
            after == TokenCheck.Invalid(InvalidTokenReason.USER_DISABLED) || after == TokenCheck.Invalid(InvalidTokenReason.REVOKED),
            "Expected disabled or revoked, got $after",
        )
    }

    @Test
    fun `provisioning sends no email`() {
        provisioning.create(NewUser(Fixtures(dsl).firm(), "${UUID.randomUUID()}@example.test", "Sam Staff", UserRole.STAFF, null))

        // The emulator records every verification, password-reset, and sign-in email it would have sent.
        val codes = emulatorCall("GET", "/emulator/v1/projects/$PROJECT_ID/oobCodes")
        assertTrue(Regex("\"oobCodes\":\\s*\\[\\s*]").containsMatchIn(codes), codes)
    }

    @Test
    fun `a token for an unverified email is refused`() {
        val email = "${UUID.randomUUID()}@example.test"
        auth.createUser(
            UserRecord
                .CreateRequest()
                .setEmail(email)
                .setPassword("unverified-pass")
                .setEmailVerified(false),
        )

        assertEquals(TokenCheck.Invalid(InvalidTokenReason.EMAIL_NOT_VERIFIED), verifier.verify(signIn(email, "unverified-pass")))
    }

    @Test
    fun `a forged or garbage token is refused`() {
        assertEquals(TokenCheck.Invalid(InvalidTokenReason.INVALID), verifier.verify("not.a.jwt"))
        assertEquals(TokenCheck.Invalid(InvalidTokenReason.INVALID), verifier.verify(""))
    }
}
