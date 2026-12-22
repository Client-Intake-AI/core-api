package com.clientintake.coreapi.intake

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.clientintake.coreapi.conflicts.CONFLICT_CHECK_JOB
import com.clientintake.coreapi.db.P0_FIRM_ID
import com.clientintake.coreapi.db.jooq.enums.ConflictStatus
import com.clientintake.coreapi.db.jooq.enums.JobStatus
import com.clientintake.coreapi.db.jooq.enums.MatterType
import com.clientintake.coreapi.db.jooq.enums.SubmissionStatus
import com.clientintake.coreapi.db.jooq.tables.references.JOB
import com.clientintake.coreapi.db.jooq.tables.references.SUBMISSION
import com.clientintake.coreapi.db.seedP0Firm
import com.clientintake.coreapi.intake.IntakePayloads.CLIENT_EMAIL
import com.clientintake.coreapi.intake.IntakePayloads.CLIENT_NAME
import com.clientintake.coreapi.intake.IntakePayloads.NARRATIVE
import com.clientintake.coreapi.intake.IntakePayloads.motorVehicleAnswers
import com.clientintake.coreapi.intake.IntakePayloads.request
import com.clientintake.coreapi.intake.IntakePayloads.slipAndFallAnswers
import com.clientintake.coreapi.intake.IntakePayloads.toJson
import com.clientintake.coreapi.support.TestPostgres
import com.clientintake.coreapi.support.TestResponse
import com.clientintake.coreapi.support.send
import com.clientintake.coreapi.support.withCaptcha
import io.micronaut.http.HttpRequest
import io.micronaut.http.MediaType
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.json.JsonMapper
import io.micronaut.json.tree.JsonNode
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.micronaut.test.support.TestPropertyProvider
import jakarta.inject.Inject
import org.jooq.DSLContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.UUID

