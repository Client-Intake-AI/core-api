package com.clientintake.coreapi.drafting

import com.clientintake.coreapi.db.jooq.enums.MatterType
import io.micronaut.context.ApplicationContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource

class MatterTemplatesTest {
    @Test
    fun `motor vehicle collision uses the negligence template`() {
        assertSame(NEGLIGENCE_TEMPLATE, templateFor(MatterType.PI_MOTOR_VEHICLE))
        assertEquals(listOf("Negligence"), NEGLIGENCE_TEMPLATE.causesOfAction)
    }

    @Test
    fun `slip and fall uses the occupiers liability template`() {
        assertSame(OCCUPIERS_LIABILITY_TEMPLATE, templateFor(MatterType.PI_SLIP_AND_FALL))
        assertEquals(listOf("Occupiers' liability", "Negligence"), OCCUPIERS_LIABILITY_TEMPLATE.causesOfAction)
    }

    @Test
    fun `selection by database literal returns the same template`() {
        assertSame(NEGLIGENCE_TEMPLATE, templateFor("pi_motor_vehicle"))
        assertSame(OCCUPIERS_LIABILITY_TEMPLATE, templateFor("pi_slip_and_fall"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["wills", "contract", "negligence", "PI_MOTOR_VEHICLE", ""])
    fun `unsupported matter types are refused`(matterType: String) {
        val error = assertThrows<UnsupportedMatterTypeException> { templateFor(matterType) }
        assertEquals("No pleading template for matter type '$matterType'", error.message)
    }

    @ParameterizedTest
    @EnumSource(MatterType::class)
    fun `every matter type a submission can have has a complete template`(matterType: MatterType) {
        val template = templateFor(matterType)

        listOf(
            template.causesOfAction,
            template.elements,
            template.standardRelief,
            template.factScaffold,
            template.statutes,
        ).forEach { assertTrue(it.isNotEmpty() && it.none(String::isBlank)) }
        assertTrue(template.statutes.any { it.startsWith("Courts of Justice Act") })
    }

    @ParameterizedTest
    @EnumSource(MatterType::class)
    fun `each template exposes its version and is not yet approved by counsel`(matterType: MatterType) {
        val template = templateFor(matterType)

        assertEquals("1", template.version)
        assertFalse(template.counselApproved, "counsel review is pending (LLD §5): no template is approved yet")
    }

    @ParameterizedTest
    @EnumSource(MatterType::class)
    fun `drafting with an unapproved template fails when approval is required`(matterType: MatterType) {
        val error = assertThrows<TemplateNotApprovedException> { MatterTemplateSelector(requireApproved = true).forDrafting(matterType) }
        val template = templateFor(matterType)
        assertEquals("Template ${template.id} version ${template.version} is not approved by counsel", error.message)
    }

    @ParameterizedTest
    @EnumSource(MatterType::class)
    fun `drafting with an unapproved template is allowed when approval is not required`(matterType: MatterType) {
        assertSame(templateFor(matterType), MatterTemplateSelector(requireApproved = false).forDrafting(matterType))
    }

    @Test
    fun `an approved template is used when approval is required`() {
        val approved = NEGLIGENCE_TEMPLATE.copy(counselApproved = true)

        assertSame(approved, MatterTemplateSelector(requireApproved = true).checkUsable(approved))
    }

    @Test
    fun `approval is required unless the setting turns it off`() {
        fun selector(properties: Map<String, Any>) =
            ApplicationContext
                .builder()
                .environments("test")
                .deduceEnvironment(false)
                .properties(properties)
                .start()
                .use { it.getBean(MatterTemplateSelector::class.java) }

        // A shell that sourced .env sets this, which would override the default being checked.
        assumeTrue(System.getenv("DRAFTING_REQUIRE_APPROVED_TEMPLATES") == null)
        assertThrows<TemplateNotApprovedException> { selector(emptyMap()).forDrafting(MatterType.PI_MOTOR_VEHICLE) }
        assertSame(
            NEGLIGENCE_TEMPLATE,
            selector(mapOf("drafting.require-approved-templates" to false)).forDrafting(MatterType.PI_MOTOR_VEHICLE),
        )
    }
}
