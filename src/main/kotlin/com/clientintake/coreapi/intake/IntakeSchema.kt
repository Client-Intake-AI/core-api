package com.clientintake.coreapi.intake

import com.clientintake.coreapi.error.FieldError
import io.micronaut.json.tree.JsonNode

/**
 * A question whose answer core-api reads and validates itself: one of the [CoreFields]. [key] is its property in the
 * answers object. Optional questions may be absent or null. Error messages describe the rule only: they never echo
 * the submitted value (it is client data).
 */
sealed class Question(
    val key: String,
    val required: Boolean,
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

/** Free text, trimmed length between [minLength] (when answered) and [maxLength]. */
class TextQuestion(
    key: String,
    required: Boolean = false,
    val maxLength: Int = LONG_TEXT,
    val minLength: Int = 1,
) : Question(key, required) {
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
        val length = value.stringValue.trim().length
        when {
            required && length == 0 -> errors.add(FieldError(path, "is required"))
            length in 1 until minLength -> errors.add(FieldError(path, "must be at least $minLength characters"))
            length > maxLength -> errors.add(FieldError(path, "must be at most $maxLength characters"))
        }
    }

    override fun texts(answers: JsonNode): List<String> = listOfNotNull(answers.get(key)?.takeIf { it.isString }?.stringValue)
}

/** A list of short texts, e.g. names. A required list needs at least one entry. */
class TextListQuestion(
    key: String,
    required: Boolean = false,
    val maxItems: Int = MAX_ITEMS,
    val maxLength: Int = SHORT_TEXT,
) : Question(key, required) {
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
        val error =
            when {
                required && value.size() == 0 -> "must have at least one entry"
                value.size() > maxItems -> "must have at most $maxItems entries"
                else -> null
            }
        if (error != null) {
            errors.add(FieldError(path, error))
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
