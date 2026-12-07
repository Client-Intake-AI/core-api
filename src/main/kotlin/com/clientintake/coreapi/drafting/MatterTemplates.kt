package com.clientintake.coreapi.drafting

import com.clientintake.coreapi.db.jooq.enums.MatterType
import io.micronaut.context.annotation.Value
import jakarta.inject.Singleton

/**
 * The standard pleading for one cause of action (LLD §8.3): what the model is told to follow, and the statutes the
 * Form 14A shell pleads. Statutes come only from here, never from model output.
 *
 * Ported from the prototype's `MATTER_TEMPLATES` (`IntakePortalAndClaimDrafter.jsx`). To change a template, bump its
 * [version]: drafts store the version they were made from. A changed template needs counsel's approval again.
 */
data class MatterTemplate(
    /** Stable name, e.g. `negligence`. */
    val id: String,
    val version: String,
    /** True only once counsel has reviewed this version (LLD §5). [MatterTemplateSelector] enforces it. */
    val counselApproved: Boolean,
    val causesOfAction: List<String>,
    val elements: List<String>,
    val standardRelief: List<String>,
    /** The material-fact paragraphs, in pleading order. */
    val factScaffold: List<String>,
    val statutes: List<String>,
)

private const val INTEREST =
    "Pre-judgment and post-judgment interest pursuant to ss. 128 and 129 of the Courts of Justice Act"
private const val FURTHER_RELIEF = "Such further and other relief as this Honourable Court may deem just"
private const val NEGLIGENCE_ACT = "Negligence Act, R.S.O. 1990, c. N.1"
private const val COURTS_OF_JUSTICE_ACT = "Courts of Justice Act, R.S.O. 1990, c. C.43"

// Not approved: counsel review of the PI templates is pending (LLD §5).
val NEGLIGENCE_TEMPLATE =
    MatterTemplate(
        id = "negligence",
        version = "1",
        counselApproved = false,
        causesOfAction = listOf("Negligence"),
        elements = listOf("Duty of care", "Standard of care and breach", "Causation", "Damages"),
        standardRelief =
            listOf(
                "General damages for personal injury",
                "Special damages for past and future out-of-pocket expenses",
                INTEREST,
                "Costs of this action on a substantial indemnity basis",
                FURTHER_RELIEF,
            ),
        factScaffold =
            listOf(
                "Identify the parties",
                "The incident: what happened, when, and where",
                "Particulars of the defendant's negligence (how the standard of care was breached)",
                "Causation: how the negligence caused the harm",
                "The plaintiff's injuries and resulting damages",
            ),
        statutes = listOf(NEGLIGENCE_ACT, COURTS_OF_JUSTICE_ACT),
    )

val OCCUPIERS_LIABILITY_TEMPLATE =
    MatterTemplate(
        id = "occupiers_liability",
        version = "1",
        counselApproved = false,
        causesOfAction = listOf("Occupiers' liability", "Negligence"),
        elements =
            listOf(
                "The defendant was an occupier of the premises",
                "Duty to keep persons reasonably safe",
                "Breach of that duty",
                "Causation",
                "Damages",
            ),
        standardRelief =
            listOf(
                "General damages for personal injury",
                "Special damages for past and future out-of-pocket expenses",
                INTEREST,
                "Costs of this action",
                FURTHER_RELIEF,
            ),
        factScaffold =
            listOf(
                "Identify the parties",
                "The defendant as occupier of the premises",
                "The hazardous condition of the premises",
                "The incident and the defendant's breach of the duty of care",
                "The plaintiff's injuries and resulting damages",
            ),
        statutes = listOf("Occupiers' Liability Act, R.S.O. 1990, c. O.2", NEGLIGENCE_ACT, COURTS_OF_JUSTICE_ACT),
    )

private val TEMPLATES: Map<MatterType, MatterTemplate> =
    mapOf(
        MatterType.PI_MOTOR_VEHICLE to NEGLIGENCE_TEMPLATE,
        MatterType.PI_SLIP_AND_FALL to OCCUPIERS_LIABILITY_TEMPLATE,
    )

/** No template exists for the matter type (e.g. wills: not a P0 matter type). */
class UnsupportedMatterTypeException(
    matterType: String,
) : RuntimeException("No pleading template for matter type '$matterType'")

/** The template exists but counsel hasn't approved this version, and approval is required. */
class TemplateNotApprovedException(
    template: MatterTemplate,
) : RuntimeException("Template ${template.id} version ${template.version} is not approved by counsel")

/** The template for a matter type, by its database literal (e.g. `pi_motor_vehicle`), approved or not. */
fun templateFor(matterType: String): MatterTemplate =
    MatterType.entries.firstOrNull { it.literal == matterType }?.let { TEMPLATES[it] }
        ?: throw UnsupportedMatterTypeException(matterType)

fun templateFor(matterType: MatterType): MatterTemplate = templateFor(matterType.literal)

/**
 * Picks the template to draft from. With `drafting.require-approved-templates` on (the default, and required in
 * production), a template counsel hasn't approved is refused.
 */
@Singleton
class MatterTemplateSelector(
    @param:Value("\${drafting.require-approved-templates:true}") private val requireApproved: Boolean,
) {
    fun forDrafting(matterType: MatterType): MatterTemplate = checkUsable(templateFor(matterType))

    internal fun checkUsable(template: MatterTemplate): MatterTemplate {
        if (requireApproved && !template.counselApproved) throw TemplateNotApprovedException(template)
        return template
    }
}
