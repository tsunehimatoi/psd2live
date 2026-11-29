package io.github.psd2live.ui.views

import io.github.psd2live.application.WorkspaceDocumentEdits
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.core.MotionCatalog
import io.github.psd2live.core.MotionClip
import io.github.psd2live.core.MotionClips
import io.github.psd2live.core.MotionCurve
import io.github.psd2live.core.MotionInterpolation
import io.github.psd2live.core.MotionKey
import io.github.psd2live.core.MotionTemplate
import io.github.psd2live.core.ParameterController
import io.github.psd2live.core.ParameterMotionRecording
import io.github.psd2live.scenario.Characters
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import org.umamo.runtime.model.Parameter
import org.umamo.runtime.model.ParameterId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AnimationAuthoringUiTest {
	private fun param(id: String, min: Float = -30f, default: Float = 0f, max: Float = 30f, repeat: Boolean = false) =
		Parameter(ParameterId(id), id, min, max, default, repeat = repeat)

	@Test
	fun defaultControllerAxesPreferAngleXAndAngleYIncludingRenames() {
		val params = listOf(param("ParamBody"), param("CustomHeadX"), param("CustomHeadY"))
		val (xTargets, yTargets) = AnimationAuthoringDefaults.defaultControllerAxes(
			params,
			mapOf("ParamAngleX" to "CustomHeadX", "ParamAngleY" to "CustomHeadY"),
		)
		assertEquals(listOf("CustomHeadX"), xTargets.map { it.parameterId })
		assertEquals(listOf("CustomHeadY"), yTargets.map { it.parameterId })
	}

	@Test
	fun defaultLipSyncParameterSkipsRepeatingAndMatchesRenamedMouth() {
		val params = listOf(
			param("ParamRepeat", min = 0f, max = 1f, repeat = true),
			param("MouthOpenRenamed", min = 0f, default = 0f, max = 1f),
		)
		assertEquals(
			"MouthOpenRenamed",
			AnimationAuthoringDefaults.defaultLipSyncParameterId(params, mapOf("ParamMouthOpenY" to "MouthOpenRenamed")),
		)
		assertEquals(
			null,
			AnimationAuthoringDefaults.defaultLipSyncParameterId(listOf(param("LoopOnly", 0f, 0f, 1f, repeat = true))),
		)
	}

	@Test
	fun buildTemplateTargetMappingMatchesExactAndRenamedIds() {
		val sourceParams = listOf(param("ParamAngleX"), param("ParamOldSmile", 0f, 0f, 1f))
		val clip = MotionClip(
			id = "src",
			name = "Template",
			duration = 1f,
			fps = 30f,
			curves = listOf(
				MotionCurve("ParamAngleX", listOf(MotionKey(0f, 0f, MotionInterpolation.LINEAR), MotionKey(1f, 15f, MotionInterpolation.LINEAR))),
				MotionCurve("ParamOldSmile", listOf(MotionKey(0f, 0f, MotionInterpolation.LINEAR), MotionKey(1f, 1f, MotionInterpolation.LINEAR))),
			),
		)
		val template = MotionTemplate.capture(clip, sourceParams)
		val targetParams = listOf(param("ParamAngleX"), param("ParamNewSmile", 0f, 0f, 1f))
		val mapped = AnimationAuthoringDefaults.buildTemplateTargetMapping(
			template,
			targetParams,
			mapOf("ParamOldSmile" to "ParamNewSmile"),
		)
		assertEquals("ParamAngleX", mapped["ParamAngleX"])
		assertEquals("ParamNewSmile", mapped["ParamOldSmile"])
	}

	@Test
	fun recordedControllerTakeCommitsViaMotionPut() = runBlocking {
		val doc = Characters.head(false)
		val model = WorkspacePreviewBuilder().build(doc)
		val parameters = model.rig.puppet.parameters
		val (xTargets, yTargets) = AnimationAuthoringDefaults.defaultControllerAxes(parameters)
		val controller = ParameterController(xTargets, yTargets)
		val recording = ParameterMotionRecording(parameters, fps = 30)
		recording.sample(0f, controller.pose(0f, 0f, parameters))
		recording.sample(0.25f, controller.pose(0.8f, -0.5f, parameters))
		val clip = recording.finish(
			id = MotionClips.newId(MotionCatalog.entries(doc.rigEdits), emptySet()),
			name = "Take",
			duration = 0.5f,
		)
		val updated = WorkspaceDocumentEdits.apply(
			WorkspaceDocumentOperation("motion_put", buildJsonObject { put("clip", MotionClips.toJson(clip)) }),
			doc,
			model,
		)
		assertTrue(MotionCatalog.entries(updated.rigEdits).any { it.id == clip.id && it.curves.isNotEmpty() })
	}
}
