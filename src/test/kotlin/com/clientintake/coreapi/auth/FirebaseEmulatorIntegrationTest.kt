package com.clientintake.coreapi.auth

import com.clientintake.coreapi.auth.provisioning.FirebaseIdentityAdmin
import com.clientintake.coreapi.auth.provisioning.IdentityAdmin
import com.clientintake.coreapi.auth.provisioning.NewUser
import com.clientintake.coreapi.auth.provisioning.ProvisioningException
import com.clientintake.coreapi.auth.provisioning.UserProvisioning
import com.clientintake.coreapi.db.P0_FIRM_ID
import com.clientintake.coreapi.db.jooq.enums.UserRole
import com.clientintake.coreapi.db.jooq.enums.UserStatus
import com.clientintake.coreapi.db.jooq.tables.references.APP_USER
import com.clientintake.coreapi.db.seedP0Firm
import com.clientintake.coreapi.support.FakeIdentityAdmin
import com.clientintake.coreapi.support.FakeTokenVerifier
import com.clientintake.coreapi.support.Fixtures
import com.clientintake.coreapi.support.TestPostgres
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.UserRecord
import com.google.firebase.internal.FirebaseProcessEnvironment
import io.micronaut.context.ApplicationContext
import io.micronaut.context.annotation.Replaces
import io.micronaut.context.annotation.Requires
import io.micronaut.context.annotation.Value
import io.micronaut.runtime.server.EmbeddedServer
import jakarta.inject.Singleton
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.ImageFromDockerfile
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.util.UUID

private const val PROJECT_ID = "demo-core-api"

