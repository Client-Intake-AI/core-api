package com.clientintake.coreapi.intake

import com.clientintake.coreapi.error.FieldError
import io.micronaut.json.JsonMapper
import io.micronaut.json.tree.JsonNode

// Limits on the answers (PRI-66). The core fields have their own (CoreFields); every other answer is checked for shape
// and size only, so core-web-app can add, remove, or reword questions without a core-api change.
const val MAX_ANSWERS = 100
const val MAX_ANSWER_TEXT = 10_000
const val MAX_ANSWER_LIST_ITEMS = 20
const val MAX_GROUP_ENTRIES = 10
const val MAX_GROUP_FIELDS = 30

/** The most the `answers` object, and the `questions` snapshot, may each take as JSON (UTF-8 bytes). */
const val MAX_INTAKE_JSON_BYTES = 200 * 1024

/** An answer key, a group field key, or a question key in the snapshot. */
val ANSWER_KEY = Regex("^[a-zA-Z][a-zA-Z0-9]{0,63}$")

private val json = JsonMapper.createDefault()

internal fun jsonBytes(node: JsonNode): Int = json.writeValueAsBytes(node).size

/**
 * Field errors for [answers], with paths like `answers.vehicles[0].driver`. Empty when valid. The core fields are
 * checked against their definitions; any other answer must be text, a list of texts, or a list of groups (objects
 * whose values are texts), within the limits above. A key that breaks [ANSWER_KEY] is reported on `answers`, never
 * in a path: it could hold anything. Null answers count as unanswered.
 */
fun validateAnswers(answers: JsonNode?): List<FieldError> {
    val errors = mutableListOf<FieldError>()
    when {
        answers == null || answers.isNull -> errors.add(FieldError("answers", "is required"))
        !answers.isObject -> errors.add(FieldError("answers", "must be an object"))
        jsonBytes(answers) > MAX_INTAKE_JSON_BYTES -> errors.add(FieldError("answers", "must be at most 200 KB"))
        answers.size() > MAX_ANSWERS -> errors.add(FieldError("answers", "must have at most $MAX_ANSWERS answers"))
        else -> {
            if (answers.entries().any { !ANSWER_KEY.matches(it.key) }) {
                errors.add(FieldError("answers", "every answer name must match ${ANSWER_KEY.pattern}"))
            }
            for (question in CoreFields.ALL) {
                val value = answers.get(question.key)
                val path = "answers.${question.key}"
                if (value == null || value.isNull) {
                    if (question.required) errors.add(FieldError(path, "is required"))
                } else {
                    question.validatePresent(value, path, errors)
                }
            }
            answers
                .entries()
                .filter { ANSWER_KEY.matches(it.key) && it.key !in CoreFields.KEYS }
                .forEach { validateOtherAnswer(it.value, "answers.${it.key}", errors) }
        }
    }
    return errors
}

private fun validateOtherAnswer(
    value: JsonNode,
    path: String,
    errors: MutableList<FieldError>,
) {
    when {
        value.isNull -> Unit
        value.isString -> checkText(value, path, errors)
        value.isArray && value.values().any { it.isObject } -> validateGroups(value, path, errors)
        value.isArray ->
            if (value.size() > MAX_ANSWER_LIST_ITEMS) {
                errors.add(FieldError(path, "must have at most $MAX_ANSWER_LIST_ITEMS entries"))
            } else {
                value.values().forEachIndexed { i, item ->
                    if (item.isString) checkText(item, "$path[$i]", errors) else errors.add(FieldError("$path[$i]", "must be text"))
                }
            }
        else -> errors.add(FieldError(path, "must be text, a list of texts, or a list of groups"))
    }
}

/** A repeating group, e.g. one entry per vehicle: objects whose values are texts. Nothing nests deeper. */
private fun validateGroups(
    value: JsonNode,
    path: String,
    errors: MutableList<FieldError>,
) {
    if (value.size() > MAX_GROUP_ENTRIES) {
        errors.add(FieldError(path, "must have at most $MAX_GROUP_ENTRIES entries"))
        return
    }
    value.values().forEachIndexed { i, group ->
        val groupPath = "$path[$i]"
        when {
            !group.isObject -> errors.add(FieldError(groupPath, "must be an object"))
            group.size() > MAX_GROUP_FIELDS -> errors.add(FieldError(groupPath, "must have at most $MAX_GROUP_FIELDS fields"))
            else -> {
                if (group.entries().any { !ANSWER_KEY.matches(it.key) }) {
                    errors.add(FieldError(groupPath, "every field name must match ${ANSWER_KEY.pattern}"))
                }
                group
                    .entries()
                    .filter { ANSWER_KEY.matches(it.key) }
                    .forEach { (key, field) ->
                        when {
                            field.isNull -> Unit
                            field.isString -> checkText(field, "$groupPath.$key", errors)
                            else -> errors.add(FieldError("$groupPath.$key", "must be text"))
                        }
                    }
            }
        }
    }
}

private fun checkText(
    value: JsonNode,
    path: String,
    errors: MutableList<FieldError>,
) {
    if (value.stringValue.length > MAX_ANSWER_TEXT) errors.add(FieldError(path, "must be at most $MAX_ANSWER_TEXT characters"))
}
