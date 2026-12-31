package io.github.psd2live.ui

import io.github.psd2live.rig.model.EPS_KEY
import io.github.psd2live.rig.model.allAxes
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.KeyformAxis
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetModel
import kotlin.math.abs

/**
 * A parameter's key marks: values it is keyed at, split by source. Grid keys come from keyform-grid
 * axes (circle points); blend keys come from blend-shape bindings (square points).
 */
data class ParameterKeyMarks(
	val gridKeys: List<Float>,
	val blendKeys: List<Float>,
) {
	val allKeys: List<Float>
		get() = (gridKeys + blendKeys).distinct().sorted()
}

/** Stable object identity for selection-scoped parameter marks. */
data class ParameterKeyOwner(val kind: String, val id: String)

/**
 * A selectable (or listed) component that carries a keyform / blend key at a parameter key value.
 *
 * [kind] matches [ParameterKeyOwner]: `mesh`, `deformer`, `part`, or `glue`.
 * [subtype] distinguishes warp vs rotation deformers for icons (`warp` / `rotation`).
 */
data class ParameterKeyBoundComponent(
	val kind: String,
	val id: String,
	val name: String,
	val subtype: String? = null,
) {
	val owner: ParameterKeyOwner get() = ParameterKeyOwner(kind, id)
}

/** Resolve the same deformer-first selection as the editor; layer IDs are not drawable IDs. */
fun PuppetModel.selectedParameterOwner(layerId: String?, deformerId: String?, layerIdByDrawableId: Map<String, String>): ParameterKeyOwner? {
    deformers.firstOrNull { it.id.raw == deformerId }?.let {
        return ParameterKeyOwner("deformer", it.id.raw)
    }
    if (layerId == null) return null
    val drawable = drawables.firstOrNull { layerIdByDrawableId[it.id.raw] == layerId }
        ?: drawables.firstOrNull { it.id.raw == layerId }
    return drawable?.let { ParameterKeyOwner("mesh", it.id.raw) }
}

/**
 * Components that store a keyform or blend-shape key at [keyValue] on [parameterId].
 * Order follows the rig: parts, deformers, drawables, then glues.
 */
fun PuppetModel.componentsAtParameterKey(parameterId: ParameterId, keyValue: Float): List<ParameterKeyBoundComponent> {
	val result = ArrayList<ParameterKeyBoundComponent>()
	fun FloatArray.hasKey(): Boolean = any { abs(it - keyValue) < EPS_KEY }
	fun List<KeyformAxis>.hasKey(): Boolean = any { it.parameterId == parameterId && it.keys.hasKey() }

	for (part in parts) {
		if (part.channelGrids.allAxes().hasKey() ||
			part.blendShapes.any { it.parameterId == parameterId && it.keys.hasKey() }
		) {
			result += ParameterKeyBoundComponent("part", part.id.raw, part.name)
		}
	}
	for (deformer in deformers) {
		val geometry = when (deformer) {
			is Deformer.Warp -> deformer.geometryGrid
			is Deformer.Rotation -> deformer.geometryGrid
		}
		val blendShapes = when (deformer) {
			is Deformer.Warp -> deformer.blendShapes
			is Deformer.Rotation -> deformer.blendShapes
		}
		val hit = geometry?.axes.orEmpty().hasKey() ||
			deformer.channelGrids.allAxes().hasKey() ||
			blendShapes.any { it.parameterId == parameterId && it.keys.hasKey() }
		if (hit) {
			val subtype = if (deformer is Deformer.Warp) "warp" else "rotation"
			result += ParameterKeyBoundComponent("deformer", deformer.id.raw, deformer.name, subtype)
		}
	}
	for (drawable in drawables) {
		val hit = drawable.geometryGrid?.axes.orEmpty().hasKey() ||
			drawable.channelGrids.allAxes().hasKey() ||
			drawable.blendShapes.any { it.parameterId == parameterId && it.keys.hasKey() }
		if (hit) {
			result += ParameterKeyBoundComponent("mesh", drawable.id.raw, drawable.name)
		}
	}
	for (glue in glues) {
		if (glue.channelGrids.allAxes().hasKey()) {
			val glueId = glue.id ?: "${glue.meshA.raw}:${glue.meshB.raw}"
			val glueName = glue.id ?: "Glue ${glue.meshA.raw} · ${glue.meshB.raw}"
			result += ParameterKeyBoundComponent("glue", glueId, glueName)
		}
	}
	return result
}

