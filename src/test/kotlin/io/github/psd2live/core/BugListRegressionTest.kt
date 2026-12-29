package io.github.psd2live.core

import io.github.psd2live.algorithms.motion.*
import io.github.psd2live.commandArguments
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.format.compile.ClipSampler
import io.github.psd2live.format.eval.IrDeformationEvaluator
import io.github.psd2live.format.model.Clip
import io.github.psd2live.format.model.Curve
import io.github.psd2live.format.model.CurveSegment
import io.github.psd2live.rig.edit.withParameterDeleted
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.ChannelGrids
import io.github.psd2live.rig.model.ChannelValue
import io.github.psd2live.rig.model.ColorRgb
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.FormChannel
import io.github.psd2live.rig.model.KeyformAxis
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.MeshDeltaForm
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.RigDeformationEvaluator
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.rig.model.RotationPivotForm
import io.github.psd2live.rig.model.WarpLatticeForm
import io.github.psd2live.rig.model.withDerivedRenderRoot
import io.github.psd2live.targets.raster.gifCentisecondDelays
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.WindowMode
import io.github.psd2live.ui.utils.MainWindowModes
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.awt.image.BufferedImage
import java.nio.file.Files
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BugListRegressionTest {
	@Test
	fun exportCommandKeepsItsArgumentsWhenLanguageIsSet() {
		assertEquals(listOf("export", "model.psd2live", "--target", "gif"),
			commandArguments(arrayOf("--lang", "zh", "export", "model.psd2live", "--target", "gif")))
		assertEquals(listOf("export", "model.psd", "--target", "png-sequence"),
			commandArguments(arrayOf("export", "model.psd", "--lang", "en", "--target", "png-sequence")))
	}

	@Test
	fun aSavedWindowLargerThanTheScreenOpensWithinIt() {
		val area = java.awt.Rectangle(0, 0, 1707, 1019)
		assertEquals(java.awt.Rectangle(0, 0, 1707, 1019), MainWindowModes.windowedBounds(java.awt.Dimension(2560, 1500), null, area))
		assertEquals(java.awt.Rectangle(213, 99, 1280, 820), MainWindowModes.windowedBounds(java.awt.Dimension(1280, 820), null, area))
		assertEquals(java.awt.Rectangle(40, 30, 1280, 820),
			MainWindowModes.windowedBounds(java.awt.Dimension(1280, 820), java.awt.Point(40, 30), area))
		// A spot that no longer fits (the window was on another screen) is centred instead.
		assertEquals(java.awt.Rectangle(213, 99, 1280, 820),
			MainWindowModes.windowedBounds(java.awt.Dimension(1280, 820), java.awt.Point(1900, 30), area))
	}

	@Test
	fun windowModesPlaceTheWindowWithoutTheSystemMaximize() {
		val screen = java.awt.Rectangle(1707, 0, 1707, 1067)
		val taskbar = java.awt.Insets(0, 0, 48, 0)
		assertEquals(null, MainWindowModes.boundsFor(WindowMode.WINDOWED, screen, taskbar, windows = true))
		assertEquals(java.awt.Rectangle(1707, 0, 1707, 1019), MainWindowModes.boundsFor(WindowMode.MAXIMIZED, screen, taskbar, windows = true))
		assertEquals(screen, MainWindowModes.boundsFor(WindowMode.FULLSCREEN, screen, taskbar, windows = true))
		// An auto-hidden taskbar reserves nothing; maximized still leaves the bottom row so it is not full screen.
		assertEquals(java.awt.Rectangle(1707, 0, 1707, 1066),
			MainWindowModes.boundsFor(WindowMode.MAXIMIZED, screen, java.awt.Insets(0, 0, 0, 0), windows = true))
		assertEquals(screen, MainWindowModes.workArea(screen, java.awt.Insets(0, 0, 0, 0), windows = false))
		// A native frame in full screen puts its invisible resize edges past the monitor, so its content covers it.
		assertEquals(java.awt.Rectangle(1700, 0, 1721, 1074), MainWindowModes.coverWithBorder(screen, java.awt.Insets(0, 7, 7, 7)))
	}

	@Test
	fun aWindowSavedMaximizedBeforeModesOpensMaximized() {
		assertEquals(WindowMode.MAXIMIZED, AppSettings.windowModeOf(null, legacyMaximized = true))
		assertEquals(WindowMode.WINDOWED, AppSettings.windowModeOf(null, legacyMaximized = false))
		assertEquals(WindowMode.FULLSCREEN, AppSettings.windowModeOf("FULLSCREEN", legacyMaximized = true))
		assertEquals(WindowMode.WINDOWED, AppSettings.windowModeOf("UNKNOWN", legacyMaximized = false))
	}

	@Test
	fun twoBoneSurvivesACoincidentParentJoint() {
		val joint = SkeletonIk.twoBone(0.0, 0.0, 0.0, 10.0, 6.0, 8.0, 1.0)
		assertTrue(joint[0].isFinite() && joint[1].isFinite())
		val folded = SkeletonIk.twoBone(1.0, 2.0, 0.0, 0.0, 3.0, 4.0, -1.0)
		assertEquals(1.0, folded[0])
		assertEquals(2.0, folded[1])
	}

	@Test
	fun gifDelaysTrackTheRequestedFrameRate() {
		val delays = gifCentisecondDelays(6, 60f)
		assertEquals(10, delays.sum())
		assertTrue(delays.all { it in 1..2 })
		assertEquals(intArrayOf(1, 1, 1).toList(), gifCentisecondDelays(3, 120f).toList())
	}

	@Test
	fun bezierExportFollowsTimeHandles() {
		val curve = Curve("Param", 0f, 0f, listOf(CurveSegment.Bezier(0.9f, 0f, 0.95f, 0f, 1f, 100f)))
		assertTrue(ClipSampler.valueAt(curve, 0.5f) < 5f)
	}

	@Test
	fun oneShotFrameTimesIncludeTheClipEnd() {
		val clip = Clip("id", "name", "", "", 0.99f, 30f, loop = false, curves = emptyList())
		val times = ClipSampler.frameTimes(clip, 30f)
		assertEquals(0f, times.first())
		assertEquals(0.99f, times.last())
		val exact = Clip("id", "name", "", "", 1f, 30f, loop = false, curves = emptyList())
		assertEquals(31, ClipSampler.frameTimes(exact, 30f).size)
		assertEquals(30, ClipSampler.frameTimes(exact.copy(loop = true), 30f).size)
	}

	@Test
	fun shorteningAClipKeepsTheBezierThatRemains() {
		val curve = MotionCurve("Param", listOf(
			MotionKey(0f, 0f, outHandle = MotionHandle(0.1f, 80f)),
			MotionKey(1f, 100f, inHandle = MotionHandle(0.1f, -80f)),
		))
		val clip = MotionClip("id", "name", duration = 1f, curves = listOf(curve))
		val shortened = MotionKeyEdits.withDuration(clip, 0.5f)
		val kept = shortened.curves.single().keys
		assertEquals(2, kept.size)
		assertEquals(0.5f, kept.last().time)
		val before = MotionClips.sample(curve, 0.25f)
		val after = MotionClips.sample(shortened.curves.single(), 0.25f)
		assertTrue(kotlin.math.abs(before - after) < 0.5f, "before $before after $after")
	}

	@Test
	fun floodFillHonorsOpacity() {
		val image = BufferedImage(2, 1, BufferedImage.TYPE_INT_ARGB)
		image.setRGB(0, 0, 0xFFFF0000.toInt())
		image.setRGB(1, 0, 0xFFFF0000.toInt())
		RasterPaintEngine.floodFill(image, 0, 0, 0xFF00FF00.toInt(), 0, opacity = 0.5f)
		val alpha = (image.getRGB(0, 0) ushr 24) and 0xFF
		assertTrue(alpha in 120..135, "alpha $alpha")
	}

	@Test
	fun exportPublishReplacesThePreviousSetAndRollsBack() {
		val root = Files.createTempDirectory("psd2live-export")
		val stage = Files.createTempDirectory(root, "stage-")
		Files.writeString(root.resolve("a.png"), "old-a")
		Files.writeString(root.resolve("b.png"), "old-b")
		Files.writeString(root.resolve("notes.txt"), "keep")
		Files.writeString(root.resolve("model.gif.report.json"),
			"""{"target":"gif","compiler":"test","files":["a.png","b.png"],"losses":[]}""")
		Files.writeString(stage.resolve("a.png"), "new-a")
		ExportPublication.commit(root, stage, listOf("a.png"), "model.gif.report.json",
			"""{"target":"gif","compiler":"test","files":["a.png"],"losses":[]}""")
		assertEquals("new-a", Files.readString(root.resolve("a.png")))
		assertTrue(!Files.exists(root.resolve("b.png")))
		assertEquals("keep", Files.readString(root.resolve("notes.txt")))

		Files.writeString(root.resolve("a.png"), "kept-a")
		Files.writeString(root.resolve("b.png"), "kept-b")
		val again = Files.createTempDirectory(root, "stage-")
		Files.writeString(again.resolve("a.png"), "failed-a")
		Files.writeString(again.resolve("b.png"), "failed-b")
		var moved = 0
		assertFailsWith<IllegalStateException> {
			ExportPublication.commit(root, again, listOf("a.png", "b.png"), "model.gif.report.json",
				"""{"target":"gif","compiler":"test","files":["a.png","b.png"],"losses":[]}""") { source, target ->
				moved++
				if (moved > 1) throw IllegalStateException("disk full")
				Files.move(source, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
			}
		}
		assertEquals("kept-a", Files.readString(root.resolve("a.png")))
		assertEquals("kept-b", Files.readString(root.resolve("b.png")))
	}

	@Test
	fun unbindingLastParameterFromNestedWarpKeepsDefaultPlacementChildMeshAndBezierControls() {
		fun rectLattice(rows: Int, cols: Int, x0: Float, y0: Float, x1: Float, y1: Float): FloatArray {
			val out = FloatArray((rows + 1) * (cols + 1) * 2)
			for (r in 0..rows) for (c in 0..cols) {
				val i = (r * (cols + 1) + c) * 2
				out[i] = x0 + (x1 - x0) * c / cols
				out[i + 1] = y0 + (y1 - y0) * r / rows
			}
			return out
		}
		val paramId = ParameterId("ParamShift")
		val outer = Deformer.Warp(
			id = DeformerId("OuterWarp"),
			name = "Outer",
			parent = null,
			partId = null,
			rows = 2,
			columns = 2,
			isQuadTransform = true,
			geometryGrid = KeyformGrid(
				emptyList(),
				listOf(KeyformCell(intArrayOf(), WarpLatticeForm(rectLattice(2, 2, 100f, 80f, 500f, 580f)))),
			),
		)
		val innerBasePoints = rectLattice(8, 12, 0.192f, -0.003f, 0.793f, 0.940f)
		val inner = Deformer.Warp(
			id = DeformerId("InnerWarp"),
			name = "Inner",
			parent = outer.id,
			partId = null,
			rows = 8,
			columns = 12,
			isQuadTransform = true,
			geometryGrid = KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), WarpLatticeForm(innerBasePoints)))),
		)
		val siblingPoints = rectLattice(2, 2, 0.05f, 0.10f, 0.35f, 0.45f)
		val sibling = Deformer.Warp(
			id = DeformerId("SiblingWarp"),
			name = "Sibling",
			parent = outer.id,
			partId = null,
			rows = 2,
			columns = 2,
			isQuadTransform = true,
			geometryGrid = KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), WarpLatticeForm(siblingPoints)))),
		)
		val childMesh = Drawable(
			id = DrawableId("ChildArt"),
			name = "Child",
			parentDeformerId = inner.id,
			blendMode = BlendMode.Normal,
			maskedBy = emptyList(),
			mesh = DrawableMesh(
				positions = floatArrayOf(0.15f, 0.2f, 0.85f, 0.2f, 0.5f, 0.85f),
				uvs = floatArrayOf(0f, 0f, 1f, 0f, 0.5f, 1f),
				indices = intArrayOf(0, 1, 2),
			),
			geometryGrid = null,
		)
		val siblingMesh = Drawable(
			id = DrawableId("SiblingArt"),
			name = "SiblingArt",
			parentDeformerId = sibling.id,
			blendMode = BlendMode.Normal,
			maskedBy = emptyList(),
			mesh = DrawableMesh(
				positions = floatArrayOf(0.2f, 0.2f, 0.8f, 0.2f, 0.5f, 0.8f),
				uvs = floatArrayOf(0f, 0f, 1f, 0f, 0.5f, 1f),
				indices = intArrayOf(0, 1, 2),
			),
			geometryGrid = null,
		)
		val baseModel = PuppetModel(
			parameters = listOf(Parameter(paramId, "Shift", -1f, 1f, 0f)),
			parts = emptyList(),
			deformers = listOf(outer, inner, sibling),
			drawables = listOf(childMesh, siblingMesh),
			rootChildren = listOf(OrgChild.Drawable(childMesh.id), OrgChild.Drawable(siblingMesh.id)),
			rootPartId = null,
			canvasWidth = 600f,
			canvasHeight = 600f,
		).withDerivedRenderRoot()

		// Verify both Bezier authoring timelines: (A) persisted before binding, (B) persisted while bound at default.
		for (editBezierWhileBound in listOf(false, true)) {
			var model = baseModel
			val journal = mutableListOf<kotlinx.serialization.json.JsonObject>()
			fun overlay() = RigEditOverlay(authoringJournal = journal.toList())
			fun runCommands(vararg commands: kotlinx.serialization.json.JsonObject) {
				val (next, compiled) = RigAuthoringJournal.compile(model, JsonArray(commands.toList()))
				model = next
				journal += compiled
			}

			if (!editBezierWhileBound) {
				val divCmd = RigBezierJournal.prepare(model, overlay(), "divisions", buildJsonObject {
					put("target", "warp:InnerWarp"); put("rows", 8); put("columns", 8)
				})
				runCommands(divCmd)
				val handleCmd = RigBezierJournal.prepare(model, overlay(), "handle", buildJsonObject {
					put("target", "warp:InnerWarp"); put("row", 4); put("column", 4)
					put("direction", "right"); put("x", 0.55f); put("y", 0.42f); put("smooth", true)
				})
				runCommands(handleCmd)
			}

			// Bind both InnerWarp and SiblingWarp to ParamShift (-1, 0, +1) and deform at +1.
			runCommands(
				buildJsonObject {
					put("op", "seed"); put("target", "warp:InnerWarp")
					putJsonObject("key") { put("ParamShift", 0f) }
				},
				buildJsonObject {
					put("op", "deform"); put("target", "warp:InnerWarp")
					putJsonObject("key") { put("ParamShift", 1f) }
					putJsonArray("operations") {
						add(buildJsonObject {
							put("type", "translate")
							putJsonArray("delta") { add(JsonPrimitive(0.08f)); add(JsonPrimitive(-0.04f)) }
						})
					}
				},
				buildJsonObject {
					put("op", "seed"); put("target", "warp:SiblingWarp")
					putJsonObject("key") { put("ParamShift", 0f) }
				},
				buildJsonObject {
					put("op", "deform"); put("target", "warp:SiblingWarp")
					putJsonObject("key") { put("ParamShift", 1f) }
					putJsonArray("operations") {
						add(buildJsonObject {
							put("type", "translate")
							putJsonArray("delta") { add(JsonPrimitive(0.12f)); add(JsonPrimitive(0.03f)) }
						})
					}
				},
			)

			if (editBezierWhileBound) {
				val divCmd = RigBezierJournal.prepare(model, overlay(), "divisions", buildJsonObject {
					put("target", "warp:InnerWarp")
					putJsonObject("coordinate") { put("ParamShift", 0f) }
					put("rows", 8); put("columns", 8)
				})
				runCommands(divCmd)
				val handleCmd = RigBezierJournal.prepare(model, overlay(), "handle", buildJsonObject {
					put("target", "warp:InnerWarp")
					putJsonObject("coordinate") { put("ParamShift", 0f) }
					put("row", 4); put("column", 4)
					put("direction", "right"); put("x", 0.56f); put("y", 0.41f); put("smooth", true)
				})
				runCommands(handleCmd)
			}

			val evaluator = RigDeformationEvaluator()
			val beforeEvalDefault = evaluator.evaluate(model, mapOf(paramId to 0f))
			val beforeChildWorld = assertNotNull(beforeEvalDefault.worldPositions[childMesh.id])
			val beforeSiblingMoved = assertNotNull(evaluator.evaluate(model, mapOf(paramId to 1f)).worldPositions[siblingMesh.id])
			val beforeControls = RigBezierJournal.read(model, overlay(), "InnerWarp", mapOf("ParamShift" to 0f))
			assertTrue(beforeControls.persisted, "before unbind controls should be persisted (whileBound=$editBezierWhileBound)")
			val beforePoints = RigGeometryTools.geometry(model, "warp", "InnerWarp", mapOf("ParamShift" to 0f)).points

			// Unbind ParamShift from InnerWarp (the exact command sent by UI Unbind & MCP keyform_apply op=delete).
			runCommands(buildJsonObject {
				put("op", "delete"); put("target", "warp:InnerWarp"); put("parameter", "ParamShift")
			})

			val unboundInner = model.deformers.single { it.id == inner.id } as Deformer.Warp
			val unboundGrid = assertNotNull(unboundInner.geometryGrid, "unbound warp must keep a 0-axis geometry grid")
			assertTrue(unboundGrid.axes.isEmpty())
			assertEquals(1, unboundGrid.cells.size)
			assertContentEquals(beforePoints, unboundGrid.cells.single().form.controlPoints)

			val afterEvalDefault = evaluator.evaluate(model, mapOf(paramId to 0f))
			val afterChildWorld = assertNotNull(afterEvalDefault.worldPositions[childMesh.id], "child ArtMesh disappeared after unbind")
			assertContentEquals(beforeChildWorld, afterChildWorld)

			// Parameter still exists and drives SiblingWarp identically; InnerWarp stays fixed at default across slider poses.
			assertTrue(model.parameters.any { it.id == paramId })
			val afterEvalMoved = evaluator.evaluate(model, mapOf(paramId to 1f))
			assertContentEquals(beforeChildWorld, assertNotNull(afterEvalMoved.worldPositions[childMesh.id]))
			assertContentEquals(beforeSiblingMoved, assertNotNull(afterEvalMoved.worldPositions[siblingMesh.id]))

			// Persisted Bezier controls and 8x8 divisions survive unbinding intact.
			val afterControls = RigBezierJournal.read(model, overlay(), "InnerWarp", emptyMap())
			assertTrue(afterControls.persisted, "Bezier controls must stay persisted after unbinding (whileBound=$editBezierWhileBound)")
			assertEquals(8, afterControls.state.bezierRows)
			assertEquals(8, afterControls.state.bezierCols)
			assertEquals(beforeControls.state.anchors, afterControls.state.anchors)
			assertEquals(beforeControls.state.handles, afterControls.state.handles)

			// Export/IR compilation and IR evaluation agree with the editor evaluator.
			val compiledIr = RigIrMapper.toIr(model)
			val irWorld = assertNotNull(IrDeformationEvaluator.evaluate(compiledIr, mapOf("ParamShift" to 0f)).worldPositions[childMesh.id.raw])
			for (i in beforeChildWorld.indices) {
				assertEquals(beforeChildWorld[i], irWorld[i], 1e-4f)
			}

			// The unbound Warp remains editable via Bezier controls and can be rebound from its preserved default shape.
			val movedAnchor = RigBezierJournal.prepare(model, overlay(), "anchor", buildJsonObject {
				put("target", "warp:InnerWarp"); put("row", 0); put("column", 0)
				put("x", 0.21f); put("y", 0.02f)
			})
			runCommands(movedAnchor)
			val editedControls = RigBezierJournal.read(model, overlay(), "InnerWarp", emptyMap())
			assertTrue(editedControls.persisted)
			assertEquals(0.21f, editedControls.state.anchors.getValue(0 to 0).x, 1e-5f)

			val editedPoints = RigGeometryTools.geometry(model, "warp", "InnerWarp", emptyMap()).points
			runCommands(buildJsonObject {
				put("op", "seed"); put("target", "warp:InnerWarp")
				putJsonObject("key") { put("ParamShift", 0f) }
			})
			val rebound = model.deformers.single { it.id == inner.id } as Deformer.Warp
			assertEquals(listOf(paramId), rebound.geometryGrid!!.axes.map { it.parameterId })
			assertContentEquals(editedPoints, RigGeometryTools.geometry(model, "warp", "InnerWarp", mapOf("ParamShift" to 1f)).points)
		}
	}

	@Test
	fun unbindingLastParameterHandlesRotationChannelsNonZeroMeshAndKeyDeletion() {
		val p = ParameterId("ParamA")
		val rot = Deformer.Rotation(
			id = DeformerId("RotA"),
			name = "RotA",
			parent = null,
			partId = null,
			baseAngle = 10f,
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(p, floatArrayOf(-1f, 0f, 1f))),
				listOf(
					KeyformCell(intArrayOf(0), RotationPivotForm(120f, 140f, -25f, 1f)),
					KeyformCell(intArrayOf(1), RotationPivotForm(120f, 140f, 5f, 1.2f)),
					KeyformCell(intArrayOf(2), RotationPivotForm(120f, 140f, 30f, 1f)),
				),
			),
			channelGrids = ChannelGrids(
				mapOf(
					FormChannel.OPACITY to KeyformGrid(
						listOf(KeyformAxis(p, floatArrayOf(-1f, 0f, 1f))),
						listOf(
							KeyformCell(intArrayOf(0), ChannelValue.Scalar(0.1f)),
							KeyformCell(intArrayOf(1), ChannelValue.Scalar(0.65f)),
							KeyformCell(intArrayOf(2), ChannelValue.Scalar(1f)),
						),
					),
					FormChannel.MULTIPLY_COLOR to KeyformGrid(
						listOf(KeyformAxis(p, floatArrayOf(-1f, 0f, 1f))),
						listOf(
							KeyformCell(intArrayOf(0), ChannelValue.Color(ColorRgb(0.2f, 0.2f, 0.2f))),
							KeyformCell(intArrayOf(1), ChannelValue.Color(ColorRgb(0.5f, 0.7f, 0.9f))),
							KeyformCell(intArrayOf(2), ChannelValue.Color(ColorRgb(1f, 1f, 1f))),
						),
					),
				),
			),
		)
		val twoKeyWarp = Deformer.Warp(
			id = DeformerId("TwoKeyWarp"),
			name = "TwoKeyWarp",
			parent = null,
			partId = null,
			rows = 1,
			columns = 1,
			isQuadTransform = true,
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(p, floatArrayOf(-1f, 1f))),
				listOf(
					KeyformCell(intArrayOf(0), WarpLatticeForm(floatArrayOf(0f, 0f, 100f, 0f, 0f, 100f, 100f, 100f))),
					KeyformCell(intArrayOf(1), WarpLatticeForm(floatArrayOf(20f, 40f, 120f, 40f, 20f, 140f, 120f, 140f))),
				),
			),
		)
		val rotChild = Drawable(
			id = DrawableId("RotChild"),
			name = "RotChild",
			parentDeformerId = rot.id,
			blendMode = BlendMode.Normal,
			maskedBy = emptyList(),
			mesh = DrawableMesh(floatArrayOf(0f, 0f, 20f, 0f, 10f, 20f), floatArrayOf(0f, 0f, 1f, 0f, 0.5f, 1f), intArrayOf(0, 1, 2)),
			geometryGrid = null,
		)
		val nonZeroMesh = Drawable(
			id = DrawableId("NonZeroMesh"),
			name = "NonZeroMesh",
			parentDeformerId = null,
			blendMode = BlendMode.Normal,
			maskedBy = emptyList(),
			mesh = DrawableMesh(floatArrayOf(0f, 0f, 10f, 0f, 5f, 10f), floatArrayOf(0f, 0f, 1f, 0f, 0.5f, 1f), intArrayOf(0, 1, 2)),
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(p, floatArrayOf(-1f, 0f, 1f))),
				listOf(
					KeyformCell(intArrayOf(0), MeshDeltaForm(floatArrayOf(-5f, 0f, 0f, 0f, 0f, 0f))),
					KeyformCell(intArrayOf(1), MeshDeltaForm(floatArrayOf(3f, -4f, 0f, 0f, 0f, 0f))),
					KeyformCell(intArrayOf(2), MeshDeltaForm(floatArrayOf(8f, 0f, 0f, 0f, 0f, 0f))),
				),
			),
		)
		val zeroMesh = Drawable(
			id = DrawableId("ZeroMesh"),
			name = "ZeroMesh",
			parentDeformerId = null,
			blendMode = BlendMode.Normal,
			maskedBy = emptyList(),
			mesh = DrawableMesh(floatArrayOf(0f, 0f, 10f, 0f, 5f, 10f), floatArrayOf(0f, 0f, 1f, 0f, 0.5f, 1f), intArrayOf(0, 1, 2)),
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(p, floatArrayOf(-1f, 0f, 1f))),
				listOf(
					KeyformCell(intArrayOf(0), MeshDeltaForm(floatArrayOf(-5f, 0f, 0f, 0f, 0f, 0f))),
					KeyformCell(intArrayOf(1), MeshDeltaForm(FloatArray(6))),
					KeyformCell(intArrayOf(2), MeshDeltaForm(floatArrayOf(8f, 0f, 0f, 0f, 0f, 0f))),
				),
			),
		)
		val model = PuppetModel(
			parameters = listOf(Parameter(p, "A", -1f, 1f, 0f)),
			parts = emptyList(),
			deformers = listOf(rot, twoKeyWarp),
			drawables = listOf(rotChild, nonZeroMesh, zeroMesh),
			rootChildren = listOf(OrgChild.Drawable(rotChild.id), OrgChild.Drawable(nonZeroMesh.id), OrgChild.Drawable(zeroMesh.id)),
			rootPartId = null,
			canvasWidth = 300f,
			canvasHeight = 300f,
		).withDerivedRenderRoot()
		val eval = RigDeformationEvaluator()
		val beforeDefault = eval.evaluate(model, mapOf(p to 0f))

		// 1. Unbind sole parameter from Rotation (geometry + BOTH channels collapse at default 0 and lift to statics).
		val (afterRotUnbind, _) = RigAuthoringJournal.compile(model, buildJsonArray {
			add(buildJsonObject { put("op", "delete"); put("target", "rotation:RotA"); put("parameter", "ParamA") })
		})
		val unboundRot = afterRotUnbind.deformers.single { it.id == rot.id } as Deformer.Rotation
		val unboundRotGrid = assertNotNull(unboundRot.geometryGrid)
		assertTrue(unboundRotGrid.axes.isEmpty())
		val unboundPivot = unboundRotGrid.cells.single().form
		assertEquals(120f, unboundPivot.originX, 1e-5f)
		assertEquals(140f, unboundPivot.originY, 1e-5f)
		assertEquals(5f, unboundPivot.angle, 1e-5f)
		assertEquals(1.2f, unboundPivot.scale, 1e-5f)
		assertTrue(unboundRot.channelGrids.gridsByChannel.isEmpty(), "both bound channels must unbind cleanly")
		assertEquals(0.65f, unboundRot.opacity, 1e-5f)
		assertEquals(ColorRgb(0.5f, 0.7f, 0.9f), unboundRot.multiplyColor)
		assertContentEquals(
			assertNotNull(beforeDefault.worldPositions[rotChild.id]),
			assertNotNull(eval.evaluate(afterRotUnbind, emptyMap()).worldPositions[rotChild.id]),
		)

		// 2. Unbinding a 2-key [-1, +1] Warp at default 0 interpolates the exact midpoint shape.
		val (afterTwoKeyUnbind, _) = RigAuthoringJournal.compile(model, buildJsonArray {
			add(buildJsonObject { put("op", "delete"); put("target", "warp:TwoKeyWarp"); put("parameter", "ParamA") })
		})
		val midWarp = afterTwoKeyUnbind.deformers.single { it.id == twoKeyWarp.id } as Deformer.Warp
		val midWarpGrid = assertNotNull(midWarp.geometryGrid)
		assertTrue(midWarpGrid.axes.isEmpty())
		assertContentEquals(
			floatArrayOf(10f, 20f, 110f, 20f, 10f, 120f, 110f, 120f),
			midWarpGrid.cells.single().form.controlPoints,
		)

		// 3. Deleting 1 of 2 keys via op=delete with value collapses to the surviving key's 0-axis form.
		val (afterKeyDelete, _) = RigAuthoringJournal.compile(model, buildJsonArray {
			add(buildJsonObject { put("op", "delete"); put("target", "warp:TwoKeyWarp"); put("parameter", "ParamA"); put("value", 1f) })
		})
		val survivedWarp = afterKeyDelete.deformers.single { it.id == twoKeyWarp.id } as Deformer.Warp
		val survivedWarpGrid = assertNotNull(survivedWarp.geometryGrid)
		assertTrue(survivedWarpGrid.axes.isEmpty())
		assertContentEquals(
			floatArrayOf(0f, 0f, 100f, 0f, 0f, 100f, 100f, 100f),
			survivedWarpGrid.cells.single().form.controlPoints,
		)

		// 4. Global parameter_keys delete reducing [-1, +1] to 1 key keeps Warp as a 0-axis constant grid.
		val afterParamKeyDelete = ParameterKeyEdits.apply(
			model.copy(deformers = listOf(twoKeyWarp), drawables = emptyList(), rootChildren = emptyList()).withDerivedRenderRoot(),
			buildJsonObject {
				put("op", "parameter_keys"); put("parameter", "ParamA"); put("action", "delete")
				putJsonArray("values") { add(JsonPrimitive(1f)) }
			},
		)
		val retargetedWarp = afterParamKeyDelete.deformers.single() as Deformer.Warp
		val retargetedWarpGrid = assertNotNull(retargetedWarp.geometryGrid)
		assertTrue(retargetedWarpGrid.axes.isEmpty())

		// 5. Deleting the parameter itself keeps Rotation, Warp, and non-zero Drawable intact; zero Drawable becomes null.
		val afterParamDelete = model.withParameterDeleted(p)
		val afterParamDeleteEval = eval.evaluate(afterParamDelete, emptyMap())
		assertContentEquals(
			assertNotNull(beforeDefault.worldPositions[rotChild.id]),
			assertNotNull(afterParamDeleteEval.worldPositions[rotChild.id]),
		)
		assertContentEquals(
			assertNotNull(beforeDefault.worldPositions[nonZeroMesh.id]),
			assertNotNull(afterParamDeleteEval.worldPositions[nonZeroMesh.id]),
		)
		assertNotNull(afterParamDelete.drawables.single { it.id == nonZeroMesh.id }.geometryGrid)
		assertNull(afterParamDelete.drawables.single { it.id == zeroMesh.id }.geometryGrid)
		assertTrue(abs((afterParamDelete.deformers.single { it.id == rot.id } as Deformer.Rotation).opacity - 0.65f) < 1e-5f)

		// 6. Deleting an unrelated parameter must not mutate an unrelated Drawable's existing 0-axis grid.
		val preExistingZeroGrid = KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), MeshDeltaForm(FloatArray(6)))))
		val unrelatedMesh = zeroMesh.copy(id = DrawableId("UnrelatedZero"), geometryGrid = preExistingZeroGrid)
		val withUnrelated = model.copy(
			drawables = model.drawables + unrelatedMesh,
			rootChildren = model.rootChildren + OrgChild.Drawable(unrelatedMesh.id),
		).withDerivedRenderRoot()
		val deletedUnrelated = withUnrelated.withParameterDeleted(p)
		assertTrue(deletedUnrelated.drawables.single { it.id == unrelatedMesh.id }.geometryGrid === preExistingZeroGrid)
	}
}
