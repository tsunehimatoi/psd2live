/** Bundles geometry and channel keygrids onto a shared union of parameter axes. */
package io.github.psd2live.targets.cubism

import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Channels
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.targets.cubism.internal.ChannelValueInterpolator
import io.github.psd2live.targets.cubism.internal.EPS_KEY
import io.github.psd2live.targets.cubism.internal.FormInterpolator
import io.github.psd2live.targets.cubism.internal.cellsByLinearIndex
import io.github.psd2live.targets.cubism.internal.linearIndexOf
import io.github.psd2live.targets.cubism.internal.refinedToUnion
import kotlin.math.abs

internal enum class OutOfSpanPolicy {
	RejectOwner,
	DemoteChannel,
}

internal class KeyformBundleCell(
	val coordinate: IntArray,
	val values: Map<String, Float>,
	val geometry: Any?,
	val channels: Map<Channel, ChannelValue>,
)

internal class KeyformBundle(
	val axes: List<KeyAxis>,
	val cells: List<KeyformBundleCell>,
	val demotedChannels: List<Channel> = emptyList(),
)

internal sealed interface KeyformBundleResult {
	class Bundled(val bundle: KeyformBundle) : KeyformBundleResult
	data class Unrepresentable(val rejection: KeyformBundleRejection) : KeyformBundleResult
}

public sealed interface KeyformBundleRejection {
	public data object KeysOutsideGeometrySpan : KeyformBundleRejection
	public data object ChannelKeysWithoutGeometry : KeyformBundleRejection
	public data class KeysOutsideChannelSpan(val channel: Channel) : KeyformBundleRejection
}

internal fun <TGeometry> buildKeyformBundle(
	geometryGrid: KeyGrid<TGeometry>?,
	geometryBlend: FormInterpolator<TGeometry>,
	channels: Channels,
	statics: Map<Channel, ChannelValue>,
	requireGeometry: Boolean,
	outOfSpanPolicy: OutOfSpanPolicy,
): KeyformBundleResult {
	val unionKeys = LinkedHashMap<String, FloatArray>()

	fun mergeAxis(axis: KeyAxis) {
		val existing = unionKeys[axis.parameter]
		val keys = axis.keys.shared()
		unionKeys[axis.parameter] = if (existing == null) keys.copyOf() else mergedKeys(existing, keys)
	}
	geometryGrid?.axes?.forEach(::mergeAxis)
	for (grid in channels.values) {
		grid.axes.forEach(::mergeAxis)
	}
	if (unionKeys.isEmpty()) {
		val channelValues = buildMap {
			for ((channel, staticValue) in statics) {
				put(channel, channels[channel]?.cells?.firstOrNull()?.form ?: staticValue)
			}
		}
		val staticCell = geometryGrid?.cells?.firstOrNull()
		if (staticCell != null) {
			return KeyformBundleResult.Bundled(
				KeyformBundle(
					emptyList(),
					listOf(KeyformBundleCell(IntArray(0), emptyMap(), staticCell.form, channelValues)),
				),
			)
		}
		if (channels.isNotEmpty()) {
			return KeyformBundleResult.Bundled(
				KeyformBundle(emptyList(), listOf(KeyformBundleCell(IntArray(0), emptyMap(), null, channelValues))),
			)
		}
		return KeyformBundleResult.Bundled(KeyformBundle(emptyList(), emptyList()))
	}

	var axes: List<KeyAxis>
	var geometryByCoordinate: Map<List<Int>, TGeometry>
	if (geometryGrid != null) {
		val refined = geometryGrid.refinedToUnion(unionKeys, emptyMap(), geometryBlend)
		for (axis in refined.axes) {
			if (!axis.keys.shared().contentEquals(unionKeys.getValue(axis.parameter))) {
				return KeyformBundleResult.Unrepresentable(KeyformBundleRejection.KeysOutsideGeometrySpan)
			}
		}
		axes = refined.axes
		geometryByCoordinate = refined.cells.associate { cell -> cell.coordinate.shared().toList() to cell.form }
		for ((parameterId, keys) in unionKeys) {
			if (axes.none { it.parameter == parameterId }) {
				axes = axes + KeyAxis(parameterId, Floats.wrap(keys))
				geometryByCoordinate = buildMap {
					for (keyIndex in keys.indices) {
						for ((coordinate, form) in geometryByCoordinate) {
							put(coordinate + keyIndex, form)
						}
					}
				}
			}
		}
	} else {
		if (requireGeometry) {
			return KeyformBundleResult.Unrepresentable(KeyformBundleRejection.ChannelKeysWithoutGeometry)
		}
		axes = unionKeys.map { (parameterId, keys) -> KeyAxis(parameterId, Floats.wrap(keys)) }
		geometryByCoordinate = emptyMap()
	}

	val channelLookups = HashMap<Channel, (IntArray) -> ChannelValue?>()
	val demotedChannels = ArrayList<Channel>()
	val finalAxisPosition = axes.mapIndexed { position, axis -> axis.parameter to position }.toMap()
	for ((channel, track) in channels) {
		val refined = track.refinedToUnion(unionKeys, emptyMap(), ChannelValueInterpolator)
		val keyIndexMaps = Array(refined.axes.size) { axisIdx ->
			val axis = refined.axes[axisIdx]
			mapUnionKeysToRefined(unionKeys.getValue(axis.parameter), axis.keys.shared())
		}
		if (keyIndexMaps.any { it == null }) {
			if (outOfSpanPolicy == OutOfSpanPolicy.RejectOwner) {
				return KeyformBundleResult.Unrepresentable(KeyformBundleRejection.KeysOutsideChannelSpan(channel))
			}
			demotedChannels.add(channel)
			continue
		}
		val resolvedMaps = Array(keyIndexMaps.size) { keyIndexMaps[it]!! }
		val subPositions = refined.axes.map { axis -> finalAxisPosition.getValue(axis.parameter) }.toIntArray()
		val cellsByIndex = cellsByLinearIndex(refined)
		channelLookups[channel] = { coordinate ->
			val subCoordinate = IntArray(subPositions.size) { axisIndex ->
				resolvedMaps[axisIndex][coordinate[subPositions[axisIndex]]]
			}
			cellsByIndex[refined.linearIndexOf(subCoordinate)]?.form
		}
	}

	val keyCounts = axes.map { it.keys.size }
	val totalCells = keyCounts.fold(1) { product, count -> product * count }
	val cells = ArrayList<KeyformBundleCell>(totalCells)
	val coordinate = IntArray(axes.size)
	for (cellOrdinal in 0 until totalCells) {
		var remainder = cellOrdinal
		for (axisIndex in axes.indices) {
			coordinate[axisIndex] = remainder % keyCounts[axisIndex]
			remainder /= keyCounts[axisIndex]
		}
		val cellCoordinate = coordinate.copyOf()
		val values = buildMap {
			for (axisIndex in axes.indices) {
				put(axes[axisIndex].parameter, axes[axisIndex].keys[cellCoordinate[axisIndex]])
			}
		}
		val channelValues = buildMap {
			for ((channel, staticValue) in statics) {
				put(channel, channelLookups[channel]?.invoke(cellCoordinate) ?: staticValue)
			}
		}
		cells.add(KeyformBundleCell(cellCoordinate, values, geometryByCoordinate[cellCoordinate.toList()], channelValues))
	}
	return KeyformBundleResult.Bundled(KeyformBundle(axes, cells, demotedChannels))
}

