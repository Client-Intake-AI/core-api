package com.clientintake.coreapi.auth.provisioning

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.clientintake.coreapi.db.jooq.enums.UserRole
import com.clientintake.coreapi.db.jooq.tables.references.APP_USER
import com.clientintake.coreapi.support.Fixtures
import com.clientintake.coreapi.support.TestPostgres
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.util.UUID

/** Provisioning rules with a recording fake for Firebase. The emulator round trip is in FirebaseEmulatorIntegrationTest. */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class UserProvisioningIntegrationTest {
    private val connection = TestPostgres.migratedDatabase().connect()
    private val dsl = DSL.using(connection, SQLDialect.POSTGRES)
    private val fixtures = Fixtures(dsl)

    @AfterAll
    fun stop() {
        connection.close()
    }

    /**
     * Records calls. [existing] are the accounts already in Firebase, by email. [onCreate] and [onMarkVerified] run
     * inside those calls to simulate failures and races.
     */
    private class RecordingIdentityAdmin(
        val existing: Map<String, IdentityAccount> = emptyMap(),
        val onCreate: (email: String) -> Unit = {},
        val onMarkVerified: () -> Unit = {},
    ) : IdentityAdmin {
        val created = mutableListOf<String>()
        val verified = mutableListOf<Pair<String, String>>()
        val deleted = mutableListOf<String>()
        val disabled = mutableListOf<String>()

        override fun findUserByEmail(email: String) = existing[email]

        override fun markEmailVerified(
            uid: String,
            name: String,
        ) {
            onMarkVerified()
            verified += uid to name
        }

        override fun createUser(
            email: String,
            name: String,
            password: String,
        ): String {
            onCreate(email)
            return "uid-${UUID.randomUUID()}".also { created += it }
        }

        override fun deleteUser(uid: String) {
            deleted += uid
        }

        override fun disableUser(uid: String) {
            disabled += uid
        }
    }

    private fun email() = "${UUID.randomUUID()}@example.test"

    private fun localUsers(email: String) = dsl.fetchCount(APP_USER, DSL.lower(APP_USER.EMAIL).eq(email.lowercase()))

    /** Another admin creates the same email between the pre-check and the insert. */
    private fun racer(
        firm: UUID,
        email: String,
    ) {
        dsl
            .insertInto(APP_USER)
            .set(APP_USER.FIRM_ID, firm)
            .set(APP_USER.NAME, "Racer")
            .set(APP_USER.EMAIL, email)
            .set(APP_USER.ROLE, UserRole.STAFF)
            .set(APP_USER.FIREBASE_UID, "racer-${UUID.randomUUID()}")
            .execute()
    }

    /** Runs [block] and returns everything logged meanwhile. */
    private fun capturingLogs(block: () -> Unit): String {
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        root.addAppender(appender)
        try {
            block()
        } finally {
            root.detachAppender(appender)
        }
        return appender.list.joinToString("\n") { "${it.formattedMessage} ${it.keyValuePairs.orEmpty()} ${it.throwableProxy?.message}" }
    }

    @Test
    fun `create makes the Firebase user and the local user together`() {
        val firm = fixtures.firm()
        val identity = RecordingIdentityAdmin()
        val email = email()

        val user = UserProvisioning(dsl, identity).create(NewUser(firm, email, "Jane Lawyer", UserRole.LAWYER, "12345A"))

        assertEquals(listOf(user.firebaseUid), identity.created)
        assertTrue(identity.verified.isEmpty())
        val row = dsl.selectFrom(APP_USER).where(APP_USER.ID.eq(user.id)).fetchSingle()
        assertEquals(firm, row.firmId)
        assertEquals(UserRole.LAWYER, row.role)
        assertEquals("12345A", row.lsoNumber)
        assertEquals(user.firebaseUid, row.firebaseUid)
        assertEquals(20, user.temporaryPassword?.length)
    }

    @Test
    fun `an existing Firebase account is linked, marked verified, and gets no new password`() {
        val firm = fixtures.firm()
        val email = email()
        val identity = RecordingIdentityAdmin(existing = mapOf(email to IdentityAccount("console-uid-${UUID.randomUUID()}", false)))
        val uid = identity.existing.getValue(email).uid

        val user = UserProvisioning(dsl, identity).create(NewUser(firm, email, " Jane Lawyer ", UserRole.LAWYER, "12345A"))

        assertEquals(uid, user.firebaseUid)
        assertNull(user.temporaryPassword)
        assertTrue(identity.created.isEmpty())
        assertEquals(listOf(uid to "Jane Lawyer"), identity.verified)
        val row = dsl.selectFrom(APP_USER).where(APP_USER.ID.eq(user.id)).fetchSingle()
        assertEquals(uid, row.firebaseUid)
        assertEquals(firm, row.firmId)
        assertEquals("12345A", row.lsoNumber)
    }

    @Test
    fun `a disabled Firebase account is refused and nothing is written`() {
        val email = email()
        val identity = RecordingIdentityAdmin(existing = mapOf(email to IdentityAccount("disabled-uid", true)))

        val error =
            assertThrows<ProvisioningException> {
                UserProvisioning(dsl, identity).create(NewUser(fixtures.firm(), email, "Jane", UserRole.STAFF, null))
            }

        assertEquals(
            "The Firebase account for that email is disabled. Enable or delete it in the Firebase console, then try again",
            error.message,
        )
        assertTrue(identity.created.isEmpty() && identity.verified.isEmpty() && identity.deleted.isEmpty())
        assertEquals(0, localUsers(email))
    }

    @Test
    fun `a local failure after linking leaves the existing Firebase account in place`() {
        val firm = fixtures.firm()
        val email = email()
        val identity =
            RecordingIdentityAdmin(
                existing = mapOf(email to IdentityAccount("google-uid-${UUID.randomUUID()}", false)),
                onMarkVerified = { racer(firm, email) },
            )

        assertThrows<Exception> { UserProvisioning(dsl, identity).create(NewUser(firm, email, "Jane", UserRole.STAFF, null)) }

        assertTrue(identity.deleted.isEmpty())
        assertTrue(identity.created.isEmpty())
        assertEquals(1, localUsers(email)) // only the racer's row
    }

    @Test
    fun `the command prints the temporary password only for a new account and logs no email or password`() {
        val firm = fixtures.firm()
        val newEmail = email()
        val linkedEmail = email()
        val identity = RecordingIdentityAdmin(existing = mapOf(linkedEmail to IdentityAccount("linked-uid", false)))
        val provisioning = UserProvisioning(dsl, identity)
        val printed = mutableListOf<String>()

        val logs =
            capturingLogs {
                for (email in listOf(newEmail, linkedEmail)) {
                    run(
                        provisioning,
                        listOf("create", "--email=$email", "--name=Jane Doe", "--role=staff", "--firm-id=$firm"),
                        printed::add,
                    )
                }
            }

        val password = printed.single { it.startsWith("Temporary password") }.substringAfter(": ")
        assertEquals(20, password.length)
        assertEquals(1, printed.count { it.contains(password) })
        assertTrue(printed.any { it.startsWith("Linked existing Firebase account linked-uid ") }, printed.toString())
        assertEquals(2, localUsers(newEmail) + localUsers(linkedEmail))
        for (secret in listOf(newEmail, linkedEmail, "Jane Doe", password)) assertFalse(logs.contains(secret), "logged: $logs")
        for (secret in listOf(newEmail, linkedEmail, "Jane Doe")) assertFalse(printed.any { it.contains(secret) }, "printed: $printed")
    }

    @Test
    fun `a lawyer without an LSO number is refused before anything is created`() {
        val identity = RecordingIdentityAdmin()
        val email = email()

        val error =
            assertThrows<ProvisioningException> {
                UserProvisioning(dsl, identity).create(NewUser(fixtures.firm(), email, "No Number", UserRole.LAWYER, "  "))
            }

        assertEquals("A lawyer needs an LSO number", error.message)
        assertTrue(identity.created.isEmpty())
        assertEquals(0, localUsers(email))
    }

    @Test
    fun `staff need no LSO number`() {
        val user =
            UserProvisioning(
                dsl,
                RecordingIdentityAdmin(),
            ).create(NewUser(fixtures.firm(), email(), "Sam Staff", UserRole.STAFF, null))

        assertNotNull(user.id)
    }

    @Test
    fun `a Firebase failure leaves no local user`() {
        val email = email()
        val identity = RecordingIdentityAdmin(onCreate = { throw IllegalStateException("INTERNAL_ERROR") })

        assertThrows<IllegalStateException> {
            UserProvisioning(dsl, identity).create(NewUser(fixtures.firm(), email, "Jane", UserRole.STAFF, null))
        }

        assertEquals(0, localUsers(email))
    }

    @Test
    fun `a local failure deletes the Firebase user it just created`() {
        val firm = fixtures.firm()
        val email = email()
        val identity = RecordingIdentityAdmin(onCreate = { racer(firm, email) })

        assertThrows<Exception> { UserProvisioning(dsl, identity).create(NewUser(firm, email, "Jane", UserRole.STAFF, null)) }

        assertEquals(identity.created, identity.deleted)
        assertEquals(1, localUsers(email)) // only the racer's row
    }

    @Test
    fun `an email already in use or a missing firm is refused before Firebase is called`() {
        val firm = fixtures.firm()
        val identity = RecordingIdentityAdmin()
        val provisioning = UserProvisioning(dsl, identity)
        val email = email()
        provisioning.create(NewUser(firm, email, "Jane", UserRole.STAFF, null))

        assertThrows<ProvisioningException> { provisioning.create(NewUser(firm, email.uppercase(), "Jane", UserRole.STAFF, null)) }
        assertThrows<ProvisioningException> { provisioning.create(NewUser(UUID.randomUUID(), email(), "Jane", UserRole.STAFF, null)) }
        assertEquals(1, identity.created.size)
    }

    @Test
    fun `disable sets disabled_at and disables the Firebase user`() {
        val identity = RecordingIdentityAdmin()
        val provisioning = UserProvisioning(dsl, identity)
        val email = email()
        val user = provisioning.create(NewUser(fixtures.firm(), email, "Jane", UserRole.STAFF, null))

        assertTrue(provisioning.disable(email))

        assertNotNull(
            dsl
                .select(APP_USER.DISABLED_AT)
                .from(APP_USER)
                .where(APP_USER.ID.eq(user.id))
                .fetchSingle()
                .value1(),
        )
        assertEquals(listOf(user.firebaseUid), identity.disabled)
        assertFalse(provisioning.disable(email()))
    }

    @Test
    fun `options parse as key value pairs and unknown ones are refused`() {
        assertEquals(
            mapOf("email" to "a@b.test", "name" to "Jane Q Lawyer"),
            parseOptions(listOf("--email=a@b.test", "--name=Jane Q Lawyer"), setOf("email", "name")),
        )
        assertThrows<ProvisioningException> { parseOptions(listOf("--password=x"), setOf("email")) }
        assertThrows<ProvisioningException> { parseOptions(listOf("--email=a", "--email=b"), setOf("email")) }
    }
}
