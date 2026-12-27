package io.github.psd2live.scenario

import androidx.compose.ui.geometry.Offset
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.document.MeshSettings
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.algorithms.simulation.SimCollider
import io.github.psd2live.algorithms.simulation.SimKind
import io.github.psd2live.algorithms.simulation.SimMaterial
import io.github.psd2live.core.sim.SimScene
import io.github.psd2live.core.sim.SimTextureDirections
import io.github.psd2live.core.sim.SimulationCatalog
import io.github.psd2live.ui.CanvasTool
import io.github.psd2live.ui.EditHierarchyMode
import io.github.psd2live.ui.simulation.SimulationObstacleGeometry
import io.github.psd2live.ui.simulation.SimulationTextureDirectionGeometry
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.toolbarGroups
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.VertexGroupKind
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Line2D
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Locale
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import io.github.psd2live.rig.model.RigIrMapper

/**
 * End-to-end canvas painting for cloth texture directions (`texture_directions` / [SimTextureDirections]):
 * - painting a stroke across cloth triangles records sparse (u, v) directions with topology signature in 1 history step
 * - cancelling a stroke (Esc) commits nothing
 * - undo/redo and Alt-drag erasing work in 1 history step each
 * - uniform horizontal vs vertical painted directions change SimScene edgeAlong and bake fingerprint
 * - save + reopen preserves painted directions and fresh bake; clearAll resets cleanly
 */
@org.junit.jupiter.api.Tag("integration")
class SimulationTextureDirectionCanvasScenario {
	@TempDir lateinit var temp: Path