/** POST /public/intake over HTTP against a real database. Anonymous: no token is sent. */
@Tag("integration")
@MicronautTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class IntakeIntegrationTest : TestPropertyProvider {
    private val database = TestPostgres.migratedDatabase()

    @Inject
    @field:Client("/")
    lateinit var client: HttpClient

    @Inject
    lateinit var dsl: DSLContext

    @Inject
    lateinit var jsonMapper: JsonMapper

    override fun getProperties(): Map<String, String> {
        database.connect().use { connection ->
            seedP0Firm(connection, "Test Firm")
            // Test-only failures, keyed on a client email so they affect only the tests that ask for them.
            connection.createStatement().use { it.execute(FAILURE_TRIGGERS) }
        }
        return database.properties()
    }

    private fun submit(body: Any): TestResponse =
        client.send(HttpRequest.POST("/public/intake", toJson(body)).contentType(MediaType.APPLICATION_JSON_TYPE).withCaptcha())

    private fun reference(response: TestResponse): UUID =
        UUID.fromString(Regex(""""reference":"([0-9a-f-]+)"""").find(response.body)!!.groupValues[1])

    private fun fieldErrors(response: TestResponse): List<String> {
        assertEquals(422, response.status, response.body)
        assertEquals("VALIDATION_FAILED", Regex(""""code":"([A-Z_]+)"""").find(response.body)?.groupValues?.get(1))
        return Regex(""""field":"([^"]+)"""").findAll(response.body).map { it.groupValues[1] }.toList()
    }

    private fun counts() = dsl.fetchCount(SUBMISSION) to dsl.fetchCount(JOB)

    private fun job(submissionId: UUID) = dsl.selectFrom(JOB).where(JOB.ENTITY_ID.eq(submissionId)).fetchOne()

    // Valid payloads

    @ParameterizedTest
    @ValueSource(strings = ["pi_motor_vehicle", "pi_slip_and_fall"])
    fun `a valid submission returns 201 with only a reference, within 2 seconds`(matterType: String) {
        val started = System.nanoTime()
        val response = submit(request(matterType))
        val elapsed = Duration.ofNanos(System.nanoTime() - started)

        assertEquals(201, response.status, response.body)
        assertTrue(elapsed < Duration.ofSeconds(2), "took $elapsed")
        // No firm-only data: no status, conflict status, firm, or anything echoed back.
        assertEquals("""{"reference":"${reference(response)}"}""", response.body)
    }

    @ParameterizedTest
    @ValueSource(strings = ["pi_motor_vehicle", "pi_slip_and_fall"])
    fun `the submission is saved as new with conflict status pending for the P0 firm`(matterType: String) {
        val body = request(matterType)
        val id = reference(submit(body))

        val row = dsl.selectFrom(SUBMISSION).where(SUBMISSION.ID.eq(id)).fetchSingle()
        assertEquals(P0_FIRM_ID, row.firmId)
        assertEquals(SubmissionStatus.NEW, row.status)
        assertEquals(ConflictStatus.PENDING, row.conflictStatus)
        assertEquals(MatterType.entries.single { it.literal == matterType }, row.matterType)
        assertEquals(CLIENT_NAME, row.clientName)
        assertEquals(CLIENT_EMAIL, row.clientEmail)
        assertEquals("(416) 555-0100", row.clientPhone)
        assertEquals(
            jsonMapper.readValue(toJson(body["answers"]!!), JsonNode::class.java),
            jsonMapper.readValue(row.answers!!.data(), JsonNode::class.java),
        )
        // The snapshot as sent, in order.
        assertEquals(
            jsonMapper.readValue(toJson(body["questions"]!!), JsonNode::class.java),
            jsonMapper.readValue(row.questions!!.data(), JsonNode::class.java),
        )
        assertNotNull(row.disclaimerAcknowledgedAt)
        assertNull(row.assignedTo)
    }

    @Test
    fun `a conflict check job is queued for the new submission`() {
        val id = reference(submit(request()))

        val job = job(id)!!
        assertEquals(CONFLICT_CHECK_JOB, job.type)
        assertEquals(JobStatus.PENDING, job.status)
    }

    @Test
    fun `phone is optional`() {
        val body = request().apply { remove("phone") }

        val id = reference(submit(body))

        assertNull(
            dsl
                .select(SUBMISSION.CLIENT_PHONE)
                .from(SUBMISSION)
                .where(SUBMISSION.ID.eq(id))
                .fetchSingle()
                .value1(),
        )
    }

    @Test
    fun `an intake with only contact details and matter type is accepted`() {
        val id = reference(submit(request(answers = emptyMap(), questions = emptyList())))

        val stored = dsl.selectFrom(SUBMISSION).where(SUBMISSION.ID.eq(id)).fetchSingle()
        assertEquals("{}", stored.answers!!.data().replace(" ", ""))
        assertEquals("[]", stored.questions!!.data().replace(" ", ""))
        assertNotNull(job(id))
    }

    @Test
    fun `no core field has to be answered or listed in questions`() {
        val answers = motorVehicleAnswers().filterKeys { it !in CoreFields.KEYS }
        val questions = IntakePayloads.motorVehicleQuestions().filter { it["key"] !in CoreFields.KEYS }

        assertEquals(201, submit(request("pi_motor_vehicle", answers, questions)).status)
    }

    @Test
    fun `a short narrative is accepted`() {
        val answers = motorVehicleAnswers().apply { put("narrative", "rear-ended") }

        assertEquals(201, submit(request("pi_motor_vehicle", answers)).status)
    }

    // Invalid payloads: 422, nothing saved

    @ParameterizedTest(name = "{0}")
    @MethodSource("badCoreFields")
    fun `an answered core field with the wrong type or over its limit is refused on its path`(case: BadCoreField) {
        val before = counts()

        val answers = motorVehicleAnswers().apply { put(case.key, case.value) }
        val questions =
            IntakePayloads.motorVehicleQuestions().apply {
                val kind =
                    CoreFields.ALL
                        .single { it.key == case.key }
                        .kind.literal
                if (none { it["key"] == case.key }) add(IntakePayloads.question(case.key, "A core question", kind = kind))
            }

        val response = submit(request("pi_motor_vehicle", answers, questions))

        assertEquals(listOf("answers.${case.key}"), fieldErrors(response))
        assertTrue(response.body.contains(case.message), response.body)
        assertEquals(before, counts())
    }

    /** A wrapper, so Micronaut doesn't try to inject the value as a bean. */
    class BadCoreField(
        private val name: String,
        val key: String,
        val value: Any,
        val message: String,
    ) {
        override fun toString() = name
    }

    @Test
    fun `an empty payload lists every missing field`() {
        val before = counts()

        assertEquals(
            listOf("answers", "disclaimerAcknowledged", "email", "fullName", "matterType", "questions"),
            fieldErrors(submit(emptyMap<String, Any>())),
        )
        assertEquals(before, counts())
    }

    @ParameterizedTest
    @ValueSource(strings = ["wills", "negligence", "PI_MOTOR_VEHICLE"])
    fun `an unsupported matter type is refused`(matterType: String) {
        val before = counts()

        val response = submit(request().apply { put("matterType", matterType) })

        assertEquals(listOf("matterType"), fieldErrors(response))
        assertTrue(response.body.contains("must be one of pi_motor_vehicle, pi_slip_and_fall"), response.body)
        assertEquals(before, counts())
    }

    @Test
    fun `a missing disclaimer acknowledgement is refused`() {
        assertEquals(listOf("disclaimerAcknowledged"), fieldErrors(submit(request().apply { remove("disclaimerAcknowledged") })))
    }

    @Test
    fun `a declined disclaimer is refused`() {
        val response = submit(request().apply { put("disclaimerAcknowledged", false) })

        assertEquals(listOf("disclaimerAcknowledged"), fieldErrors(response))
        assertTrue(response.body.contains("must be true"), response.body)
    }

    @Test
    fun `client contact fields are validated`() {
        val body =
            request().apply {
                put("fullName", " ")
                put("email", "not-an-email")
                put("phone", "call me maybe")
            }

        assertEquals(listOf("email", "fullName", "phone"), fieldErrors(submit(body)))
    }

    @Test
    fun `invalid collision answers are reported per field, together with envelope errors`() {
        val answers =
            motorVehicleAnswers().apply {
                put("narrative", 42)
                put("vehicles", listOf(mapOf("clientInVehicle" to listOf("yes"))))
                put("policeAttended", 7)
            }
        val body = request("pi_motor_vehicle", answers).apply { remove("email") }

        assertEquals(
            listOf("answers.narrative", "answers.policeAttended", "answers.vehicles[0].clientInVehicle", "email"),
            fieldErrors(submit(body)),
        )
    }

    @Test
    fun `a new question needs no core-api change, whatever its name`() {
        val answers =
            slipAndFallAnswers().apply {
                put("weatherConditions", "Icy")
                put("footwear", listOf("Boots"))
            }
        val questions =
            IntakePayloads.slipAndFallQuestions().apply {
                add(2, IntakePayloads.question("weatherConditions", "What was the weather like?", "About the fall"))
                add(IntakePayloads.question("footwear", "What were you wearing on your feet?", kind = "textList"))
            }
        val id = reference(submit(request("pi_slip_and_fall", answers, questions)))

        val stored =
            dsl
                .select(SUBMISSION.QUESTIONS)
                .from(SUBMISSION)
                .where(SUBMISSION.ID.eq(id))
                .fetchSingle()
                .value1()!!
        val keys = jsonMapper.readValue(stored.data(), JsonNode::class.java)!!.values().map { it.get("key")!!.stringValue }
        assertEquals(questions.map { it["key"] }, keys)
    }

    @Test
    fun `questions are required`() {
        val before = counts()

        assertEquals(listOf("questions"), fieldErrors(submit(request().apply { remove("questions") })))
        assertEquals(before, counts())
    }

    @Test
    fun `an answer missing from questions is refused, with snapshot errors`() {
        val questions =
            IntakePayloads.motorVehicleQuestions().apply {
                removeIf { it["key"] == "witnesses" }
                add(IntakePayloads.question("extra", " "))
            }

        assertEquals(
            listOf("answers.witnesses", "questions[18].label"),
            fieldErrors(submit(request("pi_motor_vehicle", questions = questions))),
        )
    }

    @Test
    fun `answers over a generic limit are refused without echoing them`() {
        val answers = motorVehicleAnswers().apply { put("details", "Zebulon ".repeat(2_000)) }
        val response =
            submit(
                request(
                    "pi_motor_vehicle",
                    answers,
                    IntakePayloads.motorVehicleQuestions().apply {
                        add(IntakePayloads.question("details", "Details"))
                    },
                ),
            )

        assertEquals(listOf("answers.details"), fieldErrors(response))
        assertFalse(response.body.contains("Zebulon"), response.body)
    }

    @Test
    fun `answers over 200 KB are refused`() {
        val answers = motorVehicleAnswers().apply { repeat(25) { put("long$it", "x".repeat(9_000)) } }
        val questions = IntakePayloads.motorVehicleQuestions().apply { repeat(25) { add(IntakePayloads.question("long$it", "Long")) } }

        assertEquals(listOf("answers"), fieldErrors(submit(request("pi_motor_vehicle", answers, questions))))
    }

    @Test
    fun `answers are required`() {
        assertEquals(listOf("answers"), fieldErrors(submit(request().apply { remove("answers") })))
    }

    @Test
    fun `malformed JSON is a 400`() {
        val response =
            client.send(
                HttpRequest.POST("/public/intake", """{"fullName": "Zebulon""").contentType(MediaType.APPLICATION_JSON_TYPE).withCaptcha(),
            )

        assertEquals(400, response.status, response.body)
    }

    // Transaction

    @Test
    fun `if the submission fails to commit, no job is queued and the client gets an error`() {
        val before = counts()

        // The trigger fails at commit, after the job has been inserted in the same transaction.
        val response = submit(request().apply { put("email", FAIL_ON_COMMIT_EMAIL) })

        assertEquals(500, response.status, response.body)
        assertEquals("""{"error":{"code":"INTERNAL_SERVER_ERROR","message":"Internal server error"}}""", response.body)
        assertEquals(before, counts())
    }

    @Test
    fun `if the job can't be queued, the submission is not saved`() {
        val before = counts()

        val response = submit(request().apply { put("email", FAIL_ENQUEUE_EMAIL) })

        assertEquals(500, response.status, response.body)
        assertEquals(before, counts())
    }

    // Logs

    @Test
    fun `the request body, answers, and question wording never appear in logs`() {
        val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        root.addAppender(appender)
        try {
            val id = reference(submit(request()))
            submit(
                request("pi_slip_and_fall", questions = IntakePayloads.slipAndFallQuestions().map { it + ("label" to "Marmalade label") }),
            )
            submit(request(questions = IntakePayloads.motorVehicleQuestions().map { it + ("label" to "Marmalade ".repeat(100)) }))
            submit(
                request(
                    answers = motorVehicleAnswers().filterKeys { it !in CoreFields.KEYS },
                    questions = IntakePayloads.motorVehicleQuestions().filter { it["key"] !in CoreFields.KEYS },
                ),
            )
            submit(request().apply { put("matterType", "wills") })
            submit(request().apply { put("email", FAIL_ON_COMMIT_EMAIL) })
            client.send(
                HttpRequest
                    .POST(
                        "/public/intake",
                        """{"fullName": "$CLIENT_NAME""",
                    ).contentType(MediaType.APPLICATION_JSON_TYPE)
                    .withCaptcha(),
            )

            val text =
                appender.list.map {
                    "${it.formattedMessage} ${it.keyValuePairs.orEmpty()} ${it.mdcPropertyMap} ${it.throwableProxy?.message}"
                }
            assertTrue(text.any { it.contains(id.toString()) }, "Expected the submission ID to be logged: $text")
            for (secret in listOf(
                "Zebulon",
                "zebulon@",
                "Quixote",
                NARRATIVE,
                "Northgate",
                "555-0100",
                "Broken wrist",
                "fail-",
                "Marmalade",
            )) {
                text.forEach { assertFalse(it.contains(secret), "Client data ($secret) in log: $it") }
            }
        } finally {
            root.detachAppender(appender)
        }
    }

    private companion object {
        /** One wrong type or over-limit value per core field, and the expected message. */
        @JvmStatic
        fun badCoreFields(): List<BadCoreField> =
            listOf(
                BadCoreField("opposingParties not a list", "opposingParties", "Northgate", "must be a list"),
                BadCoreField("othersInvolved too many", "othersInvolved", List(11) { "P$it" }, "must have at most 10 entries"),
                BadCoreField("otherDriverInsurer too long", "otherDriverInsurer", "x".repeat(201), "must be at most 200 characters"),
                BadCoreField("occurredOn not text", "occurredOn", listOf("May"), "must be text"),
                BadCoreField("narrative too long", "narrative", "x".repeat(10_001), "must be at most 10000 characters"),
                BadCoreField("outcomeSought not text", "outcomeSought", true, "must be text"),
            )

        const val FAIL_ON_COMMIT_EMAIL = "fail-on-commit@example.test"
        const val FAIL_ENQUEUE_EMAIL = "fail-enqueue@example.test"

        val FAILURE_TRIGGERS =
            """
            CREATE FUNCTION test_fail() RETURNS trigger LANGUAGE plpgsql AS ${'$'}${'$'}
            BEGIN
                RAISE EXCEPTION 'simulated failure';
            END;
            ${'$'}${'$'};
            CREATE CONSTRAINT TRIGGER test_fail_submission_on_commit AFTER INSERT ON submission
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                WHEN (NEW.client_email = '$FAIL_ON_COMMIT_EMAIL') EXECUTE FUNCTION test_fail();
            CREATE FUNCTION test_fail_enqueue() RETURNS trigger LANGUAGE plpgsql AS ${'$'}${'$'}
            BEGIN
                IF EXISTS (SELECT 1 FROM submission WHERE id = NEW.entity_id AND client_email = '$FAIL_ENQUEUE_EMAIL') THEN
                    RAISE EXCEPTION 'simulated failure';
                END IF;
                RETURN NEW;
            END;
            ${'$'}${'$'};
            CREATE TRIGGER test_fail_enqueue BEFORE INSERT ON job FOR EACH ROW EXECUTE FUNCTION test_fail_enqueue();
            """.trimIndent()
    }
}
