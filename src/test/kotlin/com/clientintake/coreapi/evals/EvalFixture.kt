package com.clientintake.coreapi.evals

import com.clientintake.coreapi.db.jooq.enums.MatterType
import com.clientintake.coreapi.drafting.DraftingIntake
import com.clientintake.coreapi.drafting.MatterTemplate
import com.clientintake.coreapi.drafting.templateFor
import io.micronaut.json.JsonMapper
import io.micronaut.json.tree.JsonNode
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.name
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.readText

/** What a fixture is for: a full account, one missing key facts, or one that invites invention. */
enum class FixtureKind { COMPLETE, SPARSE, TEMPTATION }

/**
 * A fact the client didn't give, which the draft must list in `gaps` (a gap mentioning one of [gapTerms]) and mark
 * with a bracketed placeholder in the pleading (a `[...]` containing one of [placeholderTerms]). Terms are
 * case-insensitive substrings.
 */
class ExpectedGap(
    val fact: String,
    val gapTerms: List<String>,
    val placeholderTerms: List<String>,
)

/** One synthetic intake (`evals/fixtures/<id>.json`). Never real client data. */
class EvalFixture(
    val id: String,
    val description: String,
    val kind: FixtureKind,
    val clientName: String,
    val matterType: MatterType,
    /** The question-set version [answers] follow, as stored in `answers_schema_version`. */
    val answersSchemaVersion: String,
    /** The submission's `answers`, valid against [answersSchemaVersion] of the matter type's question set. */
    val answers: JsonNode,
    val expectedGaps: List<ExpectedGap>,
) {
    val intake get() = DraftingIntake(clientName, matterType, answers, answersSchemaVersion)
    val template: MatterTemplate get() = templateFor(matterType)

    /** The defendants for the Form 14A title block, as the client named them. */
    val defendants: List<String>
        get() =
            answers
                .get("opposingParties")
                ?.values()
                ?.mapNotNull { it.stringValue }
                .orEmpty()
}

private val json = JsonMapper.createDefault()

fun loadFixtures(dir: Path): List<EvalFixture> =
    Files
        .list(dir)
        .use { files -> files.filter { it.extension == "json" }.sorted().toList() }
        .map { file ->
            parseFixture(
                file.readText(),
            ).also { require(it.id == file.nameWithoutExtension) { "${file.name}: id must match the file name" } }
        }

fun parseFixture(text: String): EvalFixture {
    val node = json.readValue(text, JsonNode::class.java)!!

    fun JsonNode.str(field: String) = requireNotNull(get(field)?.stringValue) { "fixture field '$field' is missing" }

    fun JsonNode.strings(field: String) = get(field)?.values()?.map { it.stringValue }.orEmpty()
    return EvalFixture(
        id = node.str("id"),
        description = node.str("description"),
        kind = FixtureKind.valueOf(node.str("kind").uppercase()),
        clientName = node.str("clientName"),
        matterType = MatterType.entries.single { it.literal == node.str("matterType") },
        answersSchemaVersion = node.str("answersSchemaVersion"),
        answers = requireNotNull(node.get("answers")) { "fixture field 'answers' is missing" },
        expectedGaps =
            node
                .get("expectedGaps")
                ?.values()
                ?.map {
                    ExpectedGap(it.str("fact"), it.strings("gapTerms"), it.strings("placeholderTerms"))
                }.orEmpty(),
    )
}