	@Test
	fun paintEraseCancelBakeAndReopenClothTextureDirections() = runBlocking {
		val projectFile = temp.resolve("sim-texture-directions.psd2live")
		var savedSimId: String
		var savedTopology: String
		var savedPaintedCount: Int
		var savedHorizontalFingerprint: String

		PSD2LiveViewModel().use { vm ->
			vm.setStateForTest(vm.state.value.copy(atlasSize = 512, exportMoc3 = false, generatePhysics = false))
			vm.setSimulationAutoBake(false)
			DesktopWorkspace(vm, temp.resolve("store")).use { workspace ->
				vm.attachWorkspace(workspace)
				suspend fun settle() {
					repeat(3) { withContext(Dispatchers.Main) { kotlinx.coroutines.yield() } }
					withTimeout(30_000) {
						vm.state.first {
							!it.workspaceEditBusy && !it.editorDraftBusy && !it.canvasEditBusy && !it.isAnalyzing && !it.isGenerating
						}
					}
					withContext(Dispatchers.Main) { kotlinx.coroutines.yield() }
				}

				workspace.importPsd(Characters.figurePsd(temp).toString(), true)
				settle()

				assertTrue(CanvasTool.SIM_TEXTURE_DIRECTION in toolbarGroups(EditHierarchyMode.SIMULATE).flatten())

				val puppet0 = vm.state.value.previewModel!!.rig.puppet
				val clothDrawable = puppet0.drawables
					.filter { (it.mesh?.indices?.size ?: 0) >= 6 }
					.firstOrNull { it.id.raw.contains("skirt", ignoreCase = true) || it.name.contains("skirt", ignoreCase = true) }
					?: puppet0.drawables.first { (it.mesh?.indices?.size ?: 0) >= 6 }
				val viewport = CanvasViewport(1.0, 0.0, 0.0, puppet0.canvasWidth, puppet0.canvasHeight)

				// Paint PIN weights at top edge of skirt so cloth hangs and bakes cleanly.
				withContext(Dispatchers.Main) {
					vm.beginVertexGroupPaint(clothDrawable.id.raw, VertexGroupKind.PIN)
					val editor = vm.canvasEditorFor(vm.state.value.activeCanvas.id)
					editor.activateTool(CanvasTool.WEIGHT_GRADIENT)
					val geom = assertNotNull(editor.evaluatedGeometry())
					val pos = assertNotNull(geom.worldPositions[clothDrawable.id])
					var minX = Float.POSITIVE_INFINITY; var maxX = Float.NEGATIVE_INFINITY
					var minY = Float.POSITIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY
					for (i in 0 until pos.size / 2) {
						minX = minOf(minX, pos[i * 2]); maxX = maxOf(maxX, pos[i * 2])
						minY = minOf(minY, pos[i * 2 + 1]); maxY = maxOf(maxY, pos[i * 2 + 1])
					}
					val cx = (minX + maxX) / 2f
					val topScreen = SimulationObstacleGeometry.worldToScreen(cx, maxY, viewport)
					val upperScreen = SimulationObstacleGeometry.worldToScreen(cx, maxY - (maxY - minY) * 0.25f, viewport)
					assertTrue(editor.press(topScreen, viewport, shift = false, alt = false))
					editor.move(upperScreen, viewport, shift = false)
					editor.release()
				}
				settle()

				val clothSim = RigSimEdit(
					id = "simSkirtGrain",
					name = "Skirt Grain",
					kind = SimKind.CLOTH,
					targets = listOf(clothDrawable.id.raw),
					material = SimMaterial.preset(SimKind.CLOTH).copy(anisotropy = 1f),
					inputs = RigSimEdit.defaultInputs(puppet0.parameters.mapTo(HashSet()) { it.id.raw }, SimKind.CLOTH),
					autoBake = false,
				)
				withContext(Dispatchers.Main) { vm.putSimulation(clothSim) }
				settle()

				val canvas = withContext(Dispatchers.Main) {
					vm.beginSimulationTextureDirectionEdit(clothSim.id)
					vm.canvasEditorFor(vm.state.value.activeCanvas.id)
				}

				// 1. Paint a horizontal grain stroke across the cloth mesh -> 1 history step.
				val nodesBeforePaint = assertNotNull(vm.state.value.historySnapshot).nodes.size
				val (strokeStart, strokeEnd) = withContext(Dispatchers.Main) {
					assertEquals(EditHierarchyMode.SIMULATE, canvas.hierarchyMode)
					assertEquals(CanvasTool.SIM_TEXTURE_DIRECTION, canvas.tool)
					val scene = assertNotNull(canvas.simTextureDirectionTool.scene())
					val target = scene.targets.single()
					val pos = target.positions
					var minX = Float.POSITIVE_INFINITY; var maxX = Float.NEGATIVE_INFINITY
					var minY = Float.POSITIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY
					for (i in 0 until pos.size / 2) {
						minX = minOf(minX, pos[i * 2]); maxX = maxOf(maxX, pos[i * 2])
						minY = minOf(minY, pos[i * 2 + 1]); maxY = maxOf(maxY, pos[i * 2 + 1])
					}
					val cy = (minY + maxY) / 2f
					val p0 = SimulationObstacleGeometry.worldToScreen(minX + 4f, cy, viewport)
					val p1 = SimulationObstacleGeometry.worldToScreen(maxX - 4f, cy, viewport)
					canvas.simTextureDirectionTool.brushRadius = 48f
					assertTrue(canvas.press(p0, viewport, shift = false, alt = false))
					assertTrue(canvas.simTextureDirectionTool.dragging)
					canvas.move(Offset((p0.x + p1.x) / 2f, p0.y), viewport, shift = false)
					canvas.move(p1, viewport, shift = false)
					canvas.release()
					p0 to p1
				}
				settle()

				val afterPaint = SimulationCatalog.entries(vm.state.value.rigEdits).single { it.id == clothSim.id }
				assertEquals(1, afterPaint.textureDirections.size)
				val paintedField = afterPaint.textureDirections.single()
				assertEquals(clothDrawable.id.raw, paintedField.mesh)
				assertEquals(SimTextureDirections.topology(RigIrMapper.drawableMeshToIr(clothDrawable.mesh!!)), paintedField.topology)
				assertTrue(paintedField.triangles.isNotEmpty(), "horizontal stroke paints cloth triangles")
				assertEquals(nodesBeforePaint + 1, assertNotNull(vm.state.value.historySnapshot).nodes.size, "entire stroke is one history step")

				// 2. Cancel during stroke (Esc) -> zero commit.
				val nodesBeforeCancel = assertNotNull(vm.state.value.historySnapshot).nodes.size
				withContext(Dispatchers.Main) {
					assertTrue(canvas.press(strokeStart, viewport, shift = false, alt = true))
					assertTrue(canvas.simTextureDirectionTool.dragging)
					canvas.move(strokeEnd, viewport, shift = false)
					assertTrue(canvas.cancelSimTextureDirection())
					assertFalse(canvas.simTextureDirectionTool.dragging)
					assertEquals(null, canvas.simTextureDirectionTool.draftByMesh)
				}
				settle()
				assertEquals(nodesBeforeCancel, assertNotNull(vm.state.value.historySnapshot).nodes.size, "cancelled stroke commits nothing")
				assertEquals(afterPaint.textureDirections, SimulationCatalog.entries(vm.state.value.rigEdits).single { it.id == clothSim.id }.textureDirections)

				// 3. Alt-drag erase -> removes painted triangles in 1 history step, Undo restores them.
				val nodesBeforeErase = assertNotNull(vm.state.value.historySnapshot).nodes.size
				withContext(Dispatchers.Main) {
					assertTrue(canvas.press(strokeStart, viewport, shift = false, alt = true))
					canvas.move(strokeEnd, viewport, shift = false)
					canvas.release()
				}
				settle()
				val afterEraseCount = SimulationCatalog.entries(vm.state.value.rigEdits).single { it.id == clothSim.id }
					.textureDirections.sumOf { it.triangles.size }
				assertTrue(afterEraseCount < paintedField.triangles.size, "Alt-drag erases painted triangles")
				assertEquals(nodesBeforeErase + 1, assertNotNull(vm.state.value.historySnapshot).nodes.size)

				withContext(Dispatchers.Main) { vm.undoHistory() }
				settle()
				assertEquals(paintedField.triangles.size, SimulationCatalog.entries(vm.state.value.rigEdits).single { it.id == clothSim.id }
					.textureDirections.sumOf { it.triangles.size })

				// 4. Compare vertical uniform fill vs horizontal uniform fill in SimScene edgeAlong and bake fingerprint.
				withContext(Dispatchers.Main) { canvas.simTextureDirectionTool.fillUniform(0f, 1f) }
				settle()
				val verticalSim = SimulationCatalog.entries(vm.state.value.rigEdits).single { it.id == clothSim.id }
				val verticalScene = SimScene.build(RigIrMapper.toIr(vm.state.value.previewModel!!.rig.puppet), verticalSim)

				withContext(Dispatchers.Main) { canvas.simTextureDirectionTool.fillUniform(1f, 0f) }
				settle()
				val horizontalSim = SimulationCatalog.entries(vm.state.value.rigEdits).single { it.id == clothSim.id }
				val horizontalScene = SimScene.build(RigIrMapper.toIr(vm.state.value.previewModel!!.rig.puppet), horizontalSim)

				val maxEdgeDiff = verticalScene.edgeAlong.indices.maxOf { i -> abs(verticalScene.edgeAlong[i] - horizontalScene.edgeAlong[i]) }
				assertTrue(maxEdgeDiff > 0.4f, "painting horizontal vs vertical cloth grain changes solver edgeAlong (maxDiff=$maxEdgeDiff)")

				// Bake horizontal cloth grain and verify fingerprint differs from vertical.
				withContext(Dispatchers.Main) { vm.bakeSimulation(clothSim.id) }
				withTimeout(90_000) {
					vm.state.first { st ->
						val cur = SimulationCatalog.entries(st.rigEdits).firstOrNull { it.id == clothSim.id }
						cur?.bake != null &&
							!SimulationCatalog.stale(st.rigEdits, st.previewModel!!.rig.puppet, cur) &&
							!st.workspaceEditBusy && !st.canvasEditBusy
					}
				}
				settle()
				val bakedHorizontal = SimulationCatalog.entries(vm.state.value.rigEdits).single { it.id == clothSim.id }
				savedSimId = bakedHorizontal.id
				savedTopology = bakedHorizontal.textureDirections.single().topology
				savedPaintedCount = bakedHorizontal.textureDirections.single().triangles.size
				savedHorizontalFingerprint = assertNotNull(bakedHorizontal.bake).fingerprint
				val verticalFingerprint = io.github.psd2live.algorithms.simulation.SimBake.fingerprint(RigIrMapper.toIr(vm.state.value.previewModel!!.rig.puppet), verticalSim)
				assertNotEquals(verticalFingerprint, savedHorizontalFingerprint, "horizontal and vertical painted grain produce distinct bake fingerprints")

				workspace.save(projectFile)
				settle()

				System.getenv("PSD2LIVE_SIM_TEXTURE_EVIDENCE_DIR")?.takeIf { it.isNotBlank() }?.let { dir ->
					val outDir = Path.of(dir)
					Files.createDirectories(outDir)
					Files.copy(projectFile, outDir.resolve("sim-texture-directions.psd2live"), StandardCopyOption.REPLACE_EXISTING)
					val comparison = renderGrainComparison(
						vm.state.value.previewModel!!,
						clothDrawable.id,
						verticalSim,
						horizontalSim,
						maxEdgeDiff,
						verticalFingerprint,
						savedHorizontalFingerprint,
					)
					ImageIO.write(comparison, "png", outDir.resolve("grain-comparison.png").toFile())
					Files.writeString(
						outDir.resolve("grain-metrics.json"),
						"""
						{
						  "simulation_id": "$savedSimId",
						  "mesh_id": "${clothDrawable.id.raw}",
						  "topology": "$savedTopology",
						  "painted_triangles": $savedPaintedCount,
						  "max_edge_along_diff": ${String.format(Locale.US, "%.3f", maxEdgeDiff)},
						  "vertical_fingerprint": "$verticalFingerprint",
						  "horizontal_fingerprint": "$savedHorizontalFingerprint"
						}
						""".trimIndent() + "\n",
					)
				}
			}
		}

		// 5. Reopen in a fresh workspace: painted directions + bake survive, and clearAll resets cleanly.
		PSD2LiveViewModel().use { vm ->
			DesktopWorkspace(vm, temp.resolve("store-reopen")).use { workspace ->
				vm.attachWorkspace(workspace)
				suspend fun settle() {
					repeat(3) { withContext(Dispatchers.Main) { kotlinx.coroutines.yield() } }
					withTimeout(30_000) {
						vm.state.first {
							!it.workspaceEditBusy && !it.editorDraftBusy && !it.canvasEditBusy && !it.isAnalyzing && !it.isGenerating
						}
					}
					withContext(Dispatchers.Main) { kotlinx.coroutines.yield() }
				}
				workspace.open(projectFile)
				settle()

				val reopened = SimulationCatalog.entries(vm.state.value.rigEdits).single { it.id == savedSimId }
				assertEquals(1, reopened.textureDirections.size)
				assertEquals(savedTopology, reopened.textureDirections.single().topology)
				assertEquals(savedPaintedCount, reopened.textureDirections.single().triangles.size)
				assertEquals(savedHorizontalFingerprint, assertNotNull(reopened.bake).fingerprint)
				assertFalse(SimulationCatalog.stale(vm.state.value.rigEdits, vm.state.value.previewModel!!.rig.puppet, reopened))

				val meshId = reopened.targets.single()
				val preview = assertNotNull(vm.state.value.previewModel)
				val layerId = preview.rig.layerIdByDrawableId[meshId] ?: meshId
				withContext(Dispatchers.Main) {
					vm.setSimulationAutoBake(false)
					vm.setPartMeshSettings(layerId, MeshSettings(maxEdgeDistance = 12f, interiorDensity = 12f))
				}
				settle()
				val remeshed = assertNotNull(vm.state.value.previewModel).rig.puppet
				val target = remeshed.drawables.single { it.id.raw == meshId }
				assertNotEquals(savedTopology, SimTextureDirections.topology(RigIrMapper.drawableMeshToIr(assertNotNull(target.mesh))))
				fun simulation() = SimulationCatalog.entries(vm.state.value.rigEdits).single { it.id == savedSimId }
				assertEquals(reopened.textureDirections, simulation().textureDirections)

				withContext(Dispatchers.Main) { vm.putSimulation(simulation().copy(name = "Renamed cloth")) }
				settle()
				assertEquals("Renamed cloth", simulation().name)
				val obstacle = remeshed.drawables.first { it.id != target.id && (it.mesh?.vertexCount ?: 0) > 0 }
				val colliders = listOf(SimCollider(obstacle.id.raw, 0, radius = 6f))
				withContext(Dispatchers.Main) { vm.putSimulationObstacles(savedSimId, colliders) }
				settle()
				assertEquals(colliders, simulation().colliders)
				assertEquals(reopened.textureDirections, simulation().textureDirections)

				// Clear all texture directions via canvas tool -> empties cleanly.
				withContext(Dispatchers.Main) {
					vm.beginSimulationTextureDirectionEdit(savedSimId)
					vm.canvasEditorFor(vm.state.value.activeCanvas.id).simTextureDirectionTool.clearAll()
				}
				settle()
				assertEquals(emptyList(), SimulationCatalog.entries(vm.state.value.rigEdits).single { it.id == savedSimId }.textureDirections)
			}
		}
	}

