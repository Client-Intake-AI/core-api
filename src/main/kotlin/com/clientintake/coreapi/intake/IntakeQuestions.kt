package com.clientintake.coreapi.intake

import com.clientintake.coreapi.error.FieldError
import io.micronaut.json.tree.JsonNode
import io.micronaut.serde.annotation.Serdeable
import io.swagger.v3.oas.annotations.media.Schema

/** What a question asks for. The answer shapes: text, a list of texts, a choice value, choice values, groups. */
enum class QuestionKind(
    val literal: String,
) {
    TEXT("text"),
    TEXT_LIST("textList"),
    CHOICE("choice"),
    CHOICE_SET("choiceSet"),
    GROUP("group"),
}

const val MAX_QUESTIONS = 150
const val MAX_QUESTION_LABEL = 500

/**
 * One question as the client saw it (PRI-66): an entry of the submission's `questions` snapshot, in the order shown.
 * Client-supplied, so as untrusted as an answer: never log it, and keep it out of `toString`.
 */
@Serdeable
@Schema(description = "A question as the client was shown it.")
data class IntakeQuestion(
    /** The answer's key in `answers`. */
    val key: String,
    val label: String,
    /** The form section it was shown in. */
    val section: String? = null,
    @field:Schema(type = "string", allowableValues = ["text", "textList", "choice", "choiceSet", "group"])
    val kind: String,
    /** The options of a `choice` or `choiceSet` question. A choice answer holds the option's `value`. */
    val choices: List<QuestionChoice>? = null,
    /** The fields of each entry of a `group` question, e.g. per vehicle. */
    val fields: List<QuestionField>? = null,
) {
    override fun toString() = "IntakeQuestion(key=$key, kind=$kind)"
}

@Serdeable
data class QuestionChoice(
    val value: String,
    val label: String,
) {
    override fun toString() = "QuestionChoice"
}

@Serdeable
data class QuestionField(
    val key: String,
    val label: String,
) {
    override fun toString() = "QuestionField(key=$key)"
}

/** The parsed snapshot (only the entries without errors) and every error found. */
class QuestionsCheck(
    val questions: List<IntakeQuestion>,
    val errors: List<FieldError>,
)

/**
 * Validates the `questions` snapshot of an intake and checks it against [answers]: every answered key must be listed,
 * and a core field that is listed must have its kind. Paths look like `questions[3].choices[0].label`; messages never
 * echo a label or key. Properties other than the documented ones are ignored and not stored.
 */
fun checkQuestions(
    node: JsonNode?,
    answers: JsonNode?,
): QuestionsCheck {
    val error =
        when {
            node == null || node.isNull -> "is required"
            !node.isArray -> "must be a list"
            node.size() > MAX_QUESTIONS -> "must have at most $MAX_QUESTIONS questions"
            jsonBytes(node) > MAX_INTAKE_JSON_BYTES -> "must be at most 200 KB"
            else -> null
        }
    if (error != null) return QuestionsCheck(emptyList(), listOf(FieldError("questions", error)))

    val errors = mutableListOf<FieldError>()
    val questions = mutableListOf<IntakeQuestion>()
    // Every well-formed key, also of entries with other errors, so their answers aren't reported as unlisted too.
    val listedKeys = mutableSetOf<String>()
    node!!.values().forEachIndexed { i, entry ->
        val path = "questions[$i]"
        val key =
            entry
                .takeIf { it.isObject }
                ?.get("key")
                ?.takeIf { it.isString && ANSWER_KEY.matches(it.stringValue) }
                ?.stringValue
        if (key != null && !listedKeys.add(key)) {
            errors.add(FieldError("$path.key", "is repeated"))
            return@forEachIndexed
        }
        val question = parseQuestion(entry, path, errors) ?: return@forEachIndexed
        val core = CoreFields.ALL.firstOrNull { it.key == question.key }
        if (core != null && question.kind != core.kind.literal) {
            errors.add(FieldError("$path.kind", "must be ${core.kind.literal} for this question"))
        } else {
            questions.add(question)
        }
    }
    if (answers != null && answers.isObject) {
        answers
            .entries()
            .filter { !it.value.isNull && ANSWER_KEY.matches(it.key) && it.key !in listedKeys }
            .forEach { errors.add(FieldError("answers.${it.key}", "must be listed in questions")) }
    }
    return QuestionsCheck(questions, errors)
}

