package com.clientintake.coreapi.intake

import com.clientintake.coreapi.db.jooq.enums.MatterType
import com.clientintake.coreapi.error.FieldError
import io.micronaut.json.tree.JsonNode

/**
 * A versioned question set for one matter type. The answers object must contain only these questions' keys.
 * [version] is stored with every submission, so a change to the questions (Product hasn't finalised them, LLD §5)
 * means a new version rather than editing what older submissions were validated against.
 */
class IntakeSchema(
    val matterType: MatterType,
    val version: String,
    val questions: List<Question>,
) {
    init {
        requireUniqueKeys(questions)
    }

    /** Field errors for [answers], with paths like `answers.vehicles[0].driver`. Empty when valid. */
    fun validate(answers: JsonNode?): List<FieldError> = buildList { validateObject(answers, questions, "answers", this) }
}

/**
 * One question in a question set. [key] is its property in the answers object. Optional questions may be absent or
 * null. Error messages describe the rule only: they never echo the submitted value (it is client data).
 */
sealed class Question(
    val key: String,
    val required: Boolean,
) {
    internal abstract fun validatePresent(
        value: JsonNode,
        path: String,
        errors: MutableList<FieldError>,
    )
}

/** Free text, trimmed length between [minLength] (when answered) and [maxLength]. */
class TextQuestion(
    key: String,
    required: Boolean = false,
    val maxLength: Int = LONG_TEXT,
    val minLength: Int = 1,
) : Question(key, required) {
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
}

/** One of [options], e.g. `yes`, `no`, `unsure`. */
class ChoiceQuestion(
    key: String,
    val options: List<String>,
    required: Boolean = false,
) : Question(key, required) {
    override fun validatePresent(
        value: JsonNode,
        path: String,
        errors: MutableList<FieldError>,
    ) {
        if (!value.isString || value.stringValue !in options) {
            errors.add(FieldError(path, "must be one of ${options.joinToString()}"))
        }
    }
}

/** A list of short texts, e.g. names. A required list needs at least one entry. */
class TextListQuestion(
    key: String,
    required: Boolean = false,
    val maxItems: Int = MAX_ITEMS,
    val maxLength: Int = SHORT_TEXT,
) : Question(key, required) {
    override fun validatePresent(
        value: JsonNode,
        path: String,
        errors: MutableList<FieldError>,
    ) {
        if (!value.isArray) {
            errors.add(FieldError(path, "must be a list"))
            return
        }
        if (!checkSize(value.size(), required, maxItems, path, errors)) return
        value.values().forEachIndexed { i, item ->
            val itemPath = "$path[$i]"
            when {
                !item.isString || item.stringValue.isBlank() -> errors.add(FieldError(itemPath, "must be non-empty text"))
                item.stringValue.trim().length > maxLength ->
                    errors.add(FieldError(itemPath, "must be at most $maxLength characters"))
            }
        }
    }
}

/** A list of answer groups that repeat, e.g. one per vehicle. Each group is validated against [questions]. */
class GroupListQuestion(
    key: String,
    val questions: List<Question>,
    required: Boolean = false,
    val maxItems: Int = MAX_ITEMS,
) : Question(key, required) {
    init {
        requireUniqueKeys(questions)
    }

    override fun validatePresent(
        value: JsonNode,
        path: String,
        errors: MutableList<FieldError>,
    ) {
        if (!value.isArray) {
            errors.add(FieldError(path, "must be a list"))
            return
        }
        if (!checkSize(value.size(), required, maxItems, path, errors)) return
        value.values().forEachIndexed { i, group -> validateObject(group, questions, "$path[$i]", errors) }
    }
}

const val SHORT_TEXT = 200
const val LONG_TEXT = 5_000
const val MAX_ITEMS = 10

private fun validateObject(
    node: JsonNode?,
    questions: List<Question>,
    path: String,
    errors: MutableList<FieldError>,
) {
    if (node == null || node.isNull) {
        errors.add(FieldError(path, "is required"))
        return
    }
    if (!node.isObject) {
        errors.add(FieldError(path, "must be an object"))
        return
    }
    val known = questions.map { it.key }.toSet()
    // Unknown keys are refused so nothing outside the question set is stored.
    node.entries().map { it.key }.filter { it !in known }.sorted().forEach {
        errors.add(FieldError("$path.$it", "is not a question in this form"))
    }
    for (question in questions) {
        val value = node.get(question.key)
        val questionPath = "$path.${question.key}"
        if (value == null || value.isNull) {
            if (question.required) errors.add(FieldError(questionPath, "is required"))
        } else {
            question.validatePresent(value, questionPath, errors)
        }
    }
}

/** Adds an error and returns false if a list's [size] is out of bounds. */
private fun checkSize(
    size: Int,
    required: Boolean,
    maxItems: Int,
    path: String,
    errors: MutableList<FieldError>,
): Boolean {
    val error =
        when {
            required && size == 0 -> "must have at least one entry"
            size > maxItems -> "must have at most $maxItems entries"
            else -> return true
        }
    errors.add(FieldError(path, error))
    return false
}

private fun requireUniqueKeys(questions: List<Question>) {
    val duplicates = questions.groupBy { it.key }.filterValues { it.size > 1 }.keys
    require(duplicates.isEmpty()) { "Duplicate question keys: $duplicates" }
}
