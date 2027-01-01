/**
 * Unit tests verifying concise Cubism-style semantic output alias generation
 * and preservation for swing modifiers.
 */
package io.github.psd2live.application

import io.github.psd2live.algorithms.swing.RigSwingEdit
import io.github.psd2live.algorithms.swing.SwingKind
import io.github.psd2live.algorithms.swing.SwingMotion
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierInstance
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SemanticOutputAliasesTest {
    @Test
    fun `forSwing creates concise Cubism-style parameter aliases and preserves existing ones`() {
        val swing = RigSwingEdit(
            id = "swing_ribbon_right_very_long_identifier_name",
            name = "Right Ribbon",
            targets = listOf("mesh_ribbon_r"),
            motions = listOf(
                SwingMotion(SwingKind.LATERAL, listOf("p0", "p1")),
                SwingMotion(SwingKind.VERTICAL, listOf("v0")),
            ),
        )
        val aliases = SemanticOutputAliases.forSwing(swing.id, swing)
        assertEquals(3, aliases.size)
        val lat0 = aliases.getValue("swing:lateral:0")
        val lat1 = aliases.getValue("swing:lateral:1")
        val vert0 = aliases.getValue("swing:vertical:0")
        assertTrue(lat0.startsWith("ParamSwing_"))
        assertTrue(lat0.endsWith("_Lat0"))
        assertTrue(lat1.endsWith("_Lat1"))
        assertTrue(vert0.endsWith("_Vert0"))
        assertEquals(3, setOf(lat0, lat1, vert0).size)
        for (value in aliases.values) {
            assertTrue(value.matches(Regex("[A-Za-z0-9_]+")), "Expected Cubism-safe ID, got $value")
            assertTrue(value.encodeToByteArray().size <= 48, "Expected short ID <= 48 bytes, got $value")
        }

        val instance = RigModifierInstance(
            id = swing.id,
            type = "swing",
            version = 1,
            targets = listOf(ModifierTarget("mesh", "mesh_ribbon_r")),
            outputAliases = aliases,
        )
        assertEquals(lat0, instance.outputId("swing:lateral:0"))
        assertEquals("swing:lateral:0", instance.localOutputName(lat0))

        // Existing aliases stay intact when new segment parameters are added to a motion.
        val updated = SemanticOutputAliases.forSwing(
            swing.id,
            swing.copy(motions = listOf(
                SwingMotion(SwingKind.LATERAL, listOf("p0", "p1")),
                SwingMotion(SwingKind.VERTICAL, listOf("v0", "v1")),
            )),
            aliases,
        )
        assertEquals(lat0, updated.getValue("swing:lateral:0"))
        assertNotEquals(vert0, updated.getValue("swing:vertical:1"))
    }
}