/** Union of components keyed at any of the given (parameter, key) pairs, preserving first-seen order. */
fun PuppetModel.componentsAtParameterKeys(keys: List<Pair<ParameterId, Float>>): List<ParameterKeyBoundComponent> {
	if (keys.isEmpty()) return emptyList()
	val seen = HashSet<ParameterKeyOwner>()
	val result = ArrayList<ParameterKeyBoundComponent>()
	for ((parameterId, keyValue) in keys) {
		for (component in componentsAtParameterKey(parameterId, keyValue)) {
			if (seen.add(component.owner)) result += component
		}
	}
	return result
}

/**
 * All components bound to [parameterId] (across any keyform grid, channel grid, or blend shape).
 * Order follows the rig: deformers, drawables, parts, then glues.
 */
fun PuppetModel.componentsForParameter(parameterId: ParameterId): List<ParameterKeyBoundComponent> {
	val result = ArrayList<ParameterKeyBoundComponent>()
	fun List<KeyformAxis>.uses(): Boolean = any { it.parameterId == parameterId }
	for (deformer in deformers) {
		val geometry = when (deformer) {
			is Deformer.Warp -> deformer.geometryGrid
			is Deformer.Rotation -> deformer.geometryGrid
		}
		val blendShapes = when (deformer) {
			is Deformer.Warp -> deformer.blendShapes
			is Deformer.Rotation -> deformer.blendShapes
		}
		if (geometry?.axes.orEmpty().uses() ||
			deformer.channelGrids.allAxes().uses() ||
			blendShapes.any { it.parameterId == parameterId }
		) {
			val subtype = if (deformer is Deformer.Warp) "warp" else "rotation"
			result += ParameterKeyBoundComponent("deformer", deformer.id.raw, deformer.name, subtype)
		}
	}
	for (drawable in drawables) {
		if (drawable.geometryGrid?.axes.orEmpty().uses() ||
			drawable.channelGrids.allAxes().uses() ||
			drawable.blendShapes.any { it.parameterId == parameterId }
		) {
			result += ParameterKeyBoundComponent("mesh", drawable.id.raw, drawable.name)
		}
	}
	for (part in parts) {
		if (part.channelGrids.allAxes().uses() || part.blendShapes.any { it.parameterId == parameterId }) {
			result += ParameterKeyBoundComponent("part", part.id.raw, part.name)
		}
	}
	for (glue in glues) {
		if (glue.channelGrids.allAxes().uses()) {
			val glueId = glue.id ?: "${glue.meshA.raw}:${glue.meshB.raw}"
			val glueName = glue.id ?: "Glue ${glue.meshA.raw} · ${glue.meshB.raw}"
			result += ParameterKeyBoundComponent("glue", glueId, glueName)
		}
	}
	return result
}

/**
 * Union of components bound to any of [parameterIds]; components bound to ALL parameters in [parameterIds]
 * come first (so middle-clicking a linked 2D pad prioritizes shared 2D owners), preserving rig order within each group.
 */
fun PuppetModel.componentsForParameters(parameterIds: List<ParameterId>): List<ParameterKeyBoundComponent> {
	val distinct = parameterIds.distinct()
	if (distinct.isEmpty()) return emptyList()
	if (distinct.size == 1) return componentsForParameter(distinct.first())
	val perParam = distinct.map { componentsForParameter(it) }
	val counts = LinkedHashMap<ParameterKeyOwner, Int>()
	val byOwner = LinkedHashMap<ParameterKeyOwner, ParameterKeyBoundComponent>()
	for (list in perParam) {
		for (component in list) {
			counts[component.owner] = (counts[component.owner] ?: 0) + 1
			byOwner.putIfAbsent(component.owner, component)
		}
	}
	return byOwner.values.sortedByDescending { counts[it.owner] ?: 0 }
}

/** Result of middle-clicking a parameter row to select its bound object(s). */
sealed interface ParameterMiddleClickTarget {
	data class Deformer(val deformerId: String) : ParameterMiddleClickTarget
	data class Drawables(val drawableIds: List<String>) : ParameterMiddleClickTarget
}

