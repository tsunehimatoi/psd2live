/** Verifies RigStructureEdits validation for switching parameter kinds between normal and blend shape, linking rules, and moc3 round-trip. */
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

	@Test
	fun rejectsLinkingBlendShapeAndUnlinksWhenSwitchingToBlendShape() {
		val a = ParameterId("ParamA")
		val b = ParameterId("ParamB")
		val model = baseModel(
			listOf(
				Parameter(a, "A", -1f, 1f, 0f, kind = ParameterKind.NORMAL),
				Parameter(b, "B", -1f, 1f, 0f, kind = ParameterKind.NORMAL),
			),
		).copy(parameterLinks = listOf(ParameterLink(a, b)))

		val switched = RigStructureEdits.apply(model, listOf(updateKind("ParamA", ParameterKind.BLEND_SHAPE)))
		assertEquals(ParameterKind.BLEND_SHAPE, switched.parameters.first { it.id == a }.kind)
		assertEquals(emptyList(), switched.parameterLinks)

		val linkEdit = buildJsonObject {
			put("action", "link")
			put("kind", "parameter")
			put("id", "ParamA")
			put("partner_id", "ParamB")
			put("linked", true)
		}
		assertFailsWith<IllegalArgumentException> {
			RigStructureEdits.apply(switched, listOf(linkEdit))
		}
	}

	@Test
	fun rejectsBlendShapeRangeWithoutZero() {
		val paramId = ParameterId("ParamPos")
		val model = baseModel(listOf(Parameter(paramId, "Pos", 1f, 2f, 1f, kind = ParameterKind.NORMAL)))
		val badUpdate = buildJsonObject {
			put("action", "update")
			put("kind", "parameter")
			put("id", "ParamPos")
			put("name", "Pos")
			put("min", 1f)
			put("max", 2f)
			put("default", 1f)
			put("parameter_kind", ParameterKind.BLEND_SHAPE.name)
		}
		assertFailsWith<IllegalArgumentException> {
			RigStructureEdits.apply(model, listOf(badUpdate))
		}
	}

	@Test
	fun blendShapeWithRepeatRoundTripsCleanlyThroughMoc3() {
		val paramId = ParameterId("ParamSpinBlend")
		val mesh = DrawableMesh(
			floatArrayOf(0f, 0f, 10f, 0f, 0f, 10f),
			floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f),
			intArrayOf(0, 1, 2),
		)
		val drawable = Drawable(
			id = DrawableId("D1"),
			name = "D1",
			parentDeformerId = null,
			blendMode = BlendMode.Normal,
			maskedBy = emptyList(),
			mesh = mesh,
			geometryGrid = null,
			blendShapes = listOf(
				BlendShapeBinding(
					paramId,
					floatArrayOf(0f, 1f),
					0,
					listOf(null, MeshForm(floatArrayOf(2f, 0f, 2f, 0f, 2f, 0f))),
				),
			),
		)
		val model = baseModel(
			listOf(Parameter(paramId, "Spin Blend", 0f, 1f, 0f, kind = ParameterKind.BLEND_SHAPE, repeat = true, keys = listOf(0f, 1f))),
			listOf(drawable),
		)
		val ir = RigIrMapper.toIr(
			model = model,
			pages = listOf(
				io.github.psd2live.format.model.TexturePage(
					width = 64,
					height = 64,
					png = io.github.psd2live.format.model.Bytes.wrap(ByteArray(1)),
				),
			),
			bindings = mapOf("D1" to 0),
		)
		val (mocBytes, report) = io.github.psd2live.targets.cubism.moc3.export.Moc3Export.write(
			ir = ir,
			version = io.github.psd2live.targets.cubism.moc3.format.moc.MocVersion.V50,
		)
		assertEquals(emptyList(), report.notices)
		val moc = io.github.psd2live.targets.cubism.moc3.format.Moc3.read(mocBytes)
		val readParam = moc.parameters.single { it.id == "ParamSpinBlend" }
		assertEquals(io.github.psd2live.targets.cubism.moc3.format.moc.ParameterType.BLEND_SHAPE, readParam.type)
		assertEquals(true, readParam.repeats)
	}
}
