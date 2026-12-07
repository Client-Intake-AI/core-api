package com.clientintake.coreapi.auth.provisioning

import com.clientintake.coreapi.db.jooq.enums.UserRole
import com.clientintake.coreapi.db.jooq.tables.references.APP_USER
import com.clientintake.coreapi.db.migrate
import com.clientintake.coreapi.support.Fixtures
import com.clientintake.coreapi.support.connect
import com.clientintake.coreapi.support.postgresContainer
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import java.util.UUID

/** Provisioning rules with a recording fake for Firebase. The emulator round trip is in FirebaseEmulatorIntegrationTest. */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class UserProvisioningIntegrationTest {
    private val postgres = postgresContainer().apply { start() }
    private val connection = postgres.connect().also { migrate(it) }
    private val dsl = DSL.using(connection, SQLDialect.POSTGRES)
    private val fixtures = Fixtures(dsl)

    @AfterAll
    fun stop() {
        connection.close()
        postgres.stop()
    }

    /** Records calls; [onCreate] runs inside createUser to simulate failures. */
    private class RecordingIdentityAdmin(
        val onCreate: (email: String) -> Unit = {},
    ) : IdentityAdmin {
        val created = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        val disabled = mutableListOf<String>()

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

    @Test
    fun `create makes the Firebase user and the local user together`() {
        val firm = fixtures.firm()
        val identity = RecordingIdentityAdmin()
        val email = email()

        val user = UserProvisioning(dsl, identity).create(NewUser(firm, email, "Jane Lawyer", UserRole.LAWYER, "12345A"))

        assertEquals(listOf(user.firebaseUid), identity.created)
        val row = dsl.selectFrom(APP_USER).where(APP_USER.ID.eq(user.id)).fetchSingle()
        assertEquals(firm, row.firmId)
        assertEquals(UserRole.LAWYER, row.role)
        assertEquals("12345A", row.lsoNumber)
        assertEquals(user.firebaseUid, row.firebaseUid)
        assertEquals(20, user.temporaryPassword.length)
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
        val identity = RecordingIdentityAdmin(onCreate = { throw IllegalStateException("EMAIL_EXISTS") })

        assertThrows<IllegalStateException> {
            UserProvisioning(dsl, identity).create(NewUser(fixtures.firm(), email, "Jane", UserRole.STAFF, null))
        }

        assertEquals(0, localUsers(email))
    }

    @Test
    fun `a local failure deletes the Firebase user it just created`() {
        val firm = fixtures.firm()
        val email = email()
        // Another admin creates the same email between the pre-check and the insert.
        val identity =
            RecordingIdentityAdmin(onCreate = {
                dsl
                    .insertInto(APP_USER)
                    .set(APP_USER.FIRM_ID, firm)
                    .set(APP_USER.NAME, "Racer")
                    .set(APP_USER.EMAIL, email)
                    .set(APP_USER.ROLE, UserRole.STAFF)
                    .set(APP_USER.FIREBASE_UID, "racer-${UUID.randomUUID()}")
                    .execute()
            })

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
