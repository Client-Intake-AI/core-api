package com.clientintake.coreapi.support

import com.clientintake.coreapi.auth.provisioning.IdentityAccount
import com.clientintake.coreapi.auth.provisioning.IdentityAdmin
import io.micronaut.context.annotation.Requires
import jakarta.inject.Singleton

/**
 * Stands in for Firebase account administration in Micronaut tests. Records the uids it verified and disabled; set
 * [failing] to make every call throw, as a Firebase outage would.
 */
@Singleton
@Requires(env = ["test"])
class FakeIdentityAdmin : IdentityAdmin {
    @Volatile
    var failing = false
    val verified: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()
    val disabled: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()

    private fun check() {
        if (failing) throw IllegalStateException("simulated Firebase failure")
    }

    override fun findUserByEmail(email: String): IdentityAccount? = null

    override fun createUser(
        email: String,
        name: String,
        password: String,
    ): String = throw UnsupportedOperationException()

    override fun markEmailVerified(
        uid: String,
        name: String,
    ) {
        check()
        verified += uid
    }

    override fun deleteUser(uid: String) = throw UnsupportedOperationException()

    override fun disableUser(uid: String) {
        check()
        disabled += uid
    }
}
