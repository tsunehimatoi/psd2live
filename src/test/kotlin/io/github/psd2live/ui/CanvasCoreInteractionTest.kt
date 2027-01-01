/** Verifies unified rig mode tool palettes, pie menu hit testing/state machine, and shortcut registration. */
package io.github.psd2live.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import io.github.psd2live.ui.components.CanvasPieMenuKind
import io.github.psd2live.ui.components.PIE_DEADZONE_DP
import io.github.psd2live.ui.components.PieMenuController
import io.github.psd2live.ui.components.clampPieCenter
import io.github.psd2live.ui.components.hitTestPieSlice
import io.github.psd2live.ui.state.CanvasModeSession
import io.github.psd2live.ui.state.Keymap
import io.github.psd2live.ui.state.KeymapPreset
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.TabViewOptions
import io.github.psd2live.ui.state.hierarchyModeViewPreset
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CanvasCoreInteractionTest {

    @Test
    fun rigModeUnifiesSelectAndDeformAndMergesTransformIntoSelect() {
        val deformTools = toolbarGroups(EditHierarchyMode.DEFORM).flatten()
        val selectTools = toolbarGroups(EditHierarchyMode.SELECT).flatten()
        val editTools = toolbarGroups(EditHierarchyMode.EDIT).flatten()
        val paintTools = toolbarGroups(EditHierarchyMode.PAINT).flatten()

        assertEquals(deformTools, selectTools, "Legacy SELECT palette must alias unified DEFORM (Rig) palette")
        assertTrue(CanvasTool.SELECT in deformTools)
        assertFalse(CanvasTool.TRANSFORM in deformTools, "Standalone TRANSFORM should be merged into SELECT in Rig mode")
        assertFalse(CanvasTool.TRANSFORM in editTools, "Standalone TRANSFORM should be merged into SELECT in Mesh Edit mode")
        assertTrue(CanvasTool.PAINT_TRANSFORM in paintTools, "PAINT_TRANSFORM must remain in Paint mode")

        assertTrue(CanvasTool.INTERIOR in deformTools, "INTERIOR must be available in unified Rig mode")
        assertTrue(CanvasTool.FEATURE in deformTools, "FEATURE must be available in unified Rig mode")
        assertTrue(CanvasTool.BRUSH in deformTools)
        assertTrue(CanvasTool.SMOOTH in deformTools)
        assertTrue(CanvasTool.INFLATE in deformTools)

        assertTrue(createGroupOffered(EditHierarchyMode.DEFORM))
        assertTrue(createGroupOffered(EditHierarchyMode.SELECT))
        val rigRows = toolbarRows(EditHierarchyMode.DEFORM).flatten()
        assertTrue(CanvasTool.CREATE_WARP in rigRows)
        assertTrue(CanvasTool.CREATE_ROTATION in rigRows)
        assertTrue(CanvasTool.CREATE_DEFORM_PATH in rigRows)
    }

    @Test
    fun modeSessionDefaultsToRigDeformAndNormalizesSelect() {
        val session = CanvasModeSession(TabViewOptions.Default)
        val afterSelect = session.withHierarchyView(EditHierarchyMode.SELECT)
        assertEquals(EditHierarchyMode.DEFORM, afterSelect.viewMode)

        val preset = hierarchyModeViewPreset(EditHierarchyMode.DEFORM, TabViewOptions.Default)
        assertFalse(preset.showMesh)
        assertTrue(preset.showWarp)
        assertTrue(preset.showDeformPaths)
        assertEquals(preset, hierarchyModeViewPreset(EditHierarchyMode.SELECT, TabViewOptions.Default))

        val afterEdit = afterSelect.withHierarchyView(EditHierarchyMode.EDIT)
        assertEquals(EditHierarchyMode.EDIT, afterEdit.viewMode)
        assertTrue(afterEdit.view.showMesh)
    }

    @Test
    fun pieMenuRadialSliceHitTestingCoversAllSixSlicesAndDeadzone() {
        val center = Offset(500f, 400f)
        assertEquals(-1, hitTestPieSlice(center, center, 6, PIE_DEADZONE_DP))
        assertEquals(-1, hitTestPieSlice(center, center + Offset(10f, -10f), 6, PIE_DEADZONE_DP))

        val expectedCentersDeg = listOf(-90.0, -30.0, 30.0, 90.0, 150.0, -150.0)
        for ((index, deg) in expectedCentersDeg.withIndex()) {
            val rad = deg * PI / 180.0
            val nearPtr = center + Offset((cos(rad) * 80.0).toFloat(), (sin(rad) * 80.0).toFloat())
            val farPtr = center + Offset((cos(rad) * 350.0).toFloat(), (sin(rad) * 350.0).toFloat())
            assertEquals(index, hitTestPieSlice(center, nearPtr, 6, PIE_DEADZONE_DP), "Near hit failed for slice $index")
            assertEquals(index, hitTestPieSlice(center, farPtr, 6, PIE_DEADZONE_DP), "Far flick failed for slice $index")
        }
    }

    @Test
    fun pieMenuStateMachineSupportsHoldFlickReleaseAndTapClick() {
        val controller = PieMenuController(holdThresholdMs = 200L)
        val center = Offset(300f, 300f)

        assertTrue(controller.onTriggerKeyDown(CanvasPieMenuKind.MODE_FOCUS, center, nowMs = 1000L))
        assertFalse(controller.onTriggerKeyDown(CanvasPieMenuKind.MODE_FOCUS, center, nowMs = 1040L))
        controller.onPointerMove(center + Offset(0f, -80f), sliceCount = 6, deadzoneRadius = 24f)
        assertEquals(0, controller.active?.hoveredIndex)
        assertEquals(0, controller.onTriggerKeyUp(nowMs = 1120L))
        assertNull(controller.active)

        assertTrue(controller.onTriggerKeyDown(CanvasPieMenuKind.VIEW_OVERLAY, center, nowMs = 2000L))
        assertNull(controller.onTriggerKeyUp(nowMs = 2300L))
        assertNull(controller.active)

        assertTrue(controller.onTriggerKeyDown(CanvasPieMenuKind.MODE_FOCUS, center, nowMs = 3000L))
        assertNull(controller.onTriggerKeyUp(nowMs = 3080L))
        assertNotNull(controller.active)
        assertTrue(controller.active!!.latchedOpen)

        val bottomPos = center + Offset(0f, 90f)
        controller.onPointerMove(bottomPos, sliceCount = 6, deadzoneRadius = 24f)
        assertEquals(3, controller.active?.hoveredIndex)
        assertEquals(3, controller.onPrimaryClick(bottomPos, sliceCount = 6, deadzoneRadius = 24f))
        assertNull(controller.active)

        assertTrue(controller.onTriggerKeyDown(CanvasPieMenuKind.VIEW_OVERLAY, center, nowMs = 4000L))
        assertNull(controller.onTriggerKeyUp(nowMs = 4050L))
        assertNotNull(controller.active)
        assertTrue(controller.onTriggerKeyDown(CanvasPieMenuKind.VIEW_OVERLAY, center, nowMs = 4200L))
        assertNull(controller.active)

        val clamped = clampPieCenter(Offset(10f, 5f), IntSize(800, 600), marginPx = 120f)
        assertEquals(Offset(120f, 120f), clamped)
    }

    @Test
    fun pieMenuShortcutsRegisteredWithoutCollisionsAcrossAllPresets() {
        for (preset in KeymapPreset.entries) {
            val keymap = Keymap.of(preset)
            assertEquals("Ctrl+Tab", keymap.labelFor(ShortcutAction.PIE_MODE_MENU), "$preset PIE_MODE_MENU")
            assertEquals("Shift+Z", keymap.labelFor(ShortcutAction.PIE_VIEW_MENU), "$preset PIE_VIEW_MENU")
            for (action in listOf(ShortcutAction.PIE_MODE_MENU, ShortcutAction.PIE_VIEW_MENU)) {
                for (binding in keymap.bindingsFor(action)) {
                    assertEquals(emptyList(), keymap.conflictsFor(action, binding), "$preset $action collision")
                }
            }
        }
    }
}
