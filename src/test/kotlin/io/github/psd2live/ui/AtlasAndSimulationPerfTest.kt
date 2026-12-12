package io.github.psd2live.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.algorithms.simulation.SimKind
import io.github.psd2live.core.sim.SimulationCatalog
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.scenario.Characters
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.views.simulation.PreviewObstaclesLiveState
import io.github.psd2live.ui.views.simulation.meshBoundaryEdges
import io.github.psd2live.ui.views.texture.AtlasLiveDensityPreview
import io.github.psd2live.ui.views.texture.AtlasLiveState
import io.github.psd2live.ui.views.texture.AtlasOverlaySceneCache
import io.github.psd2live.ui.views.texture.AtlasSceneInput
import io.github.psd2live.ui.views.texture.TileFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AtlasAndSimulationPerfTest {
	@TempDir lateinit var temp: Path

	@Test
	fun meshBoundaryEdgesExtractsSilhouetteAndCachesByArrayIdentity() {
		// Unit quad split into 2 triangles: (0,1,2) and (0,2,3) -> diagonal (0,2) is shared (count 2), 4 outer edges have count 1.
		val indices = intArrayOf(0, 1, 2, 0, 2, 3)
		val first = meshBoundaryEdges(indices)
		val second = meshBoundaryEdges(indices)
		assertSame(first, second, "Boundary edges should be cached per index array instance")
		assertEquals(8, first.size, "Expected 4 boundary edges (8 vertex indices)")

		val edges = (0 until first.size step 2).map { i ->
			minOf(first[i], first[i + 1]) to maxOf(first[i], first[i + 1])
		}.toSet()
		assertEquals(setOf(0 to 1, 1 to 2, 2 to 3, 0 to 3), edges)
	}

	@Test
	fun atlasLiveStateTracksCameraAndCursorWithoutSpuriousInvalidation() {
		val live = AtlasLiveState()
		val v0 = live.version
		live.setViewSize(IntSize(800, 600), gpu = null)
		assertTrue(live.version > v0)
		val v1 = live.version
		// Setting the same view size is a no-op.
		live.setViewSize(IntSize(800, 600), gpu = null)
		assertEquals(v1, live.version)

		live.zoom = 2.0f
		live.pan = Offset(30f, -20f)
		val t = live.transform(1024, 1024)
		val pagePt = t.toPage(t.toView(128f, 256f))
		assertEquals(128f, pagePt.x, 1e-3f)
		assertEquals(256f, pagePt.y, 1e-3f)

		val hand = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
		live.setCursor(hand)
		assertSame(hand, live.cursorState.value)
	}

	@Test
	fun atlasOverlaySceneCacheMemoizesAcrossPanAndZoomAndDensityPreviewBypassesUiState() = runBlocking {
		withContext(Dispatchers.Main) {
			PSD2LiveViewModel().use { vm ->
				DesktopWorkspace(vm, temp.resolve("store")).use { workspace ->
					vm.attachWorkspace(workspace)
					val path = Characters.headPsd(temp)
					workspace.importPsd(path.toString(), discardUnsaved = true)
					withTimeout(30_000L) {
						while (vm.state.value.previewModel == null || vm.state.value.isBusy) delay(10L)
					}

					val snapshot = assertNotNull(vm.textureSnapshot())
					val page = 0
					val pageInfo = snapshot.atlas.pages[page]
					val tiles = snapshot.tiles(page)
					assertTrue(tiles.isNotEmpty())
					val cache = AtlasOverlaySceneCache()

					val vp1 = CanvasViewport(1.0, 0.0, 0.0, pageInfo.width.toFloat(), pageInfo.height.toFloat())
					val vpPanZoom = CanvasViewport(1.75, 42.0, -18.0, pageInfo.width.toFloat(), pageInfo.height.toFloat())
					val vpNearest = CanvasViewport(2.25, 42.0, -18.0, pageInfo.width.toFloat(), pageInfo.height.toFloat())

					fun input(vp: CanvasViewport, selected: Set<String> = emptySet()) = AtlasSceneInput(
						snapshot = snapshot,
						tiles = tiles,
						width = 640,
						height = 480,
						viewport = vp,
						showPage = true,
						heatmap = false,
						meshes = null,
						masks = emptyMap(),
						selected = selected,
						wireColor = 0x55FFFFFF,
						accentColor = 0xFF3399FF.toInt(),
					)

					val s1 = cache.scene(input(vp1)) { null }
					val s2 = cache.scene(input(vpPanZoom)) { null }
					assertSame(s1.overlay, s2.overlay, "OverlayScene must be reused across pan and zoom when scale < 2.0")

					val s3 = cache.scene(input(vpNearest)) { null }
					assertNotSame(s1.overlay, s3.overlay, "OverlayScene must rebuild when crossing nearest-neighbour scale >= 2.0")

					val s4 = cache.scene(input(vpNearest, selected = setOf(tiles.first().layerId))) { null }
					assertNotSame(s3.overlay, s4.overlay, "OverlayScene must rebuild when selection changes")

					val liftedTile = tiles.first()
					val s5 = cache.scene(input(vpNearest, selected = setOf(liftedTile.layerId))) { t ->
						if (t.layerId == liftedTile.layerId) TileFrame.of(t.copy(x = t.x + 12)) else null
					}
					assertNotSame(s4.overlay, s5.overlay, "OverlayScene must rebuild when a tile is lifted")

					// AtlasLiveDensityPreview updates factors and version without mutating vm.state.value.
					val stateBefore = vm.state.value
					val ver0 = AtlasLiveDensityPreview.version(vm)
					val factors = mapOf(liftedTile.layerId to 1.5f)
					AtlasLiveDensityPreview.set(vm, factors)
					assertEquals(factors, AtlasLiveDensityPreview.factors(vm))
					assertTrue(AtlasLiveDensityPreview.version(vm) > ver0)
					assertSame(stateBefore, vm.state.value, "Live density preview must not mutate global PSD2LiveState")
					AtlasLiveDensityPreview.clear(vm)
					assertTrue(AtlasLiveDensityPreview.factors(vm).isEmpty())

					// PreviewObstaclesLiveState caches RigCanvasSupport.evaluate across repeated draws of the same pose.
					val model = assertNotNull(vm.state.value.previewModel)
					val liveObstacles = PreviewObstaclesLiveState()
					val poseA = mapOf(ParameterId("ParamAngleX") to 0f)
					val poseB = mapOf(ParameterId("ParamAngleX") to 15f)
					val g1 = liveObstacles.geometry(model, poseA)
					val g2 = liveObstacles.geometry(model, poseA)
					assertSame(g1, g2, "PreviewObstaclesLiveState should reuse evaluated geometry when pose is unchanged")
					assertEquals(1, liveObstacles.evaluations)
					val g3 = liveObstacles.geometry(model, poseB)
					assertNotSame(g1, g3, "PreviewObstaclesLiveState should re-evaluate when pose changes")
					assertEquals(2, liveObstacles.evaluations)

					// SimulationObstacleTool and SimulationTextureDirectionTool cache Scene and track liveVersion.
					val targetDrawable = model.rig.puppet.drawables.first { (it.mesh?.indices?.size ?: 0) >= 3 }
					vm.setSimulationAutoBake(false)
					vm.putSimulation(
						RigSimEdit(
							id = "test_cloth",
							name = "Test Cloth",
							kind = SimKind.CLOTH,
							targets = listOf(targetDrawable.id.raw),
						),
					)
					withTimeout(10_000L) {
						while (SimulationCatalog.entries(vm.state.value.rigEdits).none { it.id == "test_cloth" }) delay(10L)
					}
					val editor = vm.canvasEditorFor(vm.state.value.activeCanvas.id)
					val obsTool = editor.simObstacleTool
					val obsScene1 = assertNotNull(obsTool.scene())
					val obsScene2 = assertNotNull(obsTool.scene())
					assertSame(obsScene1, obsScene2, "SimulationObstacleTool.scene() should cache per (sim, geometry)")

					val dirTool = editor.simTextureDirectionTool
					val dirScene1 = assertNotNull(dirTool.scene())
					val dirScene2 = assertNotNull(dirTool.scene())
					assertSame(dirScene1, dirScene2, "SimulationTextureDirectionTool.scene() should cache per (sim, geometry)")

					val dirVer0 = dirTool.liveVersion
					dirTool.hover(Offset(10f, 20f))
					val dirVer1 = dirTool.liveVersion
					assertTrue(dirVer1 > dirVer0, "Hovering should bump SimulationTextureDirectionTool.liveVersion")
					dirTool.hover(Offset(10f, 20f))
					assertEquals(dirVer1, dirTool.liveVersion, "Identical hover should not bump liveVersion")
					dirTool.clearHover()
					assertTrue(dirTool.liveVersion > dirVer1)
				}
			}
		}
	}
}
