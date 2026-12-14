package com.clientintake.coreapi.auth.provisioning

import com.clientintake.coreapi.auth.AUTH_EMULATOR_HOST_ENV
import com.clientintake.coreapi.auth.SERVICE_ACCOUNT_ENV
import com.clientintake.coreapi.auth.initFirebase
import com.clientintake.coreapi.config.DATABASE_REQUIRED_ENV
import com.clientintake.coreapi.config.FIREBASE_REQUIRED_ENV
import com.clientintake.coreapi.config.exitIfEnvMissing
import com.clientintake.coreapi.db.P0_FIRM_ID
import com.clientintake.coreapi.db.connectFromEnv
import com.clientintake.coreapi.db.jooq.enums.UserRole
import com.google.firebase.auth.FirebaseAuth
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import java.util.UUID
import kotlin.system.exitProcess

private const val USAGE = """Usage:
  provisionUser create --email=<email> --name=<full name> --role=lawyer|staff [--lso-number=<number>] [--firm-id=<uuid>]
  provisionUser disable --email=<email>
--lso-number is required for lawyers. --firm-id defaults to the P0 firm."""

/** Parses `--key=value` options. Unknown or repeated keys are refused. */
internal fun parseOptions(
    args: List<String>,
    allowed: Set<String>,
): Map<String, String> =
    args.fold(mapOf()) { options, arg ->
        val match = Regex("^--([a-z-]+)=(.*)$").matchEntire(arg) ?: throw ProvisioningException("Unexpected argument: $arg")
        val (key, value) = match.destructured
        if (key !in allowed || key in options) throw ProvisioningException("Unknown or repeated option: --$key")
        options + (key to value)
    }

/**
 * `./gradlew provisionUser --args="create --email=... --name='Jane Doe' --role=lawyer --lso-number=12345A"`.
 * Prints the temporary password once on stdout, for the admin to hand over; it is never logged or stored.
 * An email that already has a Firebase account is linked to it, and no password is printed.
 */
fun main(args: Array<String>) {
    exitIfEnvMissing(DATABASE_REQUIRED_ENV + FIREBASE_REQUIRED_ENV)
    val env = System.getenv()
    val emulatorHost = env[AUTH_EMULATOR_HOST_ENV]
    if (!emulatorHost.isNullOrBlank()) println("Using the Firebase Auth emulator at $emulatorHost")
    try {
        val firebase = initFirebase(env.getValue("FIREBASE_PROJECT_ID"), env[SERVICE_ACCOUNT_ENV], emulatorHost)
        connectFromEnv().use { connection ->
            val provisioning =
                UserProvisioning(DSL.using(connection, SQLDialect.POSTGRES), FirebaseIdentityAdmin(FirebaseAuth.getInstance(firebase)))
            run(provisioning, args.toList())
        }
    } catch (e: ProvisioningException) {
        System.err.println(e.message)
        System.err.println(USAGE)
        exitProcess(2)
    }
}

internal fun run(
    provisioning: UserProvisioning,
    args: List<String>,
    out: (String) -> Unit = ::println,
) {
    when (args.firstOrNull()) {
        "create" -> {
            val options = parseOptions(args.drop(1), setOf("email", "name", "role", "lso-number", "firm-id"))
            val role =
                UserRole.entries.firstOrNull { it.literal == options["role"] }
                    ?: throw ProvisioningException("--role must be lawyer or staff")
            val firmId =
                options["firm-id"]?.let {
                    runCatching { UUID.fromString(it) }.getOrNull()
                        ?: throw ProvisioningException("--firm-id is not a UUID")
                }
                    ?: P0_FIRM_ID
            val created =
                provisioning.create(
                    NewUser(firmId, options["email"].orEmpty(), options["name"].orEmpty(), role, options["lso-number"]),
                )
            if (created.temporaryPassword == null) {
                out("Linked existing Firebase account ${created.firebaseUid} to user ${created.id}.")
                out("No password was set: the user signs in as before, with their own password or Google.")
            } else {
                out("Created user ${created.id} (Firebase uid ${created.firebaseUid}).")
                out("Temporary password (shown once; hand it to the user): ${created.temporaryPassword}")
            }
        }
        "disable" -> {
            val email = parseOptions(args.drop(1), setOf("email"))["email"] ?: throw ProvisioningException("--email is required")
            if (!provisioning.disable(email)) throw ProvisioningException("No user with that email")
            out("Disabled; their next request is refused.")
        }
        else -> throw ProvisioningException("Expected create or disable")
    }
}
