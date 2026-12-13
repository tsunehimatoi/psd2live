package io.github.psd2live.core

import io.github.psd2live.document.ParameterKind
import io.github.psd2live.rig.model.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RigStructureEditsParameterKindTest {
	private fun baseModel(
		parameters: List<Parameter>,
		drawables: List<Drawable> = emptyList(),
	): PuppetModel = PuppetModel(
		canvasWidth = 100f,
		canvasHeight = 100f,
		parameters = parameters,
		parts = emptyList(),
		deformers = emptyList(),
		drawables = drawables,
		rootChildren = emptyList(),
		rootPartId = null,
		parameterTree = parameters.map { ParameterNode.Param(it.id) },
	)

	private fun updateKind(id: String, kind: ParameterKind) = buildJsonObject {
		put("action", "update")
		put("kind", "parameter")
		put("id", id)
		put("name", id)
		put("min", -1f)
		put("max", 1f)
		put("default", 0f)
		put("parameter_kind", kind.name)
	}

	@Test
	fun rejectsChangingBlendShapeToNormalWhileBlendBindingsExist() {
		val paramId = ParameterId("ParamBlend")
		val mesh = DrawableMesh(floatArrayOf(0f, 0f, 10f, 0f, 0f, 10f), floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f), intArrayOf(0, 1, 2))
		val drawable = Drawable(
			id = DrawableId("D1"),
			name = "D1",
			parentDeformerId = null,
			blendMode = BlendMode.Normal,
			maskedBy = emptyList(),
			mesh = mesh,
			geometryGrid = null,
			blendShapes = listOf(BlendShapeBinding(paramId, floatArrayOf(0f, 1f), 0, listOf(null, MeshForm(FloatArray(6))))),
		)
		val model = baseModel(listOf(Parameter(paramId, "Blend", -1f, 1f, 0f, kind = ParameterKind.BLEND_SHAPE)), listOf(drawable))

		assertFailsWith<IllegalArgumentException> {
			RigStructureEdits.apply(model, listOf(updateKind("ParamBlend", ParameterKind.NORMAL)))
		}
	}

	@Test
	fun rejectsChangingNormalToBlendShapeWhileKeyformAxesExist() {
		val paramId = ParameterId("ParamAngleZ")
		val mesh = DrawableMesh(floatArrayOf(0f, 0f, 10f, 0f, 0f, 10f), floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f), intArrayOf(0, 1, 2))
		val grid = KeyformGrid(
			listOf(KeyformAxis(paramId, floatArrayOf(-1f, 0f, 1f))),
			listOf(
				KeyformCell(intArrayOf(0), MeshDeltaForm(FloatArray(6))),
				KeyformCell(intArrayOf(1), MeshDeltaForm(FloatArray(6))),
				KeyformCell(intArrayOf(2), MeshDeltaForm(FloatArray(6))),
			),
		)
		val drawable = Drawable(
			id = DrawableId("D1"),
			name = "D1",
			parentDeformerId = null,
			blendMode = BlendMode.Normal,
			maskedBy = emptyList(),
			mesh = mesh,
			geometryGrid = grid,
		)
		val model = baseModel(listOf(Parameter(paramId, "Angle Z", -1f, 1f, 0f, kind = ParameterKind.NORMAL)), listOf(drawable))

		assertFailsWith<IllegalArgumentException> {
			RigStructureEdits.apply(model, listOf(updateKind("ParamAngleZ", ParameterKind.BLEND_SHAPE)))
		}
	}

	@Test
	fun allowsChangingKindWhenParameterHasNoBindings() {
		val paramId = ParameterId("ParamFree")
		val model = baseModel(listOf(Parameter(paramId, "Free", -1f, 1f, 0f, kind = ParameterKind.NORMAL)))
		val switched = RigStructureEdits.apply(model, listOf(updateKind("ParamFree", ParameterKind.BLEND_SHAPE)))
		assertEquals(ParameterKind.BLEND_SHAPE, switched.parameters.single().kind)
		val back = RigStructureEdits.apply(switched, listOf(updateKind("ParamFree", ParameterKind.NORMAL)))
		assertEquals(ParameterKind.NORMAL, back.parameters.single().kind)
	}
}
