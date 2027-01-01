/**
 * Verifies parameter panel UI contracts including key marks, repeating track wrapping, and middle-click selection.
 */
package io.github.psd2live.ui

import io.github.psd2live.document.ParameterKind
import io.github.psd2live.rig.model.*
import io.github.psd2live.ui.components.SliderKeyMark
import io.github.psd2live.ui.components.SliderKeyShape
import io.github.psd2live.ui.views.DirectRingSkiaResources
import io.github.psd2live.ui.views.PreparedTrackAxisMark
import io.github.psd2live.ui.views.adaptiveParameterStepPresets
import io.github.psd2live.ui.views.mapParameterTrackPosition
import io.github.psd2live.ui.views.parameterRingAngle
import io.github.psd2live.ui.views.parameterRingKeysMatch
import io.github.psd2live.ui.views.parameterRingValueFromOffset
import io.github.psd2live.ui.views.parseParameterStepInput
import io.github.psd2live.ui.views.wrapParameterInputValue
import org.jetbrains.skia.Surface
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ParameterPanelUiContractTest {

	private fun sampleMesh() = DrawableMesh(
		floatArrayOf(0f, 0f, 10f, 0f, 0f, 10f),
		floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f),
		intArrayOf(0, 1, 2),
	)

	@Test
	fun normalNineAxisParameterWithDeferredShapesStillUsesCircularGridMarks() {
		val angleX = ParameterId("ParamAngleX")
		val angleY = ParameterId("ParamAngleY")
		val blendParam = ParameterId("ParamCheekPuff")
		val mesh = Drawable(
			id = DrawableId("MeshFace"),
			name = "Face",
			parentDeformerId = null,
			blendMode = BlendMode.Normal,
			maskedBy = emptyList(),
			mesh = sampleMesh(),
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(angleX, floatArrayOf(-30f, 30f))),
				listOf(
					KeyformCell(intArrayOf(0), MeshDeltaForm(FloatArray(6))),
					KeyformCell(intArrayOf(1), MeshDeltaForm(FloatArray(6))),
				),
			),
			// Deferred mid-stack additive RigIR shape on NORMAL ParamAngleX/ParamAngleY (e.g. DepthTurnAlgorithm)
			// alongside a true BLEND_SHAPE parameter binding.
			blendShapes = listOf(
				BlendShapeBinding(angleX, floatArrayOf(-30f, 0f, 30f), 1, listOf(null, null, null)),
				BlendShapeBinding(angleY, floatArrayOf(-30f, 0f, 30f), 1, listOf(null, null, null)),
				BlendShapeBinding(blendParam, floatArrayOf(0f, 1f), 0, listOf(null, MeshForm(FloatArray(6)))),
			),
		)
		val model = PuppetModel(
			canvasWidth = 100f,
			canvasHeight = 100f,
			parameters = listOf(
				Parameter(angleX, "Angle X", -30f, 30f, 0f, ParameterKind.NORMAL),
				Parameter(angleY, "Angle Y", -30f, 30f, 0f, ParameterKind.NORMAL),
				Parameter(blendParam, "Cheek Puff", 0f, 1f, 0f, ParameterKind.BLEND_SHAPE, keys = listOf(0f, 1f)),
			),
			parts = emptyList(),
			deformers = emptyList(),
			drawables = listOf(mesh),
			rootChildren = emptyList(),
			rootPartId = null,
		)

		val marks = model.parameterKeyMarks()
		assertEquals(listOf(-30f, 0f, 30f), marks.getValue(angleX).gridKeys)
		assertTrue(marks.getValue(angleX).blendKeys.isEmpty(), "NORMAL 9-axis parameter must not show blend-shape square marks")
		assertEquals(listOf(-30f, 0f, 30f), marks.getValue(angleY).gridKeys)
		assertTrue(marks.getValue(angleY).blendKeys.isEmpty(), "NORMAL 9-axis parameter must not show blend-shape square marks")
		assertTrue(marks.getValue(blendParam).gridKeys.isEmpty())
		assertEquals(listOf(0f, 1f), marks.getValue(blendParam).blendKeys)
	}

	@Test
	fun repeatingTrackWrapsPastEndpointsWhileNormalTrackClamps() {
		// Drag 30% past right end -> 30% from left end
		assertEquals(108f, mapParameterTrackPosition(1.30f, 0f, 360f, repeat = true), 1e-3f)
		// Drag 30% past left end -> 70% from left end
		assertEquals(252f, mapParameterTrackPosition(-0.30f, 0f, 360f, repeat = true), 1e-3f)
		// Multi-turn drag
		assertEquals(90f, mapParameterTrackPosition(2.25f, 0f, 360f, repeat = true), 1e-3f)
		assertEquals(270f, mapParameterTrackPosition(-1.25f, 0f, 360f, repeat = true), 1e-3f)
		// Exact endpoints preserved
		assertEquals(0f, mapParameterTrackPosition(0f, 0f, 360f, repeat = true), 1e-4f)
		assertEquals(360f, mapParameterTrackPosition(1f, 0f, 360f, repeat = true), 1e-4f)
		// Non-repeating clamps
		assertEquals(360f, mapParameterTrackPosition(1.30f, 0f, 360f, repeat = false), 1e-4f)
		assertEquals(0f, mapParameterTrackPosition(-0.30f, 0f, 360f, repeat = false), 1e-4f)

		// Typed numeric wrap vs clamp
		assertEquals(90f, wrapParameterInputValue(450f, 0f, 360f, repeat = true), 1e-3f)
		assertEquals(330f, wrapParameterInputValue(-30f, 0f, 360f, repeat = true), 1e-3f)
		assertEquals(360f, wrapParameterInputValue(450f, 0f, 360f, repeat = false), 1e-4f)
	}

	@Test
	fun middleClickSelectsBoundObjectsAndCyclesAcrossDeformersAndMeshes() {
		val pHead = ParameterId("ParamAngleX")
		val pEye = ParameterId("ParamEyeLOpen")
		val pUnused = ParameterId("ParamUnused")
		val warpA = Deformer.Warp(
			id = DeformerId("DeformHead"),
			name = "Head",
			parent = null,
			partId = null,
			rows = 2,
			columns = 2,
			isQuadTransform = false,
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(pHead, floatArrayOf(-30f, 0f, 30f))),
				listOf(
					KeyformCell(intArrayOf(0), WarpLatticeForm(FloatArray(18))),
					KeyformCell(intArrayOf(1), WarpLatticeForm(FloatArray(18))),
					KeyformCell(intArrayOf(2), WarpLatticeForm(FloatArray(18))),
				),
			),
		)
		val rotB = Deformer.Rotation(
			id = DeformerId("DeformNeck"),
			name = "Neck",
			parent = null,
			partId = null,
			baseAngle = 0f,
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(pHead, floatArrayOf(-30f, 30f))),
				listOf(
					KeyformCell(intArrayOf(0), RotationPivotForm(0f, 0f, -5f, 1f)),
					KeyformCell(intArrayOf(1), RotationPivotForm(0f, 0f, 5f, 1f)),
				),
			),
		)
		val mesh1 = Drawable(
			id = DrawableId("MeshEyeL"),
			name = "Eye L",
			parentDeformerId = null,
			blendMode = BlendMode.Normal,
			maskedBy = emptyList(),
			mesh = sampleMesh(),
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(pEye, floatArrayOf(0f, 1f))),
				listOf(
					KeyformCell(intArrayOf(0), MeshDeltaForm(FloatArray(6))),
					KeyformCell(intArrayOf(1), MeshDeltaForm(FloatArray(6))),
				),
			),
			blendShapes = listOf(BlendShapeBinding(pHead, floatArrayOf(-30f, 0f, 30f), 1, listOf(null, null, null))),
		)
		val mesh2 = Drawable(
			id = DrawableId("MeshLashL"),
			name = "Lash L",
			parentDeformerId = null,
			blendMode = BlendMode.Normal,
			maskedBy = emptyList(),
			mesh = sampleMesh(),
			geometryGrid = KeyformGrid(
				listOf(KeyformAxis(pEye, floatArrayOf(0f, 1f))),
				listOf(
					KeyformCell(intArrayOf(0), MeshDeltaForm(FloatArray(6))),
					KeyformCell(intArrayOf(1), MeshDeltaForm(FloatArray(6))),
				),
			),
		)
		val model = PuppetModel(
			canvasWidth = 100f,
			canvasHeight = 100f,
			parameters = listOf(
				Parameter(pHead, "Angle X", -30f, 30f, 0f),
				Parameter(pEye, "Eye L Open", 0f, 1f, 1f),
				Parameter(pUnused, "Unused", -1f, 1f, 0f),
			),
			parts = emptyList(),
			deformers = listOf(warpA, rotB),
			drawables = listOf(mesh1, mesh2),
			rootChildren = emptyList(),
			rootPartId = null,
		)

		// Meshes-only parameter selects all bound meshes at once.
		val eyeBound = model.componentsForParameter(pEye)
		assertEquals(
			ParameterMiddleClickTarget.Drawables(listOf("MeshEyeL", "MeshLashL")),
			resolveParameterMiddleClickTarget(eyeBound, null, emptySet()),
		)

		// Deformers + meshes cycle: DeformHead -> DeformNeck -> [MeshEyeL] -> DeformHead.
		val headBound = model.componentsForParameter(pHead)
		assertEquals(
			ParameterMiddleClickTarget.Deformer("DeformHead"),
			resolveParameterMiddleClickTarget(headBound, null, emptySet()),
		)
		assertEquals(
			ParameterMiddleClickTarget.Deformer("DeformNeck"),
			resolveParameterMiddleClickTarget(headBound, "DeformHead", emptySet()),
		)
		assertEquals(
			ParameterMiddleClickTarget.Drawables(listOf("MeshEyeL")),
			resolveParameterMiddleClickTarget(headBound, "DeformNeck", emptySet()),
		)
		assertEquals(
			ParameterMiddleClickTarget.Deformer("DeformHead"),
			resolveParameterMiddleClickTarget(headBound, null, setOf("MeshEyeL")),
		)

		// Unbound parameter returns null.
		assertNull(resolveParameterMiddleClickTarget(model.componentsForParameter(pUnused), null, emptySet()))
	}

	@Test
	fun circularRingMapsAnglesClockwiseFromTopAndRendersCleanly() {
		// 12 o'clock = min, clockwise: 3 o'clock = 25%, 6 o'clock = 50%, 9 o'clock = 75%
		assertEquals(-Math.PI / 2.0, parameterRingAngle(0f, 0f, 360f), 1e-6)
		assertEquals(0.0, parameterRingAngle(90f, 0f, 360f), 1e-6)
		assertEquals(Math.PI / 2.0, parameterRingAngle(180f, 0f, 360f), 1e-6)
		assertEquals(Math.PI, parameterRingAngle(270f, 0f, 360f), 1e-6)
		// Seam: max wraps back to 12 o'clock
		assertEquals(-Math.PI / 2.0, parameterRingAngle(360f, 0f, 360f), 1e-6)

		assertEquals(0f, parameterRingValueFromOffset(0f, -10f, 0f, 360f), 1e-3f)
		assertEquals(90f, parameterRingValueFromOffset(10f, 0f, 0f, 360f), 1e-3f)
		assertEquals(180f, parameterRingValueFromOffset(0f, 10f, 0f, 360f), 1e-3f)
		assertEquals(270f, parameterRingValueFromOffset(-10f, 0f, 0f, 360f), 1e-3f)
		// Negative range (-180..180): 12 o'clock = -180, 6 o'clock = 0
		assertEquals(-180f, parameterRingValueFromOffset(0f, -10f, -180f, 180f), 1e-3f)
		assertEquals(0f, parameterRingValueFromOffset(0f, 10f, -180f, 180f), 1e-3f)
		// Continuous crossing just left vs right of 12 o'clock
		assertTrue(parameterRingValueFromOffset(-0.1f, -10f, 0f, 360f) > 358f)
		assertTrue(parameterRingValueFromOffset(0.1f, -10f, 0f, 360f) < 2f)

		// Seam key equivalence
		assertTrue(parameterRingKeysMatch(0f, 360f, 360f))
		assertFalse(parameterRingKeysMatch(0f, 180f, 360f))

		// Direct Skia ring rendering smoke test for both Circle and Square blend-shape thumbs
		val surface = Surface.makeRasterN32Premul(180, 96)
		val ringResources = DirectRingSkiaResources()
		try {
			val marks = listOf(
				SliderKeyMark(0f, SliderKeyShape.Circle),
				SliderKeyMark(180f, SliderKeyShape.Circle),
			)
			val markVals = floatArrayOf(0f, 180f)
			val markHi = booleanArrayOf(true, false)
			val prepared = PreparedTrackAxisMark.build(marks, markHi, 0f)
			for (shape in listOf(SliderKeyShape.Circle, SliderKeyShape.Square)) {
				ringResources.drawRing(
					canvas = surface.canvas,
					width = 180f,
					height = 96f,
					density = 1.5f,
					fontScale = 1f,
					valueStart = 0f,
					valueEnd = 360f,
					span = 360f,
					currentValue = 90f,
					enabled = true,
					thumbShape = shape,
					marks = marks,
					markValues = markVals,
					markHighlighted = markHi,
					preparedMarks = prepared,
					hoverKey = 0f,
					keyRadiusDpValue = 2.8f,
					thumbRadiusDpValue = 5.2f,
					fillBg = true,
					holeBgArgb = 0xFF2B2D30.toInt(),
					applyAlphaLayer = true,
					drawAlpha = 1f,
					trackColorArgb = 0x88868A91.toInt(),
					keyStrokeArgb = 0xD9868A91.toInt(),
					panelBgArgb = 0xFF2B2D30.toInt(),
					accentArgb = 0xFF4B7EE8.toInt(),
					accentHaloArgb = 0x384B7EE8,
					relatedKeyArgb = 0xFF4CD99B.toInt(),
					relatedHaloArgb = 0x424CD99B,
					repeatThumbArgb = 0xFFA864F2.toInt(),
					textMutedArgb = 0xFF868A91.toInt(),
					disabledArgb = 0xFF5A5D63.toInt(),
				)
			}
		} finally {
			ringResources.close()
			surface.close()
		}
	}

	@Test
	fun everyBuiltInThemeDefinesDistinctParameterSemanticColors() {
		for (theme in io.github.psd2live.ui.theme.ThemeCatalog.builtIns) {
			val c = theme.colors
			val distinct = setOf(c.paramRelatedKey, c.paramThumb, c.paramRepeatThumb)
			assertEquals(
				3,
				distinct.size,
				"Theme '${theme.id}' must define 3 distinct parameter colors (relatedKey, thumb, repeatThumb)",
			)
		}
	}

	@Test
	fun adaptiveParameterStepPresetsMatchRangeScale() {
		// [-1, 1] unit symmetric range -> 0.1, 1/8, 1/4, 1/2, 1
		val unitSym = adaptiveParameterStepPresets(-1f, 1f)
		assertEquals(listOf("0.1", "1/8", "1/4", "1/2", "1"), unitSym.map { it.label })
		assertEquals(listOf(0.1f, 0.125f, 0.25f, 0.5f, 1f), unitSym.map { it.value })

		// [0, 1] unit range -> 0.1, 1/8, 1/4, 1/2
		val unit01 = adaptiveParameterStepPresets(0f, 1f)
		assertEquals(listOf("0.1", "1/8", "1/4", "1/2"), unit01.map { it.label })
		assertEquals(listOf(0.1f, 0.125f, 0.25f, 0.5f), unit01.map { it.value })

		// [-30, 30] angle range -> 1, 5, 15, 30
		val angle30 = adaptiveParameterStepPresets(-30f, 30f)
		assertEquals(listOf("1", "5", "15", "30"), angle30.map { it.label })

		// [-10, 10] body angle range -> 1, 2, 5, 10
		val body10 = adaptiveParameterStepPresets(-10f, 10f)
		assertEquals(listOf("1", "2", "5", "10"), body10.map { it.label })

		// [0, 360] & [-180, 180] full-turn ranges -> 15, 30, 45, 90
		assertEquals(listOf("15", "30", "45", "90"), adaptiveParameterStepPresets(0f, 360f).map { it.label })
		assertEquals(listOf("15", "30", "45", "90"), adaptiveParameterStepPresets(-180f, 180f).map { it.label })

		// [0, 100] percentage range -> 5, 10, 25, 50
		assertEquals(listOf("5", "10", "25", "50"), adaptiveParameterStepPresets(0f, 100f).map { it.label })

		// Invariant across diverse custom ranges: strictly positive, sorted, <= span / 2
		for ((lo, hi) in listOf(-5f to 5f, 0f to 5f, 0f to 3f, 0f to 0.5f, 0f to 1.2f, -100f to 100f, 0f to 7f)) {
			val presets = adaptiveParameterStepPresets(lo, hi)
			assertTrue(presets.isNotEmpty() && presets.size <= 4, "Range [$lo, $hi] should yield 1..4 presets")
			val span = hi - lo
			for (i in presets.indices) {
				assertTrue(presets[i].value > 0f && presets[i].value <= span * 0.5f + 1e-4f)
				if (i > 0) assertTrue(presets[i].value > presets[i - 1].value)
			}
		}

		// Custom step parser supports both decimals and simple fractions
		assertEquals(0.125f, parseParameterStepInput("1/8")!!, 1e-6f)
		assertEquals(0.25f, parseParameterStepInput(" 1 / 4 ")!!, 1e-6f)
		assertEquals(0.5f, parseParameterStepInput("0.5")!!, 1e-6f)
		assertNull(parseParameterStepInput("1/0"))
		assertNull(parseParameterStepInput("-0.5"))
		assertNull(parseParameterStepInput(""))
	}
}
