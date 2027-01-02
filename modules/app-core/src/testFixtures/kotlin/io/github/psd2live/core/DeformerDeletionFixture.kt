/** A small rig with nested rotations for the tests and tools of deformer deletion, and a moc3 round trip of any rig. */
package io.github.psd2live.core

import io.github.psd2live.format.eval.canvasToParentSpaceFor
import io.github.psd2live.rig.model.*
import io.github.psd2live.targets.cubism.moc3.export.Moc3Export
import io.github.psd2live.targets.cubism.moc3.format.Moc3
import io.github.psd2live.targets.cubism.moc3.import.Moc3Import
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** Small asymmetric meshes exercise both direct children and children of a nested rotation. */
fun deletionFixture(): PuppetModel {
	val parameter = ParameterId("p")
	val parent = Deformer.Rotation(DeformerId("parent"), "parent", null, null, 35f,
		KeyformGrid(listOf(KeyformAxis(parameter, floatArrayOf(-1f, 1f))),
			listOf(KeyformCell(intArrayOf(0), RotationPivotForm(32f, 32f, 0f, 1f)),
				KeyformCell(intArrayOf(1), RotationPivotForm(40f, 32f, 20f, 1.2f)))), flipX = true, flipY = true)
	val child = Deformer.Rotation(DeformerId("child"), "child", parent.id, null, 20f,
		KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), RotationPivotForm(3f, 2f, 5f, 1.2f)))))
	val positions = floatArrayOf(0f, 0f, 8f, 0f, 0f, 4f)
	val mesh = DrawableMesh(positions, floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f), intArrayOf(0, 1, 2))
	val drawables = listOf(parent.id, child.id).mapIndexed { index, id ->
		Drawable(DrawableId("mesh-$index"), "mesh-$index", id, BlendMode.Normal, emptyList(), mesh, null, texturePage = 0)
	}
	return PuppetModel(listOf(Parameter(parameter, "p", -1f, 1f, -0.5f)), emptyList(),
		listOf(parent, child), drawables, drawables.map { OrgChild.Drawable(it.id) }, null,
		canvasWidth = 64f, canvasHeight = 64f).withDerivedRenderRoot()
}

/** Deletes the parent rotation of [deletionFixture]. */
fun deletionCommand(): JsonObject = buildJsonObject {
	put("op", "structure")
	putJsonArray("edits") { add(buildJsonObject { put("action", "delete"); put("kind", "rotation"); put("id", "parent") }) }
}

/** [model] written as a moc3 and read back. */
fun deletionExport(model: PuppetModel): PuppetModel {
	val canvasIr = RigIrMapper.toIr(restMeshesToCanvasSpaceRig(model))
	val lowered = Moc3Export.toMocDocument(canvasIr, canvasToParentSpace = canvasToParentSpaceFor(canvasIr))
	return RigIrMapper.fromIr(Moc3Import.fromMocDocument(Moc3.read(Moc3.write(lowered.document)), null))
}
