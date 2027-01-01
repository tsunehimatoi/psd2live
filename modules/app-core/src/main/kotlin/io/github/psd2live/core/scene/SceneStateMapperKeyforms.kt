/** Keyform grid and channel grid conversion helpers for SceneStateMapper. */
package io.github.psd2live.core.scene

import io.github.psd2live.document.scene.SceneKeyformEntry
import io.github.psd2live.document.scene.SceneKeyformTargetKind
import io.github.psd2live.rig.model.ChannelGrids
import io.github.psd2live.rig.model.ChannelValue
import io.github.psd2live.rig.model.ColorRgb
import io.github.psd2live.rig.model.FormChannel
import io.github.psd2live.rig.model.KeyformAxis
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.ParameterId
import kotlin.math.abs

internal fun appendChannelKeyformsInternal(
	out: MutableList<SceneKeyformEntry>,
	kind: SceneKeyformTargetKind,
	targetId: String,
	channelGrids: ChannelGrids,
) {
	if (channelGrids.isEmpty) return
	fun coordOf(grid: KeyformGrid<ChannelValue>, cell: KeyformCell<ChannelValue>): Map<String, Float> =
		grid.axes.mapIndexed { idx, axis -> axis.parameterId.raw to axis.keys[cell.coordinate[idx]] }.toMap()

	channelGrids[FormChannel.OPACITY]?.let { grid ->
		for (cell in grid.cells) {
			val value = (cell.form as? ChannelValue.Scalar)?.value ?: continue
			out += SceneKeyformEntry(kind, targetId, coordOf(grid, cell), opacity = value)
		}
	}
	channelGrids[FormChannel.DRAW_ORDER]?.let { grid ->
		for (cell in grid.cells) {
			val value = (cell.form as? ChannelValue.Scalar)?.value ?: continue
			out += SceneKeyformEntry(kind, targetId, coordOf(grid, cell), drawOrder = value)
		}
	}
	channelGrids[FormChannel.MULTIPLY_COLOR]?.let { grid ->
		for (cell in grid.cells) {
			val color = (cell.form as? ChannelValue.Color)?.color ?: continue
			out += SceneKeyformEntry(kind, targetId, coordOf(grid, cell), multiplyColor = floatArrayOf(color.red, color.green, color.blue))
		}
	}
	channelGrids[FormChannel.SCREEN_COLOR]?.let { grid ->
		for (cell in grid.cells) {
			val color = (cell.form as? ChannelValue.Color)?.color ?: continue
			out += SceneKeyformEntry(kind, targetId, coordOf(grid, cell), screenColor = floatArrayOf(color.red, color.green, color.blue))
		}
	}
	channelGrids[FormChannel.GLUE_INTENSITY]?.let { grid ->
		for (cell in grid.cells) {
			val value = (cell.form as? ChannelValue.Scalar)?.value ?: continue
			out += SceneKeyformEntry(kind, targetId, coordOf(grid, cell), glueIntensity = value)
		}
	}
	channelGrids[FormChannel.FLIP_X]?.let { grid ->
		for (cell in grid.cells) {
			val flag = (cell.form as? ChannelValue.Flag)?.flag ?: continue
			out += SceneKeyformEntry(kind, targetId, coordOf(grid, cell), flipX = flag)
		}
	}
	channelGrids[FormChannel.FLIP_Y]?.let { grid ->
		for (cell in grid.cells) {
			val flag = (cell.form as? ChannelValue.Flag)?.flag ?: continue
			out += SceneKeyformEntry(kind, targetId, coordOf(grid, cell), flipY = flag)
		}
	}
}