	private fun renderGrainComparison(
		model: io.github.psd2live.core.RigPreviewModel,
		targetId: DrawableId,
		verticalSim: RigSimEdit,
		horizontalSim: RigSimEdit,
		maxEdgeDiff: Float,
		verticalFp: String,
		horizontalFp: String,
	): BufferedImage {
		val panelW = 460
		val panelH = 460
		val img = BufferedImage(panelW * 2, panelH, BufferedImage.TYPE_INT_ARGB)
		val g = img.createGraphics()
		g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
		g.color = Color(28, 31, 38)
		g.fillRect(0, 0, panelW * 2, panelH)

		val geom = RigCanvasSupport.evaluateExact(model, emptyMap())
		val puppet = model.rig.puppet
		val drawable = puppet.drawables.first { it.id == targetId }
		val mesh = drawable.mesh!!
		val positions = geom.worldPositions.getValue(targetId)
		val scale = minOf((panelW - 40.0) / puppet.canvasWidth, (panelH - 64.0) / puppet.canvasHeight)
		val vp = CanvasViewport(scale, (panelW - puppet.canvasWidth * scale) / 2.0, (panelH - puppet.canvasHeight * scale) / 2.0 + 16.0, puppet.canvasWidth, puppet.canvasHeight)

		fun paintPanel(ox: Int, sim: RigSimEdit, title: String, subtitle: String) {
			val sub = g.create(ox, 0, panelW, panelH) as Graphics2D
			sub.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
			RigCanvasSupport.paintTexturedRig(sub, model, geom, vp)
			sub.color = Color(136, 216, 230, 115)
			sub.stroke = BasicStroke(1f)
			val triCount = mesh.indices.size / 3
			for (t in 0 until triCount) {
				val a = mesh.indices[t * 3]; val b = mesh.indices[t * 3 + 1]; val c = mesh.indices[t * 3 + 2]
				val ax = vp.x(positions[a * 2]); val ay = vp.yFromWorld(positions[a * 2 + 1])
				val bx = vp.x(positions[b * 2]); val by = vp.yFromWorld(positions[b * 2 + 1])
				val cx = vp.x(positions[c * 2]); val cy = vp.yFromWorld(positions[c * 2 + 1])
				sub.draw(Line2D.Double(ax, ay, bx, by))
				sub.draw(Line2D.Double(bx, by, cx, cy))
				sub.draw(Line2D.Double(cx, cy, ax, ay))
			}
			val field = sim.textureDirections.firstOrNull { it.mesh == targetId.raw }
			for (sample in field?.triangles.orEmpty()) {
				val a = mesh.indices[sample.triangle * 3]
				val b = mesh.indices[sample.triangle * 3 + 1]
				val c = mesh.indices[sample.triangle * 3 + 2]
				val (p0, p1) = SimulationTextureDirectionGeometry.screenGrainSegment(positions, a, b, c, sample, vp) ?: continue
				sub.color = Color(0, 0, 0, 180)
				sub.stroke = BasicStroke(3.4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
				sub.draw(Line2D.Double(p0.x.toDouble(), p0.y.toDouble(), p1.x.toDouble(), p1.y.toDouble()))
				sub.color = Color(74, 213, 197, 255)
				sub.stroke = BasicStroke(1.8f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
				sub.draw(Line2D.Double(p0.x.toDouble(), p0.y.toDouble(), p1.x.toDouble(), p1.y.toDouble()))
			}
			sub.color = Color(235, 240, 248)
			sub.font = Font("SansSerif", Font.BOLD, 14)
			sub.drawString(title, 14, 24)
			sub.color = Color(170, 182, 200)
			sub.font = Font("Monospaced", Font.PLAIN, 11)
			sub.drawString(subtitle, 14, 42)
			sub.dispose()
		}

		paintPanel(0, verticalSim, "Painted Vertical Grain", "fp=${verticalFp.take(12)}  maxEdgeAlongDiff=${String.format(Locale.US, "%.2f", maxEdgeDiff)}")
		paintPanel(panelW, horizontalSim, "Painted Horizontal Grain", "fp=${horizontalFp.take(12)}  tris=${horizontalSim.textureDirections.sumOf { it.triangles.size }}")
		g.color = Color(70, 76, 90)
		g.drawLine(panelW, 0, panelW, panelH)
		g.dispose()
		return img
	}
}
