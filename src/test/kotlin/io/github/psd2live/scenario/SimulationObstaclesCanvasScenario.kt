package io.github.psd2live.scenario

import androidx.compose.ui.geometry.Offset
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.core.sim.PlacedCollider
import io.github.psd2live.algorithms.simulation.RigSimEdit
import io.github.psd2live.algorithms.simulation.SimCollider
import io.github.psd2live.algorithms.simulation.SimKind
import io.github.psd2live.core.sim.SimScene
import io.github.psd2live.core.sim.SimulationCatalog
import io.github.psd2live.ui.CanvasTool
import io.github.psd2live.ui.EditHierarchyMode
import io.github.psd2live.ui.simulation.SimulationObstacleGeometry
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
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.VertexGroupKind
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.geom.Line2D
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Locale
import javax.imageio.ImageIO
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import io.github.psd2live.rig.model.RigIrMapper

/**
 * End-to-end canvas editing for simulation capsule obstacles (`obstacles` / [SimCollider]):
 * - adding by dragging on a non-target mesh, moving endpoints, resizing radius, and deleting (including last obstacle)
 * - capsule follows the bound mesh when rig parameters deform it
 * - cancelling a drag (Esc) leaves zero commits
 * - one drag commits exactly one history node (undo/redo)
 * - save + reopen preserves obstacles, live preview collision deflection, and bake consistency
 */
@org.junit.jupiter.api.Tag("integration")
class SimulationObstaclesCanvasScenario {
	@TempDir lateinit var temp: Path