internal fun buildChannelGrids(
	entries: List<SceneKeyformEntry>,
	defaultOpacity: Float,
	defaultDrawOrder: Float?,
	defaultGlueIntensity: Float = 1f,
): ChannelGrids {
	if (entries.isEmpty()) return ChannelGrids.Empty
	val map = LinkedHashMap<FormChannel, KeyformGrid<ChannelValue>>()
	val opacityEntries = entries.filter { it.opacity != null }
	if (opacityEntries.isNotEmpty()) {
		map[FormChannel.OPACITY] = buildKeyformGrid(
			entries = opacityEntries,
			fallback = ChannelValue.Scalar(defaultOpacity),
			extract = { ChannelValue.Scalar(requireNotNull(it.opacity)) },
		)
	}
	val drawOrderEntries = entries.filter { it.drawOrder != null }
	if (drawOrderEntries.isNotEmpty() && defaultDrawOrder != null) {
		map[FormChannel.DRAW_ORDER] = buildKeyformGrid(
			entries = drawOrderEntries,
			fallback = ChannelValue.Scalar(defaultDrawOrder),
			extract = { ChannelValue.Scalar(requireNotNull(it.drawOrder)) },
		)
	}
	val multiplyEntries = entries.filter { it.multiplyColor != null && it.multiplyColor.size >= 3 }
	if (multiplyEntries.isNotEmpty()) {
		map[FormChannel.MULTIPLY_COLOR] = buildKeyformGrid(
			entries = multiplyEntries,
			fallback = ChannelValue.Color(ColorRgb.MultiplyIdentity),
			extract = {
				val c = requireNotNull(it.multiplyColor)
				ChannelValue.Color(ColorRgb(c[0], c[1], c[2]))
			},
		)
	}
	val screenEntries = entries.filter { it.screenColor != null && it.screenColor.size >= 3 }
	if (screenEntries.isNotEmpty()) {
		map[FormChannel.SCREEN_COLOR] = buildKeyformGrid(
			entries = screenEntries,
			fallback = ChannelValue.Color(ColorRgb.ScreenIdentity),
			extract = {
				val c = requireNotNull(it.screenColor)
				ChannelValue.Color(ColorRgb(c[0], c[1], c[2]))
			},
		)
	}
	val glueEntries = entries.filter { it.glueIntensity != null }
	if (glueEntries.isNotEmpty()) {
		map[FormChannel.GLUE_INTENSITY] = buildKeyformGrid(
			entries = glueEntries,
			fallback = ChannelValue.Scalar(defaultGlueIntensity),
			extract = { ChannelValue.Scalar(requireNotNull(it.glueIntensity)) },
		)
	}
	val flipXEntries = entries.filter { it.flipX != null }
	if (flipXEntries.isNotEmpty()) {
		map[FormChannel.FLIP_X] = buildKeyformGrid(
			entries = flipXEntries,
			fallback = ChannelValue.Flag(false),
			extract = { ChannelValue.Flag(requireNotNull(it.flipX)) },
		)
	}
	val flipYEntries = entries.filter { it.flipY != null }
	if (flipYEntries.isNotEmpty()) {
		map[FormChannel.FLIP_Y] = buildKeyformGrid(
			entries = flipYEntries,
			fallback = ChannelValue.Flag(false),
			extract = { ChannelValue.Flag(requireNotNull(it.flipY)) },
		)
	}
	return if (map.isEmpty()) ChannelGrids.Empty else ChannelGrids(map)
}

internal fun <TForm> restCellOfInternal(
	grid: KeyformGrid<TForm>,
	defaultByParamId: Map<ParameterId, Float>,
): KeyformCell<TForm>? {
	if (grid.cells.isEmpty()) return null
	if (grid.axes.isEmpty()) return grid.cells.first()
	val targetCoord = IntArray(grid.axes.size) { axisIdx ->
		val axis = grid.axes[axisIdx]
		val def = defaultByParamId[axis.parameterId] ?: 0f
		var bestIdx = 0
		var bestDist = Float.POSITIVE_INFINITY
		for (k in axis.keys.indices) {
			val d = abs(axis.keys[k] - def)
			if (d < bestDist) {
				bestDist = d
				bestIdx = k
			}
		}
		bestIdx
	}
	return grid.cellsByLinearIndex[grid.linearIndexOf(targetCoord)] ?: grid.cells.first()
}

internal fun <TForm> buildKeyformGrid(
	entries: List<SceneKeyformEntry>,
	fallback: TForm,
	extract: (SceneKeyformEntry) -> TForm,
): KeyformGrid<TForm> {
	if (entries.isEmpty()) {
		return KeyformGrid(emptyList(), listOf(KeyformCell(IntArray(0), fallback)))
	}
	val axisOrder = LinkedHashSet<String>()
	for (e in entries) axisOrder += e.coordinate.keys
	val axisIds = axisOrder.toList()
	if (axisIds.isEmpty()) {
		return KeyformGrid(emptyList(), listOf(KeyformCell(IntArray(0), extract(entries.first()))))
	}
	val keysByAxis = axisIds.map { pid ->
		entries.mapNotNull { it.coordinate[pid]?.let { v -> if (v == 0f) 0f else v } }.distinct().sorted().toFloatArray()
	}
	val axes = axisIds.mapIndexed { idx, pid -> KeyformAxis(ParameterId(pid), keysByAxis[idx]) }
	val cellsByIndex = LinkedHashMap<Int, KeyformCell<TForm>>()
	val gridStub = KeyformGrid<TForm>(axes, emptyList())
	for (entry in entries) {
		val coord = IntArray(axes.size) { aIdx ->
			val pid = axisIds[aIdx]
			val value = entry.coordinate[pid]
			if (value == null) 0 else keysByAxis[aIdx].indexOfFirst { it == value }.coerceAtLeast(0)
		}
		val lin = gridStub.linearIndexOf(coord)
		cellsByIndex[lin] = KeyformCell(coord, extract(entry))
	}
	return KeyformGrid(axes, cellsByIndex.values.toList())
}
