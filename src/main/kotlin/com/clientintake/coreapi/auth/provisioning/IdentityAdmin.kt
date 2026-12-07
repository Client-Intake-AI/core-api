package com.clientintake.coreapi.auth.provisioning

import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.UserRecord

/** Account administration in the identity provider (Firebase Auth). An interface so tests can make steps fail. */
interface IdentityAdmin {
    /** Creates a sign-in account with a verified email (P0 sends no verification email). Returns its uid. */
    fun createUser(
        email: String,
        name: String,
        password: String,
    ): String

    fun deleteUser(uid: String)

    /** Disables the account and revokes its refresh tokens, so no new ID tokens can be minted. */
    fun disableUser(uid: String)
}

class FirebaseIdentityAdmin(
    private val auth: FirebaseAuth,
) : IdentityAdmin {
    override fun createUser(
        email: String,
        name: String,
        password: String,
    ): String =
        auth
            .createUser(
                UserRecord
                    .CreateRequest()
                    .setEmail(email)
                    .setDisplayName(name)
                    .setPassword(password)
                    .setEmailVerified(true),
            ).uid

    override fun deleteUser(uid: String) = auth.deleteUser(uid)

    override fun disableUser(uid: String) {
        auth.updateUser(UserRecord.UpdateRequest(uid).setDisabled(true))
        auth.revokeRefreshTokens(uid)
    }
}