/**
 * Resolves the next selection target when middle-clicking a parameter with [bound] components.
 *
 * - Only meshes bound -> selects all bound meshes at once.
 * - Deformers (and optionally meshes) bound -> selects the first bound deformer, and repeated middle-clicks
 *   cycle through remaining bound deformers, then the combined bound-meshes group, then wrap around.
 */
fun resolveParameterMiddleClickTarget(
	bound: List<ParameterKeyBoundComponent>,
	currentDeformerId: String?,
	currentDrawableIds: Set<String>,
): ParameterMiddleClickTarget? {
	val deformers = bound.filter { it.kind == "deformer" }.map { it.id }
	val meshes = bound.filter { it.kind == "mesh" }.map { it.id }
	val slots = buildList<ParameterMiddleClickTarget> {
		deformers.forEach { add(ParameterMiddleClickTarget.Deformer(it)) }
		if (meshes.isNotEmpty()) add(ParameterMiddleClickTarget.Drawables(meshes))
	}
	if (slots.isEmpty()) return null
	if (slots.size == 1) return slots.first()
	val currentIndex = when {
		currentDeformerId != null -> slots.indexOfFirst { it is ParameterMiddleClickTarget.Deformer && it.deformerId == currentDeformerId }
		currentDrawableIds.isNotEmpty() -> {
			val meshSet = meshes.toSet()
			if (meshSet.isNotEmpty() && currentDrawableIds == meshSet) {
				slots.indexOfFirst { it is ParameterMiddleClickTarget.Drawables }
			} else -1
		}
		else -> -1
	}
	return slots[(currentIndex + 1) % slots.size]
}

/**
 * Sorted geometry, channel and blend keys for one owner, or the whole rig when owner is null.
 *
 * Key shape follows the owning parameter's [io.github.psd2live.document.ParameterKind]: normal parameters
 * (including those carrying deferred mid-stack additive RigIR shapes such as 9-axis head turn) report circular
 * [ParameterKeyMarks.gridKeys], while true [io.github.psd2live.document.ParameterKind.BLEND_SHAPE] parameters
 * report square [ParameterKeyMarks.blendKeys].
 */