	@Test
	fun addMoveResizeCancelDeleteFollowRigAndReopenWithBake() = runBlocking {
		val storeDir = temp.resolve("store")
		val projectFile = temp.resolve("sim-obstacles.psd2live")
		var savedSimId: String
		var savedCollider: SimCollider
		var savedBakeFingerprint: String

		PSD2LiveViewModel().use { vm ->
			vm.setStateForTest(vm.state.value.copy(atlasSize = 512, exportMoc3 = false, generatePhysics = false))
			vm.setSimulationAutoBake(false)
			DesktopWorkspace(vm, storeDir).use { workspace ->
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

				assertTrue(CanvasTool.SIM_OBSTACLE in toolbarGroups(EditHierarchyMode.SIMULATE).flatten())

				val puppet0 = vm.state.value.previewModel!!.rig.puppet
				val meshDrawables = puppet0.drawables.filter { (it.mesh?.vertexCount ?: 0) >= 6 }
				val targetMesh = meshDrawables.firstOrNull { it.id.raw.contains("back_hair", ignoreCase = true) || it.name.contains("back_hair", ignoreCase = true) }
					?: meshDrawables.first()
				// Pick a non-target mesh that sits across the lower half of back_hair (e.g. top or face) so collisions occur cleanly.
				val carrierMesh = meshDrawables
					.filter { it.id != targetMesh.id }
					.firstOrNull { it.id.raw.contains("top", ignoreCase = true) || it.name.contains("top", ignoreCase = true) }
					?: meshDrawables.first { it.id != targetMesh.id }

				val viewport = CanvasViewport(1.0, 0.0, 0.0, puppet0.canvasWidth, puppet0.canvasHeight)

				// Paint PIN weights on the upper part of targetMesh via WEIGHT_GRADIENT so roots are anchored and tips sway.
				withContext(Dispatchers.Main) {
					vm.beginVertexGroupPaint(targetMesh.id.raw, VertexGroupKind.PIN)
					val editor = vm.canvasEditorFor(vm.state.value.activeCanvas.id)
					editor.activateTool(CanvasTool.WEIGHT_GRADIENT)
					val geom = assertNotNull(editor.evaluatedGeometry())
					val pos = assertNotNull(geom.worldPositions[targetMesh.id])
					var minX = Float.POSITIVE_INFINITY; var maxX = Float.NEGATIVE_INFINITY
					var minY = Float.POSITIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY
					for (i in 0 until pos.size / 2) {
						minX = minOf(minX, pos[i * 2]); maxX = maxOf(maxX, pos[i * 2])
						minY = minOf(minY, pos[i * 2 + 1]); maxY = maxOf(maxY, pos[i * 2 + 1])
					}
					val cx = (minX + maxX) / 2f
					val topScreen = SimulationObstacleGeometry.worldToScreen(cx, maxY, viewport)
					val upperMidScreen = SimulationObstacleGeometry.worldToScreen(cx, maxY - (maxY - minY) * 0.35f, viewport)
					assertTrue(editor.press(topScreen, viewport, shift = false, alt = false))
					editor.move(upperMidScreen, viewport, shift = false)
					editor.release()
				}
				settle()

				val simEdit = RigSimEdit(
					id = "simBackHairObstacle",
					name = "Back Hair Obstacle",
					kind = SimKind.HAIR,
					targets = listOf(targetMesh.id.raw),
					inputs = RigSimEdit.defaultInputs(puppet0.parameters.mapTo(HashSet()) { it.id.raw }, SimKind.HAIR),
					autoBake = false,
				)
				withContext(Dispatchers.Main) { vm.putSimulation(simEdit) }
				settle()

				val canvas = withContext(Dispatchers.Main) {
					vm.beginSimulationObstacleEdit(simEdit.id)
					vm.canvasEditorFor(vm.state.value.activeCanvas.id)
				}

				// 1. Add a capsule by click-dragging between two vertices on the non-target carrier mesh.
				val nodesBeforeCreate = assertNotNull(vm.state.value.historySnapshot).nodes.size
				withContext(Dispatchers.Main) {
					assertEquals(EditHierarchyMode.SIMULATE, canvas.hierarchyMode)
					assertEquals(CanvasTool.SIM_OBSTACLE, canvas.tool)
					val scene = assertNotNull(canvas.simObstacleTool.scene())
					val positions = assertNotNull(scene.geometry.worldPositions[carrierMesh.id])
					val count = positions.size / 2
					val first = 0
					val second = (1 until count).maxBy { i ->
						hypot(positions[i * 2] - positions[first * 2], positions[i * 2 + 1] - positions[first * 2 + 1])
					}
					val pA = SimulationObstacleGeometry.worldToScreen(positions[first * 2], positions[first * 2 + 1], viewport)
					val pB = SimulationObstacleGeometry.worldToScreen(positions[second * 2], positions[second * 2 + 1], viewport)
					assertTrue(canvas.press(pA, viewport, shift = false, alt = false))
					assertTrue(canvas.simObstacleTool.dragging)
					assertTrue(canvas.simObstacleTool.creating)
					canvas.move(pB, viewport, shift = false)
					canvas.release()
				}
				settle()

				val afterCreate = SimulationCatalog.entries(vm.state.value.rigEdits).single { it.id == simEdit.id }
				assertEquals(1, afterCreate.colliders.size, "dragging on a non-target mesh creates one obstacle")
				assertEquals(carrierMesh.id.raw, afterCreate.colliders[0].mesh)
				assertNotEquals(afterCreate.colliders[0].a, afterCreate.colliders[0].b, "dragging between two vertices creates a capsule")
				assertEquals(nodesBeforeCreate + 1, assertNotNull(vm.state.value.historySnapshot).nodes.size, "creating an obstacle is one history step")

				// 2. Verify collider follows bound mesh when rig parameters deform it.
				val moveParam = puppet0.parameters.firstOrNull { it.id.raw == "ParamBodyAngleX" }
					?: puppet0.parameters.firstOrNull { it.id.raw == "ParamAngleX" }
					?: puppet0.parameters.first()
				val placedAtRest = withContext(Dispatchers.Main) {
					val scene = assertNotNull(canvas.simObstacleTool.scene())
					canvas.simObstacleTool.placedColliders(scene, viewport).single()
				}
				withContext(Dispatchers.Main) { vm.setParameterValue(moveParam.id, moveParam.max) }
				settle()
				val placedAtPosed = withContext(Dispatchers.Main) {
					val scene = assertNotNull(canvas.simObstacleTool.scene())
					canvas.simObstacleTool.placedColliders(scene, viewport).single()
				}
				assertTrue(
					hypot(placedAtPosed.worldA.x - placedAtRest.worldA.x, placedAtPosed.worldA.y - placedAtRest.worldA.y) > 0.5f ||
						hypot(placedAtPosed.worldB.x - placedAtRest.worldB.x, placedAtPosed.worldB.y - placedAtRest.worldB.y) > 0.5f,
					"bound collider must move with its deformed mesh when ${moveParam.id.raw} turns",
				)
				withContext(Dispatchers.Main) { vm.setParameterValue(moveParam.id, moveParam.default) }
				settle()

				// 3. Cancel during drag (Esc) -> zero history commit and colliders unchanged.
				val nodesBeforeCancel = assertNotNull(vm.state.value.historySnapshot).nodes.size
				val beforeCancel = SimulationCatalog.entries(vm.state.value.rigEdits).single { it.id == simEdit.id }.colliders
				withContext(Dispatchers.Main) {
					val scene = assertNotNull(canvas.simObstacleTool.scene())
					val placed = canvas.simObstacleTool.placedColliders(scene, viewport).single()
					canvas.simObstacleTool.selectedIndex = 0
					val rHandle = SimulationObstacleGeometry.radiusHandle(placed, endB = false)
					assertTrue(canvas.press(rHandle, viewport, shift = false, alt = false))
					assertTrue(canvas.simObstacleTool.dragging)
					canvas.move(rHandle + Offset(40f, 0f), viewport, shift = false)
					assertTrue(canvas.cancelSimObstacle(), "Esc cancels active obstacle drag")
					assertFalse(canvas.simObstacleTool.dragging)
					assertEquals(null, canvas.simObstacleTool.draftColliders)
				}
				settle()
				assertEquals(nodesBeforeCancel, assertNotNull(vm.state.value.historySnapshot).nodes.size, "cancelled drag commits no history node")
				assertEquals(beforeCancel, SimulationCatalog.entries(vm.state.value.rigEdits).single { it.id == simEdit.id }.colliders)

				// 4. Move endpoint B via drag -> one history step.
				val nodesBeforeMove = assertNotNull(vm.state.value.historySnapshot).nodes.size
				val beforeMove = beforeCancel.single()
				withContext(Dispatchers.Main) {
					val scene = assertNotNull(canvas.simObstacleTool.scene())
					val placed = canvas.simObstacleTool.placedColliders(scene, viewport).single()
					val positions = assertNotNull(scene.geometry.worldPositions[carrierMesh.id])
					val count = positions.size / 2
					val third = (0 until count).first { it != beforeMove.a && it != beforeMove.b }
					val pThird = SimulationObstacleGeometry.worldToScreen(positions[third * 2], positions[third * 2 + 1], viewport)
					assertTrue(canvas.press(placed.screenB, viewport, shift = false, alt = false))
					assertTrue(canvas.simObstacleTool.dragging)
					canvas.move(pThird, viewport, shift = false)
					canvas.release()
				}
				settle()
				val afterMove = SimulationCatalog.entries(vm.state.value.rigEdits).single { it.id == simEdit.id }.colliders.single()
				assertNotEquals(beforeMove.b, afterMove.b, "dragging endpoint B snaps to a new vertex on the bound mesh")
				assertEquals(nodesBeforeMove + 1, assertNotNull(vm.state.value.historySnapshot).nodes.size, "endpoint move commits one history step")

				// 5. Resize radius via handle drag -> one history step, undo/redo works.
				val nodesBeforeResize = assertNotNull(vm.state.value.historySnapshot).nodes.size
				val radiusBefore = afterMove.radius
				withContext(Dispatchers.Main) {
					val scene = assertNotNull(canvas.simObstacleTool.scene())
					val placed = canvas.simObstacleTool.placedColliders(scene, viewport).single()
					canvas.simObstacleTool.selectedIndex = 0
					val rHandle = SimulationObstacleGeometry.radiusHandle(placed, endB = false)
					val dir = Offset(rHandle.x - placed.screenA.x, rHandle.y - placed.screenA.y)
					val len = hypot(dir.x, dir.y).coerceAtLeast(1f)
					val outward = Offset(dir.x / len, dir.y / len)
					assertTrue(canvas.press(rHandle, viewport, shift = true, alt = false))
					canvas.move(rHandle + outward * 12f, viewport, shift = true)
					canvas.move(rHandle + outward * 24f, viewport, shift = true)
					canvas.release()
				}
				settle()
				val afterResize = SimulationCatalog.entries(vm.state.value.rigEdits).single { it.id == simEdit.id }.colliders.single()
				assertTrue(afterResize.radius > radiusBefore + 10f, "radius handle drag grows radius: $radiusBefore -> ${afterResize.radius}")
				assertEquals(afterResize.radius, afterResize.radiusB, 1e-3f, "Shift-drag locks both radii together")
				assertEquals(nodesBeforeResize + 1, assertNotNull(vm.state.value.historySnapshot).nodes.size, "entire drag commits one history step")

				withContext(Dispatchers.Main) { vm.undoHistory() }
				settle()
				assertEquals(radiusBefore, SimulationCatalog.entries(vm.state.value.rigEdits).single { it.id == simEdit.id }.colliders.single().radius, 1e-3f)
				withContext(Dispatchers.Main) { vm.redoHistory() }
				settle()
				assertEquals(afterResize.radius, SimulationCatalog.entries(vm.state.value.rigEdits).single { it.id == simEdit.id }.colliders.single().radius, 1e-3f)

				// 6. Delete the last obstacle cleanly via Delete action, then undo to keep it for bake + save/reopen.
				val nodesBeforeDelete = assertNotNull(vm.state.value.historySnapshot).nodes.size
				withContext(Dispatchers.Main) {
					canvas.simObstacleTool.selectedIndex = 0
					assertTrue(canvas.simObstacleTool.deleteSelection())
				}
				settle()
				assertEquals(emptyList(), SimulationCatalog.entries(vm.state.value.rigEdits).single { it.id == simEdit.id }.colliders, "deleting the last obstacle clears obstacles cleanly")
				assertEquals(nodesBeforeDelete + 1, assertNotNull(vm.state.value.historySnapshot).nodes.size)

				withContext(Dispatchers.Main) { vm.undoHistory() }
				settle()
				val restored = SimulationCatalog.entries(vm.state.value.rigEdits).single { it.id == simEdit.id }
				assertEquals(1, restored.colliders.size)
				savedSimId = restored.id
				savedCollider = restored.colliders.single()

				// 7. Bake with obstacle and save project.
				withContext(Dispatchers.Main) { vm.bakeSimulation(savedSimId) }
				withTimeout(90_000) {
					vm.state.first { st ->
						val current = SimulationCatalog.entries(st.rigEdits).firstOrNull { it.id == savedSimId }
						current?.bake != null &&
							!SimulationCatalog.stale(st.rigEdits, st.previewModel!!.rig.puppet, current) &&
							!st.workspaceEditBusy && !st.canvasEditBusy
					}
				}
				settle()
				val bakedBeforeSave = SimulationCatalog.entries(vm.state.value.rigEdits).single { it.id == savedSimId }
				savedBakeFingerprint = assertNotNull(bakedBeforeSave.bake, "bake with obstacle must succeed").fingerprint
				assertFalse(SimulationCatalog.stale(vm.state.value.rigEdits, vm.state.value.previewModel!!.rig.puppet, bakedBeforeSave))

				workspace.save(projectFile)
				settle()
				System.getenv("PSD2LIVE_SIM_EVIDENCE_DIR")?.takeIf { it.isNotBlank() }?.let { dir ->
					val outDir = Path.of(dir)
					Files.createDirectories(outDir)
					Files.copy(projectFile, outDir.resolve("sim-obstacles.psd2live"), StandardCopyOption.REPLACE_EXISTING)
				}
			}
		}

		// 8. Reopen in a fresh workspace and verify persisted obstacle, bake staleness, and live SimScene collider deflection.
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
				assertEquals(listOf(savedCollider), reopened.colliders, "obstacle survives save and reopen")
				assertNotNull(reopened.bake, "bake survives save and reopen")
				assertEquals(savedBakeFingerprint, reopened.bake!!.fingerprint)
				val previewModel = vm.state.value.previewModel!!
				val puppet = previewModel.rig.puppet
				assertFalse(SimulationCatalog.stale(vm.state.value.rigEdits, puppet, reopened), "bake remains fresh after reopen")

				// Verify live SimScene places the persisted collider, pushes particles out, and deflects motion vs baseline.
				val targetId = DrawableId(reopened.targets.first())
				val irPuppet = RigIrMapper.toIr(puppet)
				val sceneWithCollider = SimScene.build(irPuppet, reopened)
				val sceneWithoutCollider = SimScene.build(irPuppet, reopened.copy(colliders = emptyList()))
				sceneWithCollider.reset(irPuppet, emptyMap())
				sceneWithoutCollider.reset(irPuppet, emptyMap())
				assertEquals(1, sceneWithCollider.state.colliders.size, "live simulation preview loads persisted capsule collider")
				val colliderRest = sceneWithCollider.state.colliders.single()
				assertEquals(savedCollider.radius, colliderRest.radiusA, 1e-3f)
				assertEquals(savedCollider.radiusB, colliderRest.radiusB, 1e-3f)

				val param = puppet.parameters.firstOrNull { it.id.raw == "ParamAngleX" }?.id ?: ParameterId("ParamAngleX")
				val evidenceDir = System.getenv("PSD2LIVE_SIM_EVIDENCE_DIR")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
				val framesDir = evidenceDir?.resolve("frames")?.also { Files.createDirectories(it) }
				var peakDeflectionOverall = 0f
				var peakFrameImage: BufferedImage? = null
				var worstPenetration = 0f

				repeat(60) { frame ->
					val v = (sin(frame * Math.PI / 15.0) * 30.0).toFloat()
					val pose = mapOf(param to v)
					val irPose = mapOf(param.raw to v)
					sceneWithCollider.drive(irPuppet, irPose, 1f / 60f)
					sceneWithoutCollider.drive(irPuppet, irPose, 1f / 60f)
					val placed = sceneWithCollider.state.colliders.single()
					val posWith = assertNotNull(sceneWithCollider.positions(targetId.raw))
					val posWithout = assertNotNull(sceneWithoutCollider.positions(targetId.raw))
					var frameDeflection = 0f
					val count = posWith.size / 2
					for (i in 0 until count) {
						frameDeflection = maxOf(frameDeflection, hypot(posWith[i * 2] - posWithout[i * 2], posWith[i * 2 + 1] - posWithout[i * 2 + 1]))
						if (sceneWithCollider.solver.pinWeight[i] >= 0.5f) continue
						val ex = placed.bx - placed.ax
						val ey = placed.by - placed.ay
						val len2 = ex * ex + ey * ey
						val t = if (len2 > 1e-12f) (((posWith[i * 2] - placed.ax) * ex + (posWith[i * 2 + 1] - placed.ay) * ey) / len2).coerceIn(0f, 1f) else 0f
						val cx = placed.ax + ex * t
						val cy = placed.ay + ey * t
						val r = placed.radiusA + (placed.radiusB - placed.radiusA) * t
						val dist = hypot(posWith[i * 2] - cx, posWith[i * 2 + 1] - cy)
						worstPenetration = maxOf(worstPenetration, r - dist)
						assertTrue(dist >= r - 1.5f, "free particle $i penetrated capsule on frame $frame: dist=$dist < r=$r")
					}
					if (framesDir != null) {
						val rendered = renderCollisionComparisonFrame(
							previewModel, pose, targetId, posWithout, posWith, placed, frame, frameDeflection,
						)
						ImageIO.write(rendered, "png", framesDir.resolve(String.format(Locale.US, "frame_%03d.png", frame)).toFile())
						if (frameDeflection >= peakDeflectionOverall) {
							peakFrameImage = rendered
						}
					}
					peakDeflectionOverall = maxOf(peakDeflectionOverall, frameDeflection)
				}
				assertTrue(peakDeflectionOverall > 1f, "capsule obstacle visibly deflects simulated particles (maxDeflection=$peakDeflectionOverall)")

				if (evidenceDir != null) {
					peakFrameImage?.let { ImageIO.write(it, "png", evidenceDir.resolve("collision-comparison.png").toFile()) }
					val metrics = """
						{
						  "simulation_id": "$savedSimId",
						  "collider_mesh": "${savedCollider.mesh}",
						  "vertex_a": ${savedCollider.a},
						  "vertex_b": ${savedCollider.b},
						  "radius_a": ${savedCollider.radius},
						  "radius_b": ${savedCollider.radiusB},
						  "bake_fingerprint": "$savedBakeFingerprint",
						  "modifier_stack_active": ${vm.state.value.rigEdits.modifierStack != null},
						  "peak_deflection_px": ${String.format(Locale.US, "%.2f", peakDeflectionOverall)},
						  "max_penetration_px": ${String.format(Locale.US, "%.3f", worstPenetration)}
						}
					""".trimIndent() + "\n"
					Files.writeString(evidenceDir.resolve("collision-metrics.json"), metrics)
				}
			}
		}
	}

	private fun renderCollisionComparisonFrame(
		model: io.github.psd2live.core.RigPreviewModel,
		pose: Map<ParameterId, Float>,
		targetId: DrawableId,
		posWithout: FloatArray,
		posWith: FloatArray,
		collider: PlacedCollider,
		frame: Int,
		deflectionPx: Float,
	): BufferedImage {
		val panelW = 480
		val panelH = 480
		val image = BufferedImage(panelW * 2, panelH, BufferedImage.TYPE_INT_ARGB)
		val g = image.createGraphics()
		g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
		g.color = Color(28, 31, 38)
		g.fillRect(0, 0, panelW * 2, panelH)

		val baseGeom = RigCanvasSupport.evaluateExact(model, pose)
		val puppet = model.rig.puppet
		val scale = minOf((panelW - 40.0) / puppet.canvasWidth, (panelH - 64.0) / puppet.canvasHeight)
		val vp = CanvasViewport(scale, (panelW - puppet.canvasWidth * scale) / 2.0, (panelH - puppet.canvasHeight * scale) / 2.0 + 14.0, puppet.canvasWidth, puppet.canvasHeight)

		fun paintSide(offsetX: Int, positions: FloatArray, title: String, drawCollider: Boolean) {
			val sub = g.create(offsetX, 0, panelW, panelH) as Graphics2D
			sub.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
			val geom = io.github.psd2live.rig.model.RigDeformedGeometry(
				worldPositions = baseGeom.worldPositions + (targetId to positions),
				opacity = baseGeom.opacity,
				drawOrder = baseGeom.drawOrder,
			)
			RigCanvasSupport.paintTexturedRig(sub, model, geom, vp)
			// Draw simulated hair wireframe to make deflection unmistakable.
			val mesh = puppet.drawables.first { it.id == targetId }.mesh!!
			sub.color = Color(96, 200, 255, 130)
			sub.stroke = BasicStroke(1f)
			var t = 0
			while (t + 2 < mesh.indices.size) {
				val ia = mesh.indices[t]; val ib = mesh.indices[t + 1]; val ic = mesh.indices[t + 2]
				val ax = vp.x(positions[ia * 2]); val ay = vp.yFromWorld(positions[ia * 2 + 1])
				val bx = vp.x(positions[ib * 2]); val by = vp.yFromWorld(positions[ib * 2 + 1])
				val cx = vp.x(positions[ic * 2]); val cy = vp.yFromWorld(positions[ic * 2 + 1])
				sub.draw(Line2D.Double(ax, ay, bx, by))
				sub.draw(Line2D.Double(bx, by, cx, cy))
				sub.draw(Line2D.Double(cx, cy, ax, ay))
				t += 3
			}
			if (drawCollider) {
				val ax = vp.x(collider.ax); val ay = vp.yFromWorld(collider.ay)
				val bx = vp.x(collider.bx); val by = vp.yFromWorld(collider.by)
				val rA = collider.radiusA * vp.scale
				val rB = collider.radiusB * vp.scale
				sub.color = Color(240, 157, 56, 70)
				sub.fill(Ellipse2D.Double(ax - rA, ay - rA, rA * 2, rA * 2))
				sub.fill(Ellipse2D.Double(bx - rB, by - rB, rB * 2, rB * 2))
				sub.color = Color(240, 157, 56, 235)
				sub.stroke = BasicStroke(2.2f)
				sub.draw(Ellipse2D.Double(ax - rA, ay - rA, rA * 2, rA * 2))
				sub.draw(Ellipse2D.Double(bx - rB, by - rB, rB * 2, rB * 2))
				sub.draw(Line2D.Double(ax, ay, bx, by))
			}
			sub.color = Color(235, 240, 248)
			sub.font = Font("SansSerif", Font.BOLD, 14)
			sub.drawString(title, 14, 24)
			sub.dispose()
		}

		paintSide(0, posWithout, "Baseline (No Obstacle)  frame $frame", drawCollider = false)
		paintSide(panelW, posWith, String.format(Locale.US, "With Capsule Obstacle  deflection=%.1f px", deflectionPx), drawCollider = true)
		g.color = Color(70, 76, 90)
		g.drawLine(panelW, 0, panelW, panelH)
		g.dispose()
		return image
	}
}
