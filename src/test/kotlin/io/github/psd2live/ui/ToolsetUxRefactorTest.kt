/**
 * Unit tests for mode tool-slot separation, per-mode shortcut scopes across presets,
 * and lossless SceneStateCodec round-tripping of explicit meshing data.
 */
package io.github.psd2live.ui

import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.scene.ArtMeshNode
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.document.scene.SceneStateCodec
import io.github.psd2live.ui.state.Keymap
import io.github.psd2live.ui.state.KeymapPreset
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.ShortcutScope
import io.github.psd2live.ui.state.parseKeyBinding
import io.github.psd2live.ui.views.toolSlotsFor
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ToolsetUxRefactorTest {

    @Test
    fun editModeStrictlySeparatesSelectFromMeshAddDeleteAndKnifeSlots() {
        val editSlots = toolSlotsFor(EditHierarchyMode.EDIT)
        val selectSlot = editSlots.first { CanvasTool.SELECT in it.tools }
        val addSlot = editSlots.first { CanvasTool.MESH_POINT in it.tools }
        val deleteSlot = editSlots.first { CanvasTool.MESH_DELETE in it.tools }
        val knifeSlot = editSlots.first { CanvasTool.MESH_KNIFE in it.tools }

        assertNotEquals(selectSlot.id, addSlot.id, "SELECT must never share a slot with MESH_POINT (Add/Connect)")
        assertEquals(listOf(CanvasTool.MESH_POINT), addSlot.tools)
        assertEquals(listOf(CanvasTool.MESH_DELETE), deleteSlot.tools)
        assertEquals(listOf(CanvasTool.MESH_KNIFE), knifeSlot.tools)
        assertFalse(CanvasTool.MESH_POINT in selectSlot.tools)
        assertFalse(CanvasTool.MESH_DELETE in selectSlot.tools)
        assertFalse(CanvasTool.MESH_KNIFE in selectSlot.tools)
    }

    @Test
    fun deformModeHidesSpecialistSlotUnlessArmed() {
        val defaultSlots = toolSlotsFor(EditHierarchyMode.DEFORM, CanvasTool.SELECT)
        assertTrue(defaultSlots.none { CanvasTool.INTERIOR in it.tools || CanvasTool.FEATURE in it.tools })

        val withInterior = toolSlotsFor(EditHierarchyMode.DEFORM, CanvasTool.INTERIOR)
        assertTrue(withInterior.any { CanvasTool.INTERIOR in it.tools })
    }

    @Test
    fun perModeShortcutScopesGrantPureSingleLetterKeysWithZeroCollisionsAcrossAllPresets() {
        for (preset in KeymapPreset.entries) {
            val km = Keymap.of(preset)
            for (action in ShortcutAction.entries) {
                for (binding in km.bindingsFor(action)) {
                    assertEquals(
                        emptyList(),
                        km.conflictsFor(action, binding),
                        "Shortcut collision in preset $preset for $action (${binding.format()})",
                    )
                }
            }
        }

        val ps = Keymap.of(KeymapPreset.PHOTOSHOP)
        // Paint mode owns pure Photoshop single-letter keys without conflicting with Rig/Mesh!
        assertEquals(ShortcutAction.TOOL_PAINT_BRUSH, ps.match(parseKeyBinding("B"), ShortcutScope.CANVAS_PAINT))
        assertEquals(ShortcutAction.TOOL_PAINT_PENCIL, ps.match(parseKeyBinding("N"), ShortcutScope.CANVAS_PAINT))
        assertEquals(ShortcutAction.TOOL_PAINT_ERASER, ps.match(parseKeyBinding("E"), ShortcutScope.CANVAS_PAINT))
        assertEquals(ShortcutAction.TOOL_PAINT_BLUR, ps.match(parseKeyBinding("R"), ShortcutScope.CANVAS_PAINT))
        assertEquals(ShortcutAction.TOOL_PAINT_BUCKET, ps.match(parseKeyBinding("G"), ShortcutScope.CANVAS_PAINT))
        assertEquals(ShortcutAction.TOOL_PAINT_EYEDROPPER, ps.match(parseKeyBinding("I"), ShortcutScope.CANVAS_PAINT))
        assertEquals(ShortcutAction.TOOL_PAINT_SELECT, ps.match(parseKeyBinding("M"), ShortcutScope.CANVAS_PAINT))
        assertEquals(ShortcutAction.TOOL_PAINT_LINE, ps.match(parseKeyBinding("U"), ShortcutScope.CANVAS_PAINT))
        assertEquals(ShortcutAction.TOOL_PAINT_TRANSFORM, ps.match(parseKeyBinding("T"), ShortcutScope.CANVAS_PAINT))
        assertEquals(ShortcutAction.PAINT_RESET_COLORS, ps.match(parseKeyBinding("D"), ShortcutScope.CANVAS_PAINT))

        // Rig & Mesh mode owns its distinct mesh editing keys simultaneously!
        assertEquals(ShortcutAction.TOOL_MESH_POINT, ps.match(parseKeyBinding("A"), ShortcutScope.CANVAS_RIG_MESH))
        assertEquals(ShortcutAction.TOOL_MESH_DELETE, ps.match(parseKeyBinding("E"), ShortcutScope.CANVAS_RIG_MESH))
        assertEquals(ShortcutAction.TOOL_KNIFE, ps.match(parseKeyBinding("K"), ShortcutScope.CANVAS_RIG_MESH))
        assertEquals(ShortcutAction.MESH_RECONNECT, ps.match(parseKeyBinding("Shift+R"), ShortcutScope.CANVAS_RIG_MESH))
    }

    @Test
    fun sceneStateCodecRoundTripsMeshMeshingLosslesslyAndOmitsWhenUntouched() {
        val untouched = ArtMeshNode(
            id = "mesh_plain",
            name = "Plain",
            assetId = AssetId("asset_1"),
            restPositions = floatArrayOf(0f, 0f, 10f, 0f, 10f, 10f, 0f, 10f),
            assetUvs = floatArrayOf(0f, 0f, 10f, 0f, 10f, 10f, 0f, 10f),
            indices = intArrayOf(0, 1, 2, 0, 2, 3),
        )
        val edited = untouched.copy(
            id = "mesh_edited",
            name = "Edited",
            meshingExplicit = true,
            meshingUserEdges = intArrayOf(0, 2),
            meshingSupportEdges = intArrayOf(1, 3),
        )
        val scene = SceneState(meshes = listOf(untouched, edited))
        val encoded = SceneStateCodec.encode(scene)
        val decoded = SceneStateCodec.decode(encoded)

        val dPlain = decoded.requireMesh("mesh_plain")
        assertFalse(dPlain.meshingExplicit)
        assertEquals(0, dPlain.meshingUserEdges.size)
        assertEquals(0, dPlain.meshingSupportEdges.size)

        val dEdited = decoded.requireMesh("mesh_edited")
        assertTrue(dEdited.meshingExplicit)
        assertContentEquals(intArrayOf(0, 2), dEdited.meshingUserEdges)
        assertContentEquals(intArrayOf(1, 3), dEdited.meshingSupportEdges)
    }
}
