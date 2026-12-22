package com.clientintake.coreapi.intake

/**
 * The intake answers core-api reads (PRI-66), defined once. The questionnaire itself lives in core-web-app and changes
 * without a backend deploy: every other answer is accepted generically ([validateAnswers]) and shown under the
 * wording stored with the submission. These keys are a contract with core-web-app: change one only with a matching
 * core-web-app change and a developer's review. Code reads them through these definitions, never as loose strings.
 *
 * Each applies to every matter type, with the type and limits question set v2 had (PRI-54). Every one is optional
 * (PRI-69): core-web-app decides which questions are asked and which are required. The contract is the key and the
 * type: a core field that is answered must have its type and fit its limits.
 */
object CoreFields {
    /** Names checked for conflicts (LLD §8.2), and the defendants. Optional: the client may not know them (PRI-54). */
    val OPPOSING_PARTIES = TextListQuestion("opposingParties")

    /** Other people or companies involved: checked for conflicts, and given to the model. */
    val OTHERS_INVOLVED = TextListQuestion("othersInvolved")

    /** The other driver's insurer (collisions), one name: checked for conflicts, never a defendant. */
    val OTHER_DRIVER_INSURER = TextQuestion("otherDriverInsurer", maxLength = SHORT_TEXT)

    /** Free text: an approximate date ("around March 2024") is fine. The prompt's date line. */
    val OCCURRED_ON = TextQuestion("occurredOn", maxLength = SHORT_TEXT)

    /** The client's account, the end of the prompt. */
    val NARRATIVE = TextQuestion("narrative", maxLength = 10_000)

    /** What the client hopes for. A prompt line when asked. */
    val OUTCOME_SOUGHT = TextQuestion("outcomeSought")

    val ALL: List<Question> = listOf(OPPOSING_PARTIES, OTHERS_INVOLVED, OTHER_DRIVER_INSURER, OCCURRED_ON, NARRATIVE, OUTCOME_SOUGHT)

    val KEYS: Set<String> = ALL.map { it.key }.toSet()

    /** The answers whose names are checked for conflicts, besides the client's own name. */
    val CONFLICT_CHECKED: List<Question> = listOf(OPPOSING_PARTIES, OTHERS_INVOLVED, OTHER_DRIVER_INSURER)
}