fun PuppetModel.parameterKeyMarks(owner: ParameterKeyOwner? = null): Map<ParameterId, ParameterKeyMarks> {
	val kindByParameter = parameters.associate { it.id to it.kind }
	val gridKeysByParameter = HashMap<ParameterId, MutableSet<Float>>()
	val blendKeysByParameter = HashMap<ParameterId, MutableSet<Float>>()

	fun addGridKeys(parameterId: ParameterId, keys: FloatArray) {
		val target = if (kindByParameter[parameterId] == io.github.psd2live.document.ParameterKind.BLEND_SHAPE) {
			blendKeysByParameter
		} else {
			gridKeysByParameter
		}
		val values = target.getOrPut(parameterId) { sortedSetOf() }
		keys.forEach { keyValue -> values.add(keyValue) }
	}

	fun addBlendKeys(parameterId: ParameterId, keys: FloatArray) {
		val target = if (kindByParameter[parameterId] == io.github.psd2live.document.ParameterKind.BLEND_SHAPE) {
			blendKeysByParameter
		} else {
			gridKeysByParameter
		}
		val values = target.getOrPut(parameterId) { sortedSetOf() }
		keys.forEach { keyValue -> values.add(keyValue) }
	}

	for (drawable in drawables) {
        if (owner != null && (owner.kind != "mesh" || owner.id != drawable.id.raw)) continue
		drawable.geometryGrid?.axes?.forEach { axis -> addGridKeys(axis.parameterId, axis.keys) }
		drawable.channelGrids.allAxes().forEach { axis -> addGridKeys(axis.parameterId, axis.keys) }
		drawable.blendShapes.forEach { binding -> addBlendKeys(binding.parameterId, binding.keys) }
	}
	for (deformer in deformers) {
        if (owner != null && (owner.kind != "deformer" || owner.id != deformer.id.raw)) continue
		when (deformer) {
			is Deformer.Warp -> {
				deformer.geometryGrid?.axes?.forEach { axis -> addGridKeys(axis.parameterId, axis.keys) }
				deformer.channelGrids.allAxes().forEach { axis -> addGridKeys(axis.parameterId, axis.keys) }
				deformer.blendShapes.forEach { binding -> addBlendKeys(binding.parameterId, binding.keys) }
			}
			is Deformer.Rotation -> {
				deformer.geometryGrid?.axes?.forEach { axis -> addGridKeys(axis.parameterId, axis.keys) }
				deformer.channelGrids.allAxes().forEach { axis -> addGridKeys(axis.parameterId, axis.keys) }
				deformer.blendShapes.forEach { binding -> addBlendKeys(binding.parameterId, binding.keys) }
			}
		}
	}
	for (part in parts) {
        if (owner != null && (owner.kind != "part" || owner.id != part.id.raw)) continue
		part.channelGrids.allAxes().forEach { axis -> addGridKeys(axis.parameterId, axis.keys) }
		part.blendShapes.forEach { binding -> addBlendKeys(binding.parameterId, binding.keys) }
	}
	for (glue in glues) {
        if (owner != null) continue
		glue.channelGrids.allAxes().forEach { axis -> addGridKeys(axis.parameterId, axis.keys) }
	}

	val keyedParameters = gridKeysByParameter.keys + blendKeysByParameter.keys
	val objectMarks = keyedParameters.associateWith { parameterId ->
		ParameterKeyMarks(
			gridKeys = gridKeysByParameter[parameterId]?.toList() ?: emptyList(),
			blendKeys = blendKeysByParameter[parameterId]?.toList() ?: emptyList(),
		)
	}
	if (owner != null) return objectMarks
	return parameters.fold(objectMarks) { marks, parameter ->
		val explicit = parameter.keys ?: return@fold marks
		val existing = marks[parameter.id]
		val merged = if (parameter.kind == io.github.psd2live.document.ParameterKind.BLEND_SHAPE) {
			ParameterKeyMarks(
				gridKeys = existing?.gridKeys.orEmpty(),
				blendKeys = mergeParameterKeyValues(explicit, existing?.blendKeys.orEmpty()),
			)
		} else {
			ParameterKeyMarks(
				gridKeys = mergeParameterKeyValues(explicit, existing?.gridKeys.orEmpty()),
				blendKeys = existing?.blendKeys.orEmpty(),
			)
		}
		marks + (parameter.id to merged)
	}
}

/** Merge explicit parameter stops with bound object keys, keeping distinct values within [EPS_KEY]. */
private fun mergeParameterKeyValues(primary: List<Float>, secondary: List<Float>): List<Float> {
	if (secondary.isEmpty()) return primary.sorted()
	val merged = ArrayList<Float>(primary.size + secondary.size)
	for (value in primary) {
		if (merged.none { abs(it - value) < EPS_KEY }) merged += value
	}
	for (value in secondary) {
		if (merged.none { abs(it - value) < EPS_KEY }) merged += value
	}
	merged.sort()
	return merged
}

/** True when [value] sits on one of [keys] within the evaluator's [EPS_KEY] snap tolerance. */
fun isOnParameterKey(value: Float, keys: FloatArray): Boolean =
	keys.any { key -> abs(key - value) < EPS_KEY }

/** The key in [keys] nearest to [value], or null when [keys] is empty. */
fun nearestParameterKey(value: Float, keys: FloatArray): Float? {
	if (keys.isEmpty()) return null
	var best = keys[0]
	var bestDistance = abs(keys[0] - value)
	for (index in 1 until keys.size) {
		val distance = abs(keys[index] - value)
		if (distance < bestDistance) {
			best = keys[index]
			bestDistance = distance
		}
	}
	return best
}

/**
 * For each axis in [axes], the nearest key to the current pose value when the pose is off-key.
 * Returns an empty map when every axis is already on-key (or has no keys).
 */
fun nearestKeyPose(
	axes: List<KeyformAxis>,
	pose: Map<ParameterId, Float>,
	defaults: Map<ParameterId, Float>,
): Map<ParameterId, Float> = io.github.psd2live.core.nearestKeyPose(axes, pose, defaults)

/** Geometry gestures snap to sculptable poses independently of drawable opacity and color tracks. */
fun PuppetModel.keyformAxesFor(kind: String, id: String): List<KeyformAxis> =
	when (kind) {
		"mesh", "warp", "rotation" -> io.github.psd2live.core.GeometryKeyforms.editingAxes(this, kind, id)
		else -> emptyList()
	}
