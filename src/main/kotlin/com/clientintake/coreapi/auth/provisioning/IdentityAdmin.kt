package com.clientintake.coreapi.auth.provisioning

import com.google.firebase.auth.AuthErrorCode
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.UserRecord

/** An existing sign-in account, as much of it as provisioning needs. */
data class IdentityAccount(
    val uid: String,
    val disabled: Boolean,
)

/** Account administration in the identity provider (Firebase Auth). An interface so tests can make steps fail. */
interface IdentityAdmin {
    /** The account with this email, or null if there is none. */
    fun findUserByEmail(email: String): IdentityAccount?

    /** Creates a sign-in account with a verified email (P0 sends no verification email). Returns its uid. */
    fun createUser(
        email: String,
        name: String,
        password: String,
    ): String

    /** Marks an existing account's email verified and sets its display name. Password and providers are left alone. */
    fun markEmailVerified(
        uid: String,
        name: String,
    )

    fun deleteUser(uid: String)

    /** Disables the account and revokes its refresh tokens, so no new ID tokens can be minted. */
    fun disableUser(uid: String)
}

class FirebaseIdentityAdmin(
    private val auth: FirebaseAuth,
) : IdentityAdmin {
    override fun findUserByEmail(email: String): IdentityAccount? =
        try {
            auth.getUserByEmail(email).let { IdentityAccount(it.uid, it.isDisabled) }
        } catch (e: FirebaseAuthException) {
            if (e.authErrorCode == AuthErrorCode.USER_NOT_FOUND) null else throw e
        }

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

    override fun markEmailVerified(
        uid: String,
        name: String,
    ) {
        auth.updateUser(UserRecord.UpdateRequest(uid).setEmailVerified(true).setDisplayName(name))
    }

    override fun deleteUser(uid: String) = auth.deleteUser(uid)

    override fun disableUser(uid: String) {
        auth.updateUser(UserRecord.UpdateRequest(uid).setDisabled(true))
        auth.revokeRefreshTokens(uid)
    }
}