/**
 * The real Admin SDK against the Firebase Auth emulator (docker/firebase-auth-emulator): token check and provisioning.
 * [server] runs the API with [EmulatorTokenVerifier], so its requests go through the real token check.
 */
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

    private val database = TestPostgres.migratedDatabase()
    private val connection = database.connect()
    private val dsl = DSL.using(connection, SQLDialect.POSTGRES)
    private val provisioning = UserProvisioning(dsl, FirebaseIdentityAdmin(auth))
    private val http = HttpClient.newHttpClient()
    private val server =
        run {
            seedP0Firm(connection, "Test Firm")
            ApplicationContext.run(EmbeddedServer::class.java, database.properties() + (EMULATOR_APP_PROPERTY to app.name), "test")
        }

    @AfterAll
    fun stop() {
        server.close()
        app.delete()
        FirebaseProcessEnvironment.clearCache()
        connection.close()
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

        val token = signIn(email, created.temporaryPassword!!)
        assertEquals(TokenCheck.Valid(created.firebaseUid, email, true), verifier.verify(token))

        provisioning.disable(email)

        assertTrue(auth.getUser(created.firebaseUid).isDisabled)
        val after = verifier.verify(token)
        assertTrue(
            after == TokenCheck.Invalid(InvalidTokenReason.USER_DISABLED) || after == TokenCheck.Invalid(InvalidTokenReason.REVOKED),
            "Expected disabled or revoked, got $after",
        )
    }

    /** Signs in with Google like the browser does; the emulator takes the Google ID token's claims as plain JSON. */
    private fun signInWithGoogle(
        googleId: String,
        email: String,
    ): String {
        val claims = """{"sub":"$googleId","email":"$email","email_verified":true}"""
        val postBody = "providerId=google.com&id_token=${URLEncoder.encode(claims, Charsets.UTF_8)}"
        val response =
            emulatorCall(
                "POST",
                "/identitytoolkit.googleapis.com/v1/accounts:signInWithIdp?key=fake",
                """{"postBody":"$postBody","requestUri":"http://localhost","returnSecureToken":true}""",
            )
        return Regex("\"idToken\":\\s*\"([^\"]+)\"").find(response)?.groupValues?.get(1) ?: error("Google sign-in failed")
    }

    private fun authMeStatus(token: String): Int =
        http
            .send(
                HttpRequest
                    .newBuilder(server.uri.resolve("/auth/me"))
                    .header("Authorization", "Bearer $token")
                    .GET()
                    .build(),
                HttpResponse.BodyHandlers.discarding(),
            ).statusCode()

    private fun providers(uid: String) = auth.getUser(uid).providerData.map { it.providerId }

    @Test
    fun `an account made in the console is linked, verified, and keeps its password`() {
        val email = "${UUID.randomUUID()}@example.test"
        val uid =
            auth
                .createUser(
                    UserRecord
                        .CreateRequest()
                        .setEmail(email)
                        .setPassword("console-pass")
                        .setEmailVerified(false),
                ).uid
        assertEquals(TokenCheck.Valid(uid, email, false), verifier.verify(signIn(email, "console-pass")))

        val linked = provisioning.create(NewUser(Fixtures(dsl).firm(), email, "Jane Lawyer", UserRole.LAWYER, "12345A"))

        assertEquals(uid, linked.firebaseUid)
        assertNull(linked.temporaryPassword)
        val account = auth.getUser(uid)
        assertTrue(account.isEmailVerified)
        assertEquals("Jane Lawyer", account.displayName)
        assertEquals(listOf("password"), providers(uid))
        val token = signIn(email, "console-pass")
        assertEquals(TokenCheck.Valid(uid, email, true), verifier.verify(token))
        assertEquals(200, authMeStatus(token))
    }

    @Test
    fun `a Google-only account is linked without a password and can call auth me`() {
        val email = "${UUID.randomUUID()}@example.test"
        val googleId = UUID.randomUUID().toString()
        signInWithGoogle(googleId, email)
        val uid = auth.getUserByEmail(email).uid
        assertEquals(401, authMeStatus(signInWithGoogle(googleId, email))) // no app_user yet

        val linked = provisioning.create(NewUser(Fixtures(dsl).firm(), email, "Sam Staff", UserRole.STAFF, null))

        assertEquals(uid, linked.firebaseUid)
        assertNull(linked.temporaryPassword)
        assertEquals(listOf("google.com"), providers(uid))
        val token = signInWithGoogle(googleId, email)
        assertEquals(TokenCheck.Valid(uid, email, true), verifier.verify(token))
        assertEquals(200, authMeStatus(token))
    }

    @Test
    fun `a disabled Firebase account is refused`() {
        val email = "${UUID.randomUUID()}@example.test"
        auth.createUser(
            UserRecord
                .CreateRequest()
                .setEmail(email)
                .setPassword("console-pass")
                .setDisabled(true),
        )

        assertThrows<ProvisioningException> {
            provisioning.create(NewUser(Fixtures(dsl).firm(), email, "Jane", UserRole.STAFF, null))
        }
        assertEquals(0, dsl.fetchCount(APP_USER, APP_USER.EMAIL.eq(email)))
    }

    @Test
    fun `provisioning sends no email`() {
        provisioning.create(NewUser(Fixtures(dsl).firm(), "${UUID.randomUUID()}@example.test", "Sam Staff", UserRole.STAFF, null))

        // The emulator records every verification, password-reset, and sign-in email it would have sent.
        val codes = emulatorCall("GET", "/emulator/v1/projects/$PROJECT_ID/oobCodes")
        assertTrue(Regex("\"oobCodes\":\\s*\\[\\s*]").containsMatchIn(codes), codes)
    }

    @Test
    fun `an email and password sign-up registers as pending and gets ACCOUNT_PENDING, not access`() {
        val email = "${UUID.randomUUID()}@example.test"
        // What the browser's createUserWithEmailAndPassword does: the email stays unverified (P0 sends no email).
        emulatorCall(
            "POST",
            "/identitytoolkit.googleapis.com/v1/accounts:signUp?key=fake",
            """{"email":"$email","password":"signup-pass","returnSecureToken":true}""",
        )
        val token = signIn(email, "signup-pass")
        val uid = auth.getUserByEmail(email).uid
        assertEquals(TokenCheck.Valid(uid, email, false), verifier.verify(token))
        assertEquals(401, authMeStatus(token)) // not registered yet

        val register =
            http.send(
                HttpRequest
                    .newBuilder(server.uri.resolve("/auth/register"))
                    .header("Authorization", "Bearer $token")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("""{"name":"Sam Signup"}"""))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )

        assertEquals(201, register.statusCode(), register.body())
        val row = dsl.selectFrom(APP_USER).where(APP_USER.FIREBASE_UID.eq(uid)).fetchSingle()
        assertEquals(UserStatus.PENDING, row.status)
        assertEquals(email, row.email)
        assertEquals(P0_FIRM_ID, row.firmId)
        assertEquals(403, authMeStatus(token))
    }

    private fun post(
        path: String,
        token: String,
        json: String,
    ): HttpResponse<String> =
        http.send(
            HttpRequest
                .newBuilder(server.uri.resolve(path))
                .header("Authorization", "Bearer $token")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    @Test
    fun `a lawyer's approval verifies a sign-up's email, so their next token gets in`() {
        val lawyerEmail = "${UUID.randomUUID()}@example.test"
        val lawyer = provisioning.create(NewUser(P0_FIRM_ID, lawyerEmail, "Lee Lawyer", UserRole.LAWYER, "12345A"))
        val lawyerToken = signIn(lawyerEmail, lawyer.temporaryPassword!!)
        val email = "${UUID.randomUUID()}@example.test"
        emulatorCall(
            "POST",
            "/identitytoolkit.googleapis.com/v1/accounts:signUp?key=fake",
            """{"email":"$email","password":"signup-pass","returnSecureToken":true}""",
        )
        assertEquals(201, post("/auth/register", signIn(email, "signup-pass"), """{"name":"Sam Signup"}""").statusCode())
        val uid = auth.getUserByEmail(email).uid
        val id =
            dsl
                .select(APP_USER.ID)
                .from(APP_USER)
                .where(APP_USER.FIREBASE_UID.eq(uid))
                .fetchSingle()
                .value1()!!

        val approve = post("/users/$id/approve", lawyerToken, """{"role":"staff"}""")

        assertEquals(200, approve.statusCode(), approve.body())
        assertTrue(auth.getUser(uid).isEmailVerified)
        // The verified flag is a token claim: the browser refreshes its token after approval.
        assertEquals(200, authMeStatus(signIn(email, "signup-pass")))
    }

    @Test
    fun `a forged or garbage token is refused`() {
        assertEquals(TokenCheck.Invalid(InvalidTokenReason.INVALID), verifier.verify("not.a.jwt"))
        assertEquals(TokenCheck.Invalid(InvalidTokenReason.INVALID), verifier.verify(""))
    }
}

private const val EMULATOR_APP_PROPERTY = "test.emulator-firebase-app"

/** The real token check against the emulator, in place of [FakeTokenVerifier], for [FirebaseEmulatorIntegrationTest]'s server. */
@Singleton
@Replaces(FakeTokenVerifier::class)
@Requires(property = EMULATOR_APP_PROPERTY)
class EmulatorTokenVerifier(
    @Value("\${$EMULATOR_APP_PROPERTY}") appName: String,
) : TokenVerifier by FirebaseTokenVerifier(FirebaseAuth.getInstance(FirebaseApp.getInstance(appName)))

/** The real account administration against the emulator, in place of [FakeIdentityAdmin], for the same server. */
@Singleton
@Replaces(FakeIdentityAdmin::class)
@Requires(property = EMULATOR_APP_PROPERTY)
class EmulatorIdentityAdmin(
    @Value("\${$EMULATOR_APP_PROPERTY}") appName: String,
) : IdentityAdmin by FirebaseIdentityAdmin(FirebaseAuth.getInstance(FirebaseApp.getInstance(appName)))