/**
 * Preserves every key of [first] verbatim (including sub-[EPS_KEY] step switches or duplicate keys
 * inherited from an imported geometry grid) and appends only genuinely new keys from [second].
 */
private fun mergedKeys(first: FloatArray, second: FloatArray): FloatArray {
	val extras = ArrayList<Float>()
	for (candidate in second) {
		if (first.none { abs(it - candidate) < EPS_KEY } && extras.none { abs(it - candidate) < EPS_KEY }) {
			extras.add(candidate)
		}
	}
	if (extras.isEmpty()) return first
	return (first + extras.toFloatArray()).sortedArray()
}

/**
 * Maps each index of [unionKeys] to its corresponding index in [refinedKeys] (preferring an exact
 * float match before falling back to [EPS_KEY] coincidence), returning null if any union key is
 * missing from [refinedKeys] (e.g. fell outside the channel's span).
 */
private fun mapUnionKeysToRefined(unionKeys: FloatArray, refinedKeys: FloatArray): IntArray? {
	if (unionKeys.contentEquals(refinedKeys)) {
		return IntArray(unionKeys.size) { it }
	}
	val mapping = IntArray(unionKeys.size)
	for (i in unionKeys.indices) {
		val target = unionKeys[i]
		var found = -1
		for (j in refinedKeys.indices) {
			if (refinedKeys[j] == target) {
				found = j
				break
			}
		}
		if (found < 0) {
			var bestDist = EPS_KEY
			for (j in refinedKeys.indices) {
				val d = abs(refinedKeys[j] - target)
				if (d < bestDist) {
					bestDist = d
					found = j
				}
			}
		}
		if (found < 0) return null
		mapping[i] = found
	}
	return mapping
}
