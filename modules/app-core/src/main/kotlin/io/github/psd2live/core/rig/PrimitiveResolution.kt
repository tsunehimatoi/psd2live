/**
 * Inactive placeholder types for retired split-primitive layer resolution.
 */
package io.github.psd2live.core

import io.github.psd2live.document.LayerClassificationOverride
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.rig.model.DrawableId

data class ResolvedPart(
	val drawableId: DrawableId,
	val layerId: String,
	val name: String,
	val classification: LayerClassificationOverride,
	val fixedTopology: Boolean = false,
	val positions: FloatArray = FloatArray(0),
	val canvasUvs: FloatArray = FloatArray(0),
	val triangles: IntArray = IntArray(0),
)

data class ResolvedLayers(
	val parts: List<ResolvedPart> = emptyList(),
	val stubLayers: Set<String> = emptySet(),
	val stubDrawables: Set<DrawableId> = emptySet(),
) {
	fun isEmpty(): Boolean = parts.isEmpty() && stubLayers.isEmpty() && stubDrawables.isEmpty()
	companion object {
		val Empty = ResolvedLayers()
	}
}

/** Inactive placeholder for retired split-primitive resolution. */
class PrimitiveResolution private constructor(
	val resolved: ResolvedLayers,
	val partByLayer: Map<String, ResolvedPart>,
	val replaces: Map<DrawableId, DrawableId>,
	val legacyOwnedLayers: Set<String>,
	val ribbonParts: Set<DrawableId> = emptySet(),
) {
	val active: Boolean get() = false
	val parts: List<ResolvedPart> get() = emptyList()

	fun isStubLayer(id: String): Boolean = false
	fun isPartLayer(id: String): Boolean = false
	fun aggregates(layers: List<ClassifiedLayer>): List<ClassifiedLayer> = layers
	fun baseStandIn(id: DrawableId, base: Set<DrawableId>): DrawableId = id
	fun classify(layer: ClassifiedLayer, config: PipelineConfig): ClassifiedLayer = layer

	companion object {
		val Inactive = PrimitiveResolution(ResolvedLayers.Empty, emptyMap(), emptyMap(), emptySet())
		fun of(overlay: RigEditOverlay): PrimitiveResolution = Inactive
	}
}
