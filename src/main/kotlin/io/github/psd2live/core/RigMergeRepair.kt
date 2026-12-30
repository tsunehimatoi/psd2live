package io.github.psd2live.core

import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.rig.model.ArtSource
import io.github.psd2live.rig.model.PuppetAtlas
import io.github.psd2live.rig.model.PuppetModel
import kotlinx.serialization.json.JsonObject

/**
 * Structural inspection helper for rig regeneration diagnostics.
 * Immediate-Mode documents store authoritative `SceneState` directly and never carry stale checkpoints.
 */
internal object RigMergeRepair {
	class Repair(val authored: PuppetModel, val issues: List<RigRegeneration.Issue>)

	fun repaired(
		overlay: RigEditOverlay,
		current: PuppetModel,
		atlas: PuppetAtlas,
		sources: List<ArtSource>,
		named: (PuppetModel, List<JsonObject>) -> PuppetModel = { model, _ -> model },
		checkpoint: () -> Unit = {},
	): Repair? = null

	fun stale(
		model: RigPreviewModel,
		named: (PuppetModel, List<JsonObject>) -> PuppetModel = { m, _ -> m },
		checkpoint: () -> Unit = {},
	): List<RigRegeneration.Issue> = emptyList()

	fun structure(model: PuppetModel): Map<String, Any?> = buildMap {
		for (deformer in model.deformers) put("deformer:${deformer.id.raw}", deformer.parent?.raw)
		for (drawable in model.drawables) put(
			"mesh:${drawable.id.raw}",
			listOf(
				drawable.parentDeformerId?.raw,
				drawable.mesh?.vertexCount,
				drawable.geometryGrid?.axes.orEmpty().map { it.parameterId.raw }.sorted(),
				drawable.blendShapes.map { it.parameterId.raw }.sorted(),
			),
		)
	}
}