/** One snapshot entry, or null (with its errors added) when it's invalid. */
private fun parseQuestion(
    entry: JsonNode,
    path: String,
    errors: MutableList<FieldError>,
): IntakeQuestion? {
    if (!entry.isObject) {
        errors.add(FieldError(path, "must be an object"))
        return null
    }
    val before = errors.size
    val key = key(entry, path, errors)
    val label = label(entry, "label", path, errors, required = true)
    val section = label(entry, "section", path, errors, required = false)
    val kind =
        entry
            .get("kind")
            ?.takeIf { it.isString }
            ?.stringValue
            ?.let { k -> QuestionKind.entries.firstOrNull { it.literal == k } }
    if (kind == null) errors.add(FieldError("$path.kind", "must be one of ${QuestionKind.entries.joinToString { it.literal }}"))
    val choices =
        list(
            entry,
            "choices",
            path,
            errors,
            allowed = kind == null || kind == QuestionKind.CHOICE || kind == QuestionKind.CHOICE_SET,
            max = null,
        ) {
            item,
            itemPath,
            ->
            val value = label(item, "value", itemPath, errors, required = true)
            val choiceLabel = label(item, "label", itemPath, errors, required = true)
            if (value != null && choiceLabel != null) QuestionChoice(value, choiceLabel) else null
        }
    val fields =
        list(
            entry,
            "fields",
            path,
            errors,
            allowed = kind == null || kind == QuestionKind.GROUP,
            max = MAX_GROUP_FIELDS,
        ) { item, itemPath ->
            val fieldKey = key(item, itemPath, errors)
            val fieldLabel = label(item, "label", itemPath, errors, required = true)
            if (fieldKey != null && fieldLabel != null) QuestionField(fieldKey, fieldLabel) else null
        }
    fields?.let { list ->
        list.withIndex().filter { (i, f) -> list.take(i).any { it.key == f.key } }.forEach { (i, _) ->
            errors.add(FieldError("$path.fields[$i].key", "is repeated"))
        }
    }
    if (errors.size > before) return null
    return IntakeQuestion(key!!, label!!, section, kind!!.literal, choices?.ifEmpty { null }, fields?.ifEmpty { null })
}

private fun key(
    node: JsonNode,
    path: String,
    errors: MutableList<FieldError>,
): String? {
    val value = node.get("key")
    return when {
        value == null || value.isNull -> null.also { errors.add(FieldError("$path.key", "is required")) }
        !value.isString || !ANSWER_KEY.matches(value.stringValue) ->
            null.also { errors.add(FieldError("$path.key", "must match ${ANSWER_KEY.pattern}")) }
        else -> value.stringValue
    }
}

/** A label, section name, or choice value: non-blank text of at most [MAX_QUESTION_LABEL] characters, trimmed. */
private fun label(
    node: JsonNode,
    field: String,
    path: String,
    errors: MutableList<FieldError>,
    required: Boolean,
): String? {
    val value = node.get(field)
    val error =
        when {
            value == null || value.isNull -> if (required) "is required" else return null
            !value.isString -> "must be text"
            value.stringValue.isBlank() -> "must not be blank"
            value.stringValue.trim().length > MAX_QUESTION_LABEL -> "must be at most $MAX_QUESTION_LABEL characters"
            else -> return value.stringValue.trim()
        }
    errors.add(FieldError("$path.$field", error))
    return null
}

/** An optional list of objects (`choices`, `fields`), each parsed by [item]; null when absent. */
private fun <T> list(
    node: JsonNode,
    field: String,
    path: String,
    errors: MutableList<FieldError>,
    allowed: Boolean,
    max: Int?,
    item: (JsonNode, String) -> T?,
): List<T>? {
    val value = node.get(field)
    if (value == null || value.isNull) return null
    val error =
        when {
            !allowed ->
                if (field ==
                    "choices"
                ) {
                    "is allowed only for choice and choiceSet questions"
                } else {
                    "is allowed only for group questions"
                }
            !value.isArray -> "must be a list"
            max != null && value.size() > max -> "must have at most $max entries"
            else -> null
        }
    if (error != null) {
        errors.add(FieldError("$path.$field", error))
        return null
    }
    return value.values().mapIndexedNotNull { i, element ->
        val itemPath = "$path.$field[$i]"
        if (!element.isObject) null.also { errors.add(FieldError(itemPath, "must be an object")) } else item(element, itemPath)
    }
}
