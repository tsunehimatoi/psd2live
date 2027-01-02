/**
 * Manages [RigHitArea] validation, mesh replacement, IR export, presets,
 * and triangle-level hit testing matching the runtime.
 */
package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.RigHitArea
import io.github.psd2live.document.RigHitAreaSpec
import io.github.psd2live.format.model.HitAreaIR
import kotlinx.serialization.json.JsonObject
import io.github.psd2live.rig.model.RigDeformedGeometry
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.visibleDrawableIds

object RigHitAreas {
	val ID get() = RigHitAreaSpec.ID
	const val MAX_NAME = RigHitAreaSpec.MAX_NAME
	const val MAX_AREAS = RigHitAreaSpec.MAX_AREAS
	fun problem(areas: List<RigHitArea>): String? = RigHitAreaSpec.problem(areas)
	fun toJson(area: RigHitArea): JsonObject = RigHitAreaSpec.toJson(area)
	fun fromJson(json: JsonObject): RigHitArea = RigHitAreaSpec.fromJson(json)
	fun replaceMeshes(areas: List<RigHitArea>, replacements: Map<String, List<String>>): List<RigHitArea> = RigHitAreaSpec.replaceMeshes(areas, replacements)
	fun renameMeshes(areas: List<RigHitArea>, renames: Map<String, String>): List<RigHitArea> = RigHitAreaSpec.renameMeshes(areas, renames)

	/** [overlay] with its hit areas following [replacements] ([replaceMeshes]). */
	fun replacingMeshes(overlay: RigEditOverlay, replacements: Map<String, List<String>>): RigEditOverlay {
		val next = replaceMeshes(overlay.hitAreas, replacements)
		return if (next === overlay.hitAreas) overlay else overlay.copy(hitAreas = next)
	}

	/** The meshes of [area] that [model] still has, in the area's order. */
	fun present(area: RigHitArea, model: PuppetModel): List<String> {
		val ids = model.drawables.mapTo(HashSet()) { it.id.raw }
		return area.meshes.filter { it in ids }
	}

	/**
	 * [areas] as the export carries them, every mesh they name included: a target leaves out, and reports, the meshes the
	 * rig no longer has, so an area whose meshes are all gone stays the document's own rather than giving way to the
	 * runtime's automatic ones.
	 */
	fun toIr(areas: List<RigHitArea>): List<HitAreaIR> = areas.map { HitAreaIR(it.id, it.name, it.meshes) }

	/**
	 * The Head and Body areas a generated rig suggests ([RuntimeExtras.hitAreas]): the face, and the top, else the neck or
	 * the bottom. Named as Cubism's samples name them, so hosts find them by the usual names.
	 */
	fun presets(model: PuppetModel, analysis: PipelineAnalysis, layerIdByDrawable: Map<String, String>): List<RigHitArea> =
		RuntimeExtras.hitAreas(model, analysis, layerIdByDrawable).map { area ->
			RigHitArea(area.id, area.id.removePrefix("HitArea"), area.meshes)
		}

	/** The first `HitArea<n>` (from 1) no area of [areas] has. */
	fun nextId(areas: List<RigHitArea>): String {
		val taken = areas.mapTo(HashSet()) { it.id }
		return generateSequence(1) { it + 1 }.map { "HitArea$it" }.first { it !in taken }
	}

	/**
	 * Whether the triangles [indices] of a mesh at [positions] (x, y interleaved) contain ([x], [y]), edges included:
	 * the runtime's own test (`hit_area_at`), so the editor and the runtime agree.
	 */
	fun covers(positions: FloatArray, indices: IntArray, x: Float, y: Float): Boolean {
		var i = 0
		while (i + 2 < indices.size) {
			val a = indices[i] * 2; val b = indices[i + 1] * 2; val c = indices[i + 2] * 2
			i += 3
			if (maxOf(a, b, c) + 1 >= positions.size) continue
			fun side(p: Int, q: Int) = (positions[q] - positions[p]) * (y - positions[p + 1]) - (positions[q + 1] - positions[p + 1]) * (x - positions[p])
			val d1 = side(a, b); val d2 = side(b, c); val d3 = side(c, a)
			val negative = d1 < 0f || d2 < 0f || d3 < 0f
			val positive = d1 > 0f || d2 > 0f || d3 > 0f
			if (!(negative && positive)) return true
		}
		return false
	}

	/**
	 * The first of [areas] with a mesh drawn at ([x], [y]), as the runtime tests it: a mesh counts where it is evaluated
	 * ([positions], [indices]) with an [opacity] above zero. Null on a miss.
	 */
	fun areaAt(areas: List<RigHitArea>, positions: Map<String, FloatArray>, indices: Map<String, IntArray>,
	           opacity: Map<String, Float>, x: Float, y: Float): RigHitArea? =
		areas.firstOrNull { area ->
			area.meshes.any { mesh ->
				val points = positions[mesh] ?: return@any false
				val triangles = indices[mesh] ?: return@any false
				(opacity[mesh] ?: 0f) > 0f && covers(points, triangles, x, y)
			}
		}

	/**
	 * The meshes of [areas] that count for a hit in [model] evaluated to [geometry], by ID with their evaluated points and
	 * triangles: shown, evaluated and with an opacity above zero, as the runtime tests them.
	 */
	fun drawn(areas: List<RigHitArea>, model: PuppetModel, geometry: RigDeformedGeometry): Map<String, Pair<FloatArray, IntArray>> {
		val wanted = areas.flatMapTo(HashSet()) { it.meshes }
		val shown = model.visibleDrawableIds()
		return model.drawables.filter { it.id.raw in wanted && it.id in shown && it.mesh != null }.mapNotNull { d ->
			val points = geometry.worldPositions[d.id] ?: return@mapNotNull null
			if ((geometry.opacity[d.id] ?: d.opacity) <= 0f) return@mapNotNull null
			d.id.raw to (points to d.mesh!!.indices)
		}.toMap()
	}

	/**
	 * Depth-ordered [areaAt] on [model] evaluated to [geometry]: tests visible meshes that belong to [areas] from
	 * the one painted last to the one painted first, so untagged meshes above pass through while higher tagged meshes intercept
	 * lower ones (matching `p2l_hit_test`). ([worldX], [worldY]) is in world space (canvas x, negated canvas y).
	 */
	fun areaAt(areas: List<RigHitArea>, model: PuppetModel, geometry: RigDeformedGeometry, worldX: Float, worldY: Float): RigHitArea? {
		if (areas.isEmpty()) return null
		val areaByMesh = HashMap<String, RigHitArea>()
		for (area in areas) {
			for (meshId in area.meshes) areaByMesh.putIfAbsent(meshId, area)
		}
		val shown = model.visibleDrawableIds()
		val candidates = model.drawables.filter { d ->
			d.id.raw in areaByMesh && d.id in shown && d.mesh != null && (geometry.opacity[d.id] ?: d.opacity) > 0f
		}.associateBy { it.id }
		val frontToBack = RigCanvasSupport.paintOrder(model, geometry.partDrawOrders) { geometry.drawOrder[it.id] ?: it.drawOrder }
			.asReversed().mapNotNull(candidates::get)
		for (d in frontToBack) {
			val points = geometry.worldPositions[d.id] ?: continue
			if (covers(points, d.mesh!!.indices, worldX, worldY)) return areaByMesh[d.id.raw]
		}
		return null
	}
}
