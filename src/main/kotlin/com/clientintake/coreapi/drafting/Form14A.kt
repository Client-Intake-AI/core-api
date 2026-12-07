package com.clientintake.coreapi.drafting

/**
 * An Ontario Statement of Claim (Form 14A, Rules of Civil Procedure) as a structured document. Built only by
 * [buildForm14A], deterministic code rather than model output (LLD §4), so the shell always has the prescribed
 * parts. Plain text ([renderForm14AText]) and DOCX (PRI-31) both render from it.
 *
 * Holds client data (names, facts): never log it, and keep it out of `toString`-based messages.
 */
data class Form14A(
    val titleBlock: TitleBlock,
    val noticeToDefendant: NoticeToDefendant,
    val claim: Claim,
    val signatureBlock: SignatureBlock,
) {
    override fun toString() = "Form14A(claimParagraphs=${claim.paragraphs.size})"
}

data class TitleBlock(
    val court: List<String>,
    val plaintiffs: List<String>,
    /** "Plaintiff" or "Plaintiffs". */
    val plaintiffLabel: String,
    val defendants: List<String>,
    /** "Defendant" or "Defendants". */
    val defendantLabel: String,
    val documentTitle: String,
)

data class NoticeToDefendant(
    val heading: String,
    /** The prescribed notice text, one entry per paragraph. */
    val paragraphs: List<String>,
    /** The Rule 76 line, present only under the simplified procedure. */
    val simplifiedProcedure: String?,
    /** Who the claim is addressed to: each defendant, address to be filled in by the lawyer. */
    val recipients: List<String>,
)

data class Claim(
    val heading: String,
    /** Numbered from 1: the relief claimed, then the material facts from 2, then the statutes. */
    val paragraphs: List<ClaimParagraph>,
    /** The place-of-trial sentence, e.g. "The plaintiff proposes that this action be tried at Toronto, Ontario." */
    val placeOfTrial: String,
)

data class ClaimParagraph(
    val number: Int,
    val text: String,
    /** The relief items under paragraph 1, lettered (a), (b), (c); empty elsewhere. */
    val items: List<LetteredItem> = emptyList(),
)

data class LetteredItem(
    val letter: Char,
    val text: String,
)

/**
 * The lawyer's block. Deliberately has no name, LSO number, or firm fields: the shell is never signed (the AI never
 * signs), so each renderer prints blanks for the lawyer to complete.
 */
data class SignatureBlock(
    /** "Lawyer for the Plaintiff" or "Lawyer for the Plaintiffs". */
    val lawyerFor: String,
)

/**
 * The inputs to [buildForm14A]. Text is used as given: gaps arrive already written as bracketed placeholders (e.g.
 * `[DATE TO BE CONFIRMED]`). Blank entries are dropped. Statutes aren't an input: they come from [template] only.
 */
data class Form14AInput(
    val template: MatterTemplate,
    val plaintiffs: List<String>,
    val defendants: List<String>,
    val relief: List<String>,
    val materialFacts: List<String>,
    val placeOfTrial: String,
    /** Rule 76 simplified procedure. The default is an open question (LLD §13); the caller decides. */
    val simplified: Boolean,
) {
    override fun toString() = "Form14AInput(template=${template.id}@${template.version}, simplified=$simplified)"
}

const val PLAINTIFF_PLACEHOLDER = "[PLAINTIFF]"
const val DEFENDANT_PLACEHOLDER = "[DEFENDANT]"
const val PLACE_OF_TRIAL_PLACEHOLDER = "[CITY]"
const val ADDRESS_PLACEHOLDER = "[address]"

/** Standard Form 14A notice to the defendant, as in the prototype. Pending counsel review (LLD §5). */
val NOTICE_TO_DEFENDANT_PARAGRAPHS =
    listOf(
        "A LEGAL PROCEEDING HAS BEEN COMMENCED AGAINST YOU by the plaintiff. The claim made against you is set out " +
            "in the following pages.",
        "IF YOU WISH TO DEFEND THIS PROCEEDING, you or an Ontario lawyer acting for you must prepare a statement of " +
            "defence in Form 18A prescribed by the Rules of Civil Procedure, serve it on the plaintiff's lawyer or, " +
            "where the plaintiff does not have a lawyer, serve it on the plaintiff, and file it, with proof of " +
            "service in this court office, WITHIN TWENTY DAYS after this statement of claim is served on you, if " +
            "you are served in Ontario.",
        "If you are served in another province or territory of Canada or in the United States of America, the " +
            "period for serving and filing your statement of defence is forty days. If you are served outside " +
            "Canada and the United States of America, the period is sixty days.",
        "Instead of serving and filing a statement of defence, you may serve and file a notice of intent to defend " +
            "in Form 18B prescribed by the Rules of Civil Procedure. This will entitle you to ten more days within " +
            "which to serve and file your statement of defence.",
        "IF YOU FAIL TO DEFEND THIS PROCEEDING, JUDGMENT MAY BE GIVEN AGAINST YOU IN YOUR ABSENCE AND WITHOUT " +
            "FURTHER NOTICE TO YOU. IF YOU WISH TO DEFEND THIS PROCEEDING BUT ARE UNABLE TO PAY LEGAL FEES, LEGAL " +
            "AID MAY BE AVAILABLE TO YOU BY CONTACTING A LOCAL LEGAL AID OFFICE.",
    )

const val RULE_76_LINE =
    "THIS ACTION IS BROUGHT AGAINST YOU UNDER THE SIMPLIFIED PROCEDURE PROVIDED IN RULE 76 OF THE RULES OF CIVIL " +
        "PROCEDURE."

