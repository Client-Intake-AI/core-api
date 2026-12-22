package com.clientintake.coreapi.intake

import com.clientintake.coreapi.error.FieldError
import io.micronaut.json.tree.JsonNode

/**
 * A question whose answer core-api reads and validates itself: one of the [CoreFields]. [key] is its property in the
 * answers object. Every question is optional (PRI-69): it may be absent or null. Error messages describe the rule
 * only: they never echo the submitted value (it is client data).
 */
sealed class Question(
    val key: String,
) {
    /** The kind the question must have in the submission's `questions` snapshot. */
    abstract val kind: QuestionKind

    internal abstract fun validatePresent(
        value: JsonNode,
        path: String,
        errors: MutableList<FieldError>,
    )

    /** The texts answered in [answers]: none when unanswered, one for a text, each entry for a list. */
    abstract fun texts(answers: JsonNode): List<String>
}

/** Free text, trimmed length at most [maxLength]. */
class TextQuestion(
    key: String,
    val maxLength: Int = LONG_TEXT,
) : Question(key) {
    override val kind = QuestionKind.TEXT

    override fun validatePresent(
        value: JsonNode,
        path: String,
        errors: MutableList<FieldError>,
    ) {
        if (!value.isString) {
            errors.add(FieldError(path, "must be text"))
            return
        }
        if (value.stringValue.trim().length > maxLength) errors.add(FieldError(path, "must be at most $maxLength characters"))
    }

    override fun texts(answers: JsonNode): List<String> = listOfNotNull(answers.get(key)?.takeIf { it.isString }?.stringValue)
}

/** A list of short texts, e.g. names. */
class TextListQuestion(
    key: String,
    val maxItems: Int = MAX_ITEMS,
    val maxLength: Int = SHORT_TEXT,
) : Question(key) {
    override val kind = QuestionKind.TEXT_LIST

    override fun validatePresent(
        value: JsonNode,
        path: String,
        errors: MutableList<FieldError>,
    ) {
        if (!value.isArray) {
            errors.add(FieldError(path, "must be a list"))
            return
        }
        if (value.size() > maxItems) {
            errors.add(FieldError(path, "must have at most $maxItems entries"))
            return
        }
        value.values().forEachIndexed { i, item ->
            val itemPath = "$path[$i]"
            when {
                !item.isString || item.stringValue.isBlank() -> errors.add(FieldError(itemPath, "must be non-empty text"))
                item.stringValue.trim().length > maxLength ->
                    errors.add(FieldError(itemPath, "must be at most $maxLength characters"))
            }
        }
    }

    override fun texts(answers: JsonNode): List<String> =
        answers
            .get(key)
            ?.takeIf { it.isArray }
            ?.values()
            ?.filter { it.isString }
            ?.map { it.stringValue }
            .orEmpty()
}

const val SHORT_TEXT = 200
const val LONG_TEXT = 5_000
const val MAX_ITEMS = 10
