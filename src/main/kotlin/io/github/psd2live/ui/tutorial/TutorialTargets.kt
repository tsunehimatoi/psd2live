/** Registry and Compose modifier for tracking window bounds of interactive tutorial targets. */
package io.github.psd2live.ui.tutorial

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned

enum class TutorialTargetId {
	FILE_MENU,
	FILE_IMPORT,
	FILE_EXPORT,
	FILE_MENU_BODY,
	TOOLS_MENU,
	PREVIEW_TAB,
	EDIT_TAB,
	HISTORY_TAB,
	VIEW_OPTIONS_MENU,
	LAYOUT_HIERARCHY_TOGGLE,
	LAYOUT_SIDEBAR_TOGGLES,
	LAYERS_DOCK,
	LAYER_ROW,
	MODEL_SETTINGS,
	PARAMETERS_DOCK,
	INSPECTOR_DOCK,
	TOOLS_DOCK,
	HIERARCHY_DOCK,
	HIERARCHY_TOOLBAR,
	HIERARCHY_TREE,
	DRAW_ORDER_RULER,
	MODE_BAR,
	CANVAS_TOOLBAR,
	TOOL_OPTIONS_BAR,
	VIEW_OPTIONS_BAR,
	STATUS_BAR,
	PLACEMENT_PANEL,
	CANVAS_VIEWPORT,
	SKELETON_DOCK,
	ANIMATION_DOCK,
	ANIMATION_EDITOR_DOCK,
	PHYSICS_DOCK,
	SIMULATION_DOCK,
	WORKSPACE_STRIP,
	DOCK_AREA,
	MATERIALS_DOCK,
}

class TutorialTargetRegistry {
	/** When false (normal editing), [tutorialTarget] attaches zero layout/window-bounds listeners. */
	var active by mutableStateOf(false)
	private val bounds = mutableStateMapOf<TutorialTargetId, Rect>()
	private val owners = mutableMapOf<TutorialTargetId, Any>()

	fun updateOwned(id: TutorialTargetId, owner: Any, rect: Rect) {
		owners[id] = owner
		update(id, rect)
	}

	fun clearOwned(id: TutorialTargetId, owner: Any) {
		if (owners[id] === owner) {
			owners.remove(id)
			clear(id)
		}
	}

	fun update(id: TutorialTargetId, rect: Rect?) {
		if (rect == null || rect.width <= 0f || rect.height <= 0f) {
			if (bounds.containsKey(id)) bounds.remove(id)
		} else if (bounds[id] != rect) {
			bounds[id] = rect
		}
	}

	fun clear(id: TutorialTargetId) {
		bounds.remove(id)
	}

	fun boundsOf(id: TutorialTargetId): Rect? = bounds[id]
}

val LocalTutorialTargets = compositionLocalOf<TutorialTargetRegistry?> { null }

@Composable
fun rememberTutorialTargetRegistry(): TutorialTargetRegistry = remember { TutorialTargetRegistry() }

fun Modifier.tutorialTarget(id: TutorialTargetId): Modifier = composed {
	val registry = LocalTutorialTargets.current
	if (registry == null || !registry.active) return@composed this
	val owner = remember(id, registry) { Any() }
	DisposableEffect(id, registry, owner) {
		onDispose { registry.clearOwned(id, owner) }
	}
	// Remembered: a new callback on each recomposition of the target updates the node, which asks for the window's
	// positions again and so for its whole picture to be drawn again (a pose change recomposes the canvas tools).
	val onPositioned = remember(id, registry, owner) {
		{ coordinates: androidx.compose.ui.layout.LayoutCoordinates ->
			if (!coordinates.isAttached) {
				registry.clearOwned(id, owner)
			} else {
				registry.updateOwned(id, owner, coordinates.boundsInWindow())
			}
		}
	}
	onGloballyPositioned(onPositioned)
}