/** Port of the prototype's `buildForm14A`. Pure: identical inputs give an identical document. */
fun buildForm14A(input: Form14AInput): Form14A {
    val plaintiffs = input.plaintiffs.nonBlank()
    val defendants = input.defendants.nonBlank()
    val relief = input.relief.nonBlank()
    val facts = input.materialFacts.nonBlank()
    require(relief.isNotEmpty()) { "relief must not be empty" }
    require(relief.size <= 26) { "relief is lettered (a) to (z): at most 26 items" }

    val manyPlaintiffs = plaintiffs.size > 1
    val plaintiff = if (manyPlaintiffs) "plaintiffs" else "plaintiff"
    val reliefParagraph =
        ClaimParagraph(
            number = 1,
            text = if (manyPlaintiffs) "THE PLAINTIFFS CLAIM:" else "THE PLAINTIFF CLAIMS:",
            items = relief.mapIndexed { i, text -> LetteredItem('a' + i, text) },
        )
    val factParagraphs = facts.mapIndexed { i, text -> ClaimParagraph(number = i + 2, text = text) }
    val statutesParagraph =
        ClaimParagraph(
            number = facts.size + 2,
            text =
                "The $plaintiff ${if (manyPlaintiffs) "plead and rely" else "pleads and relies"} upon the " +
                    "${input.template.statutes.joinToString("; the ")}.",
        )

    return Form14A(
        titleBlock =
            TitleBlock(
                court = listOf("ONTARIO", "SUPERIOR COURT OF JUSTICE"),
                plaintiffs = plaintiffs.ifEmpty { listOf(PLAINTIFF_PLACEHOLDER) },
                plaintiffLabel = if (manyPlaintiffs) "Plaintiffs" else "Plaintiff",
                defendants = defendants.ifEmpty { listOf(DEFENDANT_PLACEHOLDER) },
                defendantLabel = if (defendants.size > 1) "Defendants" else "Defendant",
                documentTitle = "STATEMENT OF CLAIM",
            ),
        noticeToDefendant =
            NoticeToDefendant(
                heading = "TO THE DEFENDANT",
                paragraphs = NOTICE_TO_DEFENDANT_PARAGRAPHS,
                simplifiedProcedure = if (input.simplified) RULE_76_LINE else null,
                recipients = defendants.ifEmpty { listOf(DEFENDANT_PLACEHOLDER) },
            ),
        claim =
            Claim(
                heading = "CLAIM",
                paragraphs = listOf(reliefParagraph) + factParagraphs + statutesParagraph,
                placeOfTrial =
                    "The $plaintiff ${if (manyPlaintiffs) "propose" else "proposes"} that this action be tried at " +
                        "${input.placeOfTrial.trim().ifEmpty { PLACE_OF_TRIAL_PLACEHOLDER }}, Ontario.",
            ),
        signatureBlock = SignatureBlock(lawyerFor = "Lawyer for the ${if (manyPlaintiffs) "Plaintiffs" else "Plaintiff"}"),
    )
}

private fun List<String>.nonBlank() = map { it.trim() }.filter { it.isNotEmpty() }

private const val RULE = "____________________________________________________________"
private val LABEL_INDENT = " ".repeat(40)
private val BLOCK_INDENT = " ".repeat(32)

/**
 * Renders [doc] as plain text in the prototype's layout. Lines end with `\n` on every platform, and nothing depends
 * on the locale or the clock, so the output is byte-for-byte stable.
 */
fun renderForm14AText(doc: Form14A): String {
    val title = doc.titleBlock
    val notice = doc.noticeToDefendant
    val claim = doc.claim
    val out = StringBuilder()

    fun line(text: String = "") = out.append(text).append('\n')

    title.court.forEach { line(it) }
    line()
    line("Court File No. __________")
    line()
    line("B E T W E E N:")
    line()
    title.plaintiffs.forEach { line(it) }
    line(LABEL_INDENT + title.plaintiffLabel)
    line()
    line("- and -")
    line()
    title.defendants.forEach { line(it) }
    line(LABEL_INDENT + title.defendantLabel)
    line()
    line(RULE)
    line(title.documentTitle)
    line(RULE)
    line()
    line(notice.heading)
    notice.paragraphs.forEach {
        line()
        line(it)
    }
    notice.simplifiedProcedure?.let {
        line()
        line(it)
    }
    line()
    line("Date: __________________        Issued by: ______________________________")
    line("${BLOCK_INDENT}                  Local Registrar")
    line("${BLOCK_INDENT}Address of court office: ______________________")
    line()
    notice.recipients.forEachIndexed { i, recipient ->
        line((if (i == 0) "TO:     " else "AND TO: ") + recipient)
        line("        $ADDRESS_PLACEHOLDER")
    }
    line()
    line(RULE)
    line(claim.heading)
    claim.paragraphs.forEach { paragraph ->
        line()
        line("${paragraph.number}.  ${paragraph.text}")
        if (paragraph.items.isNotEmpty()) {
            line()
            paragraph.items.forEach { line("   (${it.letter}) ${it.text};") }
        }
    }
    line()
    line(claim.placeOfTrial)
    line()
    line("Date: __________________")
    line("${BLOCK_INDENT}______________________________________")
    line("${BLOCK_INDENT}[Lawyer name], LSO #__________")
    line("${BLOCK_INDENT}[Firm name and address]")
    line("${BLOCK_INDENT}Tel: __________  Fax: __________")
    line(BLOCK_INDENT + doc.signatureBlock.lawyerFor)
    return out.toString()
}
