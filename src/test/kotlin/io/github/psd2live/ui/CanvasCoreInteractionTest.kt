package io.github.psd2live.ui

import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.CanvasModeSession
import io.github.psd2live.ui.state.TabViewOptions
import io.github.psd2live.ui.state.hierarchyModeViewPreset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
}
