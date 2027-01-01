/**
 * Verifies bit-for-bit parity between legacy array-based and map-based preview animation clock
 * sampling, as well as modifier-model dispatch and repeat-parameter wrapping.
 */
package io.github.psd2live.core

import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.project.SyntheticProject
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterFloatMap
import io.github.psd2live.rig.model.ParameterId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PreviewAnimationClockArrayParityTest {
	@TempDir lateinit var temp: Path

	@Test
	fun legacyArraySamplingMatchesMapPathBitForBit() {
		val project = SyntheticProject(temp, 1, 16, 1)
		val source = project.tree.head().snapshot.source
		val pipeline = PSD2LivePipeline()
		val legacyIdleOn = pipeline.buildPreview(
			source,
			PipelineConfig(atlasSize = 64, meshSpacing = 8, rigEdits = RigEditOverlay.Empty),
		)
		val legacyIdleOff = pipeline.buildPreview(
			source,
			PipelineConfig(
				atlasSize = 64,
				meshSpacing = 8,
				motionIdle = false,
				motionBlink = false,
				rigEdits = RigEditOverlay.Empty,
			),
		)

		for (model in listOf(legacyIdleOn, legacyIdleOff)) {
			val params = model.rig.puppet.parameters
			val paramById = params.associateBy { it.id }
			val basePose = HashMap<ParameterId, Float>(params.size * 2)
			val basePoseArr = FloatArray(params.size)
			for (i in params.indices) {
				val p = params[i]
				val custom = if (i % 2 == 0) p.default else (p.min + (p.max - p.min) * 0.37f)
				basePose[p.id] = custom
				basePoseArr[i] = custom
			}

			val timestamps = doubleArrayOf(0.0, 1.8, 4.3, 7.25)
			for (t in timestamps) {
				val clock = PreviewAnimationClock(elapsed = t, followX = 0.25f, followY = -0.15f, bodyX = 0.12f, bodyY = -0.08f)
				val smoothClock = PreviewAnimationClock(elapsed = t, followX = 0.4f, followY = -0.2f, bodyX = 0.2f, bodyY = -0.1f)
				for (tracking in booleanArrayOf(false, true)) {
					for (smooth in listOf<PreviewAnimationClock?>(null, smoothClock)) {
						val expected = HashMap<ParameterId, Float>(basePose)
						expected.putAll(clock.sample(model, animate = true, tracking = false, motion = emptyMap()))
						applyPointerPreviewPoseInPlace(
							pose = expected,
							x = 0.35f,
							y = -0.45f,
							parameters = params,
							paramById = paramById,
							tracking = tracking,
							locked = emptySet(),
							smooth = smooth,
						)

						val actual = clock.sampleArray(
							model = model,
							basePoseValues = basePoseArr,
							animate = true,
							tracking = tracking,
							pointerX = 0.35f,
							pointerY = -0.45f,
							smooth = smooth,
						)
						assertNotNull(actual)
						assertEquals(params.size, actual.size)
						for (p in params) {
							assertEquals(
								expected.getValue(p.id),
								actual.getFloatOrNaN(p.id),
								"Mismatch for ${p.id.raw} at t=$t tracking=$tracking smooth=${smooth != null}",
							)
						}
					}
				}
			}
		}
	}

	@Test
	fun sampleArrayDispatchesModifierModelsAndWrapsRepeatParameters() {
		val project = SyntheticProject(temp, 1, 16, 1)
		val source = project.tree.head().snapshot.source
		val pipeline = PSD2LivePipeline()
		val modifierModel = pipeline.buildPreview(
			source,
			PipelineConfig(
				atlasSize = 64,
				meshSpacing = 8,
				rigEdits = RigEditOverlay.Empty.copy(modifierStack = RigModifierStack().toJson()),
			),
		)
		val clock = PreviewAnimationClock(elapsed = 1.5, followX = 0.2f, followY = 0.1f)
		val emptyBase = FloatArray(modifierModel.rig.puppet.parameters.size) { modifierModel.rig.puppet.parameters[it].default }
		assertNull(clock.sampleLegacyArray(modifierModel, emptyBase, true, false, 0f, 0f, null))
		val routed = clock.sampleArray(modifierModel, emptyBase, true, false, 0f, 0f, null)
		assertTrue(routed is ParameterFloatMap)

		val repeatParam = Parameter(ParameterId("ParamSpin"), "Spin", min = -180f, max = 180f, default = 0f, repeat = true)
		val clampParam = Parameter(ParameterId("ParamClamp"), "Clamp", min = -1f, max = 1f, default = 0f, repeat = false)
		val params = listOf(repeatParam, clampParam)
		val indexByRaw = mapOf("ParamSpin" to 0, "ParamClamp" to 1)
		val arr = floatArrayOf(270f, 2.5f)
		applyPointerPreviewPoseArray(arr, 0f, 0f, params, indexByRaw, tracking = false)

		val map = linkedMapOf(repeatParam.id to 270f, clampParam.id to 2.5f)
		boundPreviewPoseInPlace(map, params)
		assertEquals(map.getValue(repeatParam.id), arr[0])
		assertEquals(map.getValue(clampParam.id), arr[1])
	}
}
