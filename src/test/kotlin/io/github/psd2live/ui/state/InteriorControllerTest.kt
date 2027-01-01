/**
 * Verifies that `InteriorController` pointer routing rejects inactive canvases,
 * stale project generations, and preview mode.
 */
package io.github.psd2live.ui.state

import io.github.psd2live.document.interior.*
import io.github.psd2live.application.WorkspaceBackend
import io.github.psd2live.core.interior.*
import kotlin.test.*
import kotlinx.coroutines.*
import io.github.psd2live.rig.model.*

class InteriorControllerTest {
	private fun controller(
		state: () -> PSD2LiveState,
		scope: CoroutineScope,
		backend: WorkspaceBackend? = null,
	) =
		InteriorController(
			state,
			{ backend },
			scope,
			{ error("This test must not create an editor") },
			{},
			{ _, _, _, _, _ -> },
		)

	private fun effect(): NativeInteriorEffect {
		val sources = listOf("X", "Y").map { io.github.psd2live.format.model.Parameter(it, it, -1f, 1f, 0f) }
		val form = io.github.psd2live.format.model.MeshShape(io.github.psd2live.format.model.Floats.wrap(FloatArray(6)), 0f, 1f, io.github.psd2live.format.model.Rgb.White, io.github.psd2live.format.model.Rgb.Black)
		return NativeInteriorEffect(
			"effect",
			"mesh",
			"mesh",
			true,
			InteriorSurfaceSettings(),
			InteriorMotionSettings(sensitivityX = .4f, sensitivityY = .8f),
			sources,
			emptySet(),
			emptyList(),
			listOf(
				io.github.psd2live.format.model.BlendBinding(
					sources[0].id,
					io.github.psd2live.format.model.Floats.values(-1f, 0f, 1f),
					1,
					listOf(form, null, form),
				)
			),
			emptyList(),
			"mesh-stamp",
			emptyList(),
			0.0,
			4.0,
		)
	}

	@Test
	fun pointerRoutingRejectsInactiveCanvasesStaleProjectsAndPreviewMode() {
		val initial = PSD2LiveState()
		val workspace =
			initial.activeWorkspace.copy(
				canvases = listOf(CanvasWindowState("first"), CanvasWindowState("second")),
				activeCanvasId = "first",
			)
		var current = initial.copy(workspaces = listOf(workspace), activeWorkspaceId = workspace.id)
		val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
		val c = controller({ current }, scope)
		val effect = effect()
		try {
			c.mouse = true
			val first = current.forCanvas("first")
			c.pointer(first, effect, .5f, -.5f)
			assertEquals(.2f to -.4f, c.poseTarget)
			c.pointer(current.forCanvas("second"), effect, -1f, 1f)
			assertEquals(.2f to -.4f, c.poseTarget)
			current = current.copy(workspaces = listOf(workspace.copy(activeCanvasId = "second")))
			c.pointer(first, effect, -1f, 1f)
			assertEquals(.2f to -.4f, c.poseTarget)
			val second = current.forCanvas("second")
			c.pointer(second, effect, -1f, 1f)
			assertEquals(-.4f to .8f, c.poseTarget)
			current = current.copy(projectOpenGeneration = current.projectOpenGeneration + 1)
			c.pointer(second, effect, 0f, 0f)
			assertEquals(-.4f to .8f, c.poseTarget)
			val preview =
				current.copy(
					workspaces =
						listOf(
							current.activeWorkspace.copy(
								canvases = listOf(CanvasWindowState("second", CanvasMode.PREVIEW))
							)
						)
				)
			current = preview
			c.pointer(preview, effect, 0f, 0f)
			assertEquals(-.4f to .8f, c.poseTarget)
			assertFalse(c.acceptsMouse(preview))
		} finally {
			c.close()
			scope.cancel()
		}
	}
}
