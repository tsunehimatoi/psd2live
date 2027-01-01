/** KeyGrid algebraic operations: form interpolation, axis/key editing, union refinement, and lossless compaction. */
package io.github.psd2live.format.eval

import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Channels
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.LatticePoints
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.Pivot
import io.github.psd2live.format.model.Rgb
import kotlin.math.abs

/**
 * Blends a form between two adjacent slices of one axis, and tests two stored forms for bit-exact equality.
 * Uses `(1 - fraction) * lower + fraction * upper` to match [gridCorners] exactly so compaction and
 * refinement stay exact inverses.
 */
public interface FormInterpolator<F> {
	public fun interpolate(lower: F, upper: F, fraction: Float): F
	public fun isExactlyEqual(left: F, right: F): Boolean
}

public fun blendScalar(lower: Float, upper: Float, fraction: Float): Float = (1f - fraction) * lower + fraction * upper

public fun blendComponents(lower: Floats, upper: Floats, fraction: Float): Floats {
	val length = minOf(lower.size, upper.size)
	val blended = FloatArray(length)
	for (i in 0 until length) {
		blended[i] = blendScalar(lower[i], upper[i], fraction)
	}
	return Floats.wrap(blended)
}

/** Interpolates a mesh's per-vertex position offsets. */
public object MeshOffsetsInterpolator : FormInterpolator<MeshOffsets> {
	override fun interpolate(lower: MeshOffsets, upper: MeshOffsets, fraction: Float): MeshOffsets =
		MeshOffsets(blendComponents(lower.deltas, upper.deltas, fraction))

	override fun isExactlyEqual(left: MeshOffsets, right: MeshOffsets): Boolean =
		left.deltas == right.deltas
}

/** Interpolates a warp deformer's absolute lattice control points. */
public object LatticePointsInterpolator : FormInterpolator<LatticePoints> {
	override fun interpolate(lower: LatticePoints, upper: LatticePoints, fraction: Float): LatticePoints =
		LatticePoints(blendComponents(lower.points, upper.points, fraction))

	override fun isExactlyEqual(left: LatticePoints, right: LatticePoints): Boolean =
		left.points == right.points
}

/** Interpolates a rotation deformer's absolute pivot transform. */
public object PivotInterpolator : FormInterpolator<Pivot> {
	override fun interpolate(lower: Pivot, upper: Pivot, fraction: Float): Pivot =
		Pivot(
			x = blendScalar(lower.x, upper.x, fraction),
			y = blendScalar(lower.y, upper.y, fraction),
			angle = blendScalar(lower.angle, upper.angle, fraction),
			scale = blendScalar(lower.scale, upper.scale, fraction),
		)

	override fun isExactlyEqual(left: Pivot, right: Pivot): Boolean =
		left.x == right.x && left.y == right.y && left.angle == right.angle && left.scale == right.scale
}

/** Interpolates a channel track's value (scalars/colors blend; flags snap to [lower]). */
public object ChannelValueInterpolator : FormInterpolator<ChannelValue> {
	override fun interpolate(lower: ChannelValue, upper: ChannelValue, fraction: Float): ChannelValue =
		when (lower) {
			is ChannelValue.Scalar ->
				if (upper is ChannelValue.Scalar) ChannelValue.Scalar(blendScalar(lower.value, upper.value, fraction)) else lower
			is ChannelValue.Color ->
				if (upper is ChannelValue.Color) {
					ChannelValue.Color(
						Rgb(
							blendScalar(lower.color.red, upper.color.red, fraction),
							blendScalar(lower.color.green, upper.color.green, fraction),
							blendScalar(lower.color.blue, upper.color.blue, fraction),
						),
					)
				} else {
					lower
				}
			is ChannelValue.Flag -> lower
		}

	override fun isExactlyEqual(left: ChannelValue, right: ChannelValue): Boolean = left == right
}

/** What [withKeyInserted] does with a key that falls outside the axis's existing key span. */
public enum class OutOfSpanKeyPolicy {
	Extend,
	Reject,
}

/** The grid's linear cell extent: the product of every axis's key count. */
public val KeyGrid<*>.cellCount: Int
	get() = axes.fold(1) { count, axis -> count * axis.keys.size }

/** Whether this grid holds exactly one cell per coordinate in its shape, with distinct valid coordinates. */
public val KeyGrid<*>.isDense: Boolean
	get() {
		val expectedCellCount = cellCount
		if (expectedCellCount <= 0 || cells.size != expectedCellCount) return false
		val seenIndices = HashSet<Int>(cells.size)
		for (cell in cells) {
			if (cell.coordinate.size != axes.size) return false
			val linearIndex = linearIndexOf(cell.coordinate)
			if (linearIndex < 0 || linearIndex >= expectedCellCount || !seenIndices.add(linearIndex)) return false
		}
		return true
	}

/** The index of the axis keying on [parameter], or -1 when absent. */
public fun KeyGrid<*>.axisIndexOf(parameter: String): Int = axes.indexOfFirst { it.parameter == parameter }

/** The index of the key on [parameter]'s axis within [epsKey] of [value], or -1. */
public fun KeyGrid<*>.keyIndexAt(parameter: String, value: Float, epsKey: Float = EPS_KEY): Int {
	val axisIndex = axisIndexOf(parameter)
	if (axisIndex < 0) return -1
	val keys = axes[axisIndex].keys
	for (i in 0 until keys.size) {
		if (abs(keys[i] - value) < epsKey) return i
	}
	return -1
}

/**
 * This grid with a new axis for [parameter] appended, replicating every existing cell across its
 * seeded (min, default, max) keys. Returns `this` when already keyed on [parameter], or null on a
 * sparse grid or degenerate parameter range.
 */
public fun <F> KeyGrid<F>?.withAxisSeeded(parameter: Parameter, currentForm: F): KeyGrid<F>? {
	if (this != null && axisIndexOf(parameter.id) >= 0) return this
	if (this != null && !isDense) return null
	val seedKeys = distinctSortedKeys(floatArrayOf(parameter.min, parameter.default, parameter.max))
	if (seedKeys.size < 2) return null
	val newAxis = KeyAxis(parameter.id, Floats.wrap(seedKeys))
	if (this == null) {
		val cells = seedKeys.indices.map { keyIndex -> KeyCell(Ints.values(keyIndex), currentForm) }
		return KeyGrid(listOf(newAxis), cells)
	}
	val replicated = buildList {
		for (keyIndex in seedKeys.indices) {
			for (cell in cells) {
				add(KeyCell(appendCoord(cell.coordinate, keyIndex), cell.form))
			}
		}
	}
	return KeyGrid(axes + newAxis, replicated)
}

/** This grid with a new key at [keyValue] on [parameter]'s axis, filling the new slice via [interpolator]. */
public fun <F> KeyGrid<F>.withKeyInserted(
	parameter: String,
	keyValue: Float,
	interpolator: FormInterpolator<F>,
	outOfSpan: OutOfSpanKeyPolicy = OutOfSpanKeyPolicy.Extend,
	epsKey: Float = EPS_KEY,
	epsSpan: Float = EPS_SPAN,
): KeyGrid<F> {
	val axisIndex = axisIndexOf(parameter)
	if (axisIndex < 0 || !isDense) return this
	val oldKeys = axes[axisIndex].keys.shared()
	if (oldKeys.isEmpty() || keyIndexAt(parameter, keyValue, epsKey) >= 0) return this
	val insertPosition = oldKeys.count { it < keyValue }
	val isBelowSpan = insertPosition == 0
	val isAboveSpan = insertPosition == oldKeys.size
	if ((isBelowSpan || isAboveSpan) && outOfSpan == OutOfSpanKeyPolicy.Reject) return this
	if (!spansStayResolvable(oldKeys, keyValue, insertPosition, epsSpan)) return this

	val newKeys = FloatArray(oldKeys.size + 1)
	oldKeys.copyInto(newKeys, destinationOffset = 0, startIndex = 0, endIndex = insertPosition)
	newKeys[insertPosition] = keyValue
	oldKeys.copyInto(newKeys, destinationOffset = insertPosition + 1, startIndex = insertPosition, endIndex = oldKeys.size)

	val formByOldIndex = cells.associate { cell -> linearIndexOf(cell.coordinate) to cell.form }
	val newAxes = axes.toMutableList()
	newAxes[axisIndex] = KeyAxis(parameter, Floats.wrap(newKeys))

	val lowerSourceKeyIndex = if (isBelowSpan) 0 else insertPosition - 1
	val upperSourceKeyIndex = if (isAboveSpan) oldKeys.size - 1 else insertPosition
	val blendFraction =
		if (isBelowSpan || isAboveSpan) {
			0f
		} else {
			val span = oldKeys[upperSourceKeyIndex] - oldKeys[lowerSourceKeyIndex]
			if (span >= epsSpan) (keyValue - oldKeys[lowerSourceKeyIndex]) / span else 0f
		}

	val newCells = ArrayList<KeyCell<F>>(cells.size + cells.size / maxOf(1, oldKeys.size) + 1)
	for (cell in cells) {
		val shifted = cell.coordinate.toArray()
		if (shifted[axisIndex] >= insertPosition) {
			shifted[axisIndex] = shifted[axisIndex] + 1
		}
		newCells.add(KeyCell(Ints.wrap(shifted), cell.form))
	}
	for (cell in cells) {
		if (cell.coordinate[axisIndex] != 0) continue
		val lowerCoordinate = cell.coordinate.toArray().also { it[axisIndex] = lowerSourceKeyIndex }
		val upperCoordinate = cell.coordinate.toArray().also { it[axisIndex] = upperSourceKeyIndex }
		val lowerForm = formByOldIndex[linearIndexOf(lowerCoordinate)] ?: continue
		val upperForm = formByOldIndex[linearIndexOf(upperCoordinate)] ?: continue
		val insertedForm =
			if (lowerSourceKeyIndex == upperSourceKeyIndex) lowerForm
			else interpolator.interpolate(lowerForm, upperForm, blendFraction)
		val insertedCoordinate = cell.coordinate.toArray().also { it[axisIndex] = insertPosition }
		newCells.add(KeyCell(Ints.wrap(insertedCoordinate), insertedForm))
	}
	return KeyGrid(newAxes.toList(), newCells)
}

/** The position key [keyIndex] would land on if moved toward [newValue] on [parameter]'s axis. */
public fun KeyGrid<*>.keyDestinationFor(parameter: String, keyIndex: Int, newValue: Float): Float? {
	val axisIndex = axisIndexOf(parameter)
	if (axisIndex < 0 || !isDense) return null
	val keys = axes[axisIndex].keys.shared()
	if (keyIndex < 0 || keyIndex >= keys.size) return null
	var nearestIndex = -1
	var nearestDistance = Float.MAX_VALUE
	for (index in keys.indices) {
		if (index == keyIndex) continue
		val distance = abs(keys[index] - newValue)
		if (distance < nearestDistance) {
			nearestDistance = distance
			nearestIndex = index
		}
	}
	if (nearestDistance >= EPS_SPAN || nearestIndex < 0) return newValue
	val nearestOther = keys[nearestIndex]
	val approachingFromBelow =
		if (newValue == nearestOther) nearestOther >= axisMidpointExcluding(keys, keyIndex)
		else newValue < nearestOther
	val nudged = if (approachingFromBelow) nearestOther - EPS_SPAN else nearestOther + EPS_SPAN
	return if (collidesBeyond(keys, keyIndex, nearestIndex, nudged)) null else nudged
}

private fun collidesBeyond(keys: FloatArray, keyIndex: Int, nudgedOffIndex: Int, value: Float): Boolean {
	for (index in keys.indices) {
		if (index != keyIndex && index != nudgedOffIndex && abs(keys[index] - value) < EPS_SPAN) return true
	}
	return false
}

private fun axisMidpointExcluding(keys: FloatArray, keyIndex: Int): Float {
	var lowest = Float.MAX_VALUE
	var highest = -Float.MAX_VALUE
	for (index in keys.indices) {
		if (index == keyIndex) continue
		lowest = minOf(lowest, keys[index])
		highest = maxOf(highest, keys[index])
	}
	return if (lowest > highest) keys[keyIndex] else (lowest + highest) / 2f
}

/** The ordinal a key inserted at [keyValue] would take on [parameter]'s axis, or -1 when no key is added. */
public fun KeyGrid<*>.keyIndexAfterInsert(parameter: String, keyValue: Float): Int {
	val axisIndex = axisIndexOf(parameter)
	if (axisIndex < 0 || !isDense) return -1
	val keys = axes[axisIndex].keys
	if (keys.isEmpty() || keyIndexAt(parameter, keyValue) >= 0) return -1
	var count = 0
	for (i in 0 until keys.size) {
		if (keys[i] < keyValue) count++
	}
	return count
}

/** The ordinal key [keyIndex] would hold after being moved toward [newValue]. */
public fun KeyGrid<*>.keyIndexAfterMove(parameter: String, keyIndex: Int, newValue: Float): Int {
	val axisIndex = axisIndexOf(parameter)
	val destination = keyDestinationFor(parameter, keyIndex, newValue) ?: return keyIndex
	val keys = axes[axisIndex].keys
	var below = 0
	for (index in 0 until keys.size) {
		if (index == keyIndex) continue
		if (keys[index] < destination || (keys[index] == destination && index < keyIndex)) below++
	}
	return below
}

/** This grid with key [keyIndex] on [parameter]'s axis moved to [newValue], carrying its cells with it. */
public fun <F> KeyGrid<F>.withKeyMoved(parameter: String, keyIndex: Int, newValue: Float): KeyGrid<F> {
	val axisIndex = axisIndexOf(parameter)
	val destination = keyDestinationFor(parameter, keyIndex, newValue) ?: return this
	val keys = axes[axisIndex].keys.shared()
	if (destination == keys[keyIndex]) return this

	val movedValues = FloatArray(keys.size) { index -> if (index == keyIndex) destination else keys[index] }
	val oldOrdinalsInNewOrder = keys.indices.sortedBy { movedValues[it] }
	val newKeys = FloatArray(keys.size) { newIndex -> movedValues[oldOrdinalsInNewOrder[newIndex]] }
	val newOrdinalByOld = IntArray(keys.size)
	for (newIndex in oldOrdinalsInNewOrder.indices) {
		newOrdinalByOld[oldOrdinalsInNewOrder[newIndex]] = newIndex
	}

	val newAxes = axes.toMutableList()
	newAxes[axisIndex] = KeyAxis(parameter, Floats.wrap(newKeys))
	val reordered = oldOrdinalsInNewOrder.withIndex().any { (newIndex, oldIndex) -> newIndex != oldIndex }
	if (!reordered) return KeyGrid(newAxes.toList(), cells)

	val movedCells = cells.map { cell ->
		val coordinate = cell.coordinate.toArray()
		coordinate[axisIndex] = newOrdinalByOld[coordinate[axisIndex]]
		KeyCell(Ints.wrap(coordinate), cell.form)
	}
	return KeyGrid(newAxes.toList(), movedCells)
}

/** This grid with key [keyIndex] removed from [parameter]'s axis, collapsing below [collapseBelowKeyCount]. */
public fun <F> KeyGrid<F>.withKeyRemoved(
	parameter: String,
	keyIndex: Int,
	collapseBelowKeyCount: Int = 2,
	retainConstant: Boolean = false,
): KeyGrid<F>? {
	val axisIndex = axisIndexOf(parameter)
	if (axisIndex < 0 || !isDense) return this
	val oldKeys = axes[axisIndex].keys.shared()
	if (keyIndex < 0 || keyIndex >= oldKeys.size) return this
	if (oldKeys.size - 1 < collapseBelowKeyCount) {
		val survivingKeyIndex = if (keyIndex == 0) minOf(1, oldKeys.size - 1) else keyIndex - 1
		return if (retainConstant) {
			withAxisCollapsedRetainingConstant(parameter, oldKeys[survivingKeyIndex])
		} else {
			withAxisCollapsed(parameter, oldKeys[survivingKeyIndex])
		}
	}
	val newKeys = FloatArray(oldKeys.size - 1)
	oldKeys.copyInto(newKeys, destinationOffset = 0, startIndex = 0, endIndex = keyIndex)
	oldKeys.copyInto(newKeys, destinationOffset = keyIndex, startIndex = keyIndex + 1, endIndex = oldKeys.size)
	val newAxes = axes.toMutableList()
	newAxes[axisIndex] = KeyAxis(parameter, Floats.wrap(newKeys))
	val newCells = cells.mapNotNull { cell ->
		val keyOnAxis = cell.coordinate[axisIndex]
		when {
			keyOnAxis == keyIndex -> null
			keyOnAxis > keyIndex -> KeyCell(Ints.wrap(cell.coordinate.toArray().also { it[axisIndex] = keyOnAxis - 1 }), cell.form)
			else -> cell
		}
	}
	return KeyGrid(newAxes.toList(), newCells)
}

/**
 * This grid with the axis for [parameter] removed, collapsing to the key nearest [keepKeyValue].
 * Returns `this` when the axis is absent, or null when removing the last axis leaves no axes.
 */
public fun <F> KeyGrid<F>.withAxisCollapsed(parameter: String, keepKeyValue: Float): KeyGrid<F>? =
	collapseAxis(parameter, keepKeyValue, interpolator = null, retainConstant = false)

/**
 * This grid with the axis for [parameter] removed, preserving a 0-axis constant grid when removing
 * the last axis. Slices the exact key when [keepKeyValue] matches one (or sits outside the key span),
 * and blends between bracketing keys with [interpolator] when [keepKeyValue] falls strictly between keys.
 */
public fun <F> KeyGrid<F>.withAxisCollapsedRetainingConstant(
	parameter: String,
	keepKeyValue: Float,
	interpolator: FormInterpolator<F>? = null,
): KeyGrid<F> = collapseAxis(parameter, keepKeyValue, interpolator, retainConstant = true) ?: this

private fun <F> KeyGrid<F>.collapseAxis(
	parameter: String,
	keepKeyValue: Float,
	interpolator: FormInterpolator<F>?,
	retainConstant: Boolean,
): KeyGrid<F>? {
	val axisIndex = axisIndexOf(parameter)
	if (axisIndex < 0) return this
	val keys = axes[axisIndex].keys.shared()
	if (keys.isEmpty()) return if (retainConstant) this else null
	val newAxes = axes.filterIndexed { index, _ -> index != axisIndex }
	if (newAxes.isEmpty() && !retainConstant) return null
	fun sliceAt(keepIndex: Int): KeyGrid<F> {
		val newCells = cells
			.filter { it.coordinate[axisIndex] == keepIndex }
			.map { KeyCell(it.coordinate.withElementRemoved(axisIndex), it.form) }
		if (retainConstant && newCells.isEmpty()) {
			val fallback = cells.firstOrNull() ?: return this
			return KeyGrid(newAxes, listOf(KeyCell(Ints.wrap(IntArray(newAxes.size)), fallback.form)))
		}
		return KeyGrid(newAxes, newCells)
	}
	val exactOrClamped =
		interpolator == null ||
			!isDense ||
			keys.size < 2 ||
			!keepKeyValue.isFinite() ||
			keyIndexAt(parameter, keepKeyValue) >= 0 ||
			keepKeyValue <= keys.first() + EPS_KEY ||
			keepKeyValue >= keys.last() - EPS_KEY
	if (exactOrClamped) {
		return sliceAt(nearestKeyIndex(keys, keepKeyValue))
	}
	val bracket = bindBracket(keys, keepKeyValue)
	if (bracket == null || bracket.fraction <= 0f) {
		return sliceAt(bracket?.index ?: nearestKeyIndex(keys, keepKeyValue))
	}
	val byIndex = cellsByLinearIndex(this)
	val newCells = ArrayList<KeyCell<F>>(cells.size / keys.size)
	for (cell in cells) {
		if (cell.coordinate[axisIndex] != bracket.index) continue
		val upperCoord = cell.coordinate.toArray().also { it[axisIndex] = bracket.index + 1 }
		val upperForm = byIndex[linearIndexOf(upperCoord)]?.form
		val blended = if (upperForm != null) interpolator.interpolate(cell.form, upperForm, bracket.fraction) else cell.form
		newCells.add(KeyCell(cell.coordinate.withElementRemoved(axisIndex), blended))
	}
	return KeyGrid(newAxes, newCells)
}

/** This grid with the cell at [coordinate] holding [form]. */
public fun <F> KeyGrid<F>.withCellWritten(coordinate: Ints, form: F): KeyGrid<F> =
	withCellWritten(coordinate.shared(), form)

/** This grid with the cell at [coordinate] holding [form]. */
public fun <F> KeyGrid<F>.withCellWritten(coordinate: IntArray, form: F): KeyGrid<F> {
	if (coordinate.size != axes.size) return this
	val targetIndex = linearIndexOf(coordinate)
	var replaced = false
	val newCells = cells.map { cell ->
		if (!replaced && linearIndexOf(cell.coordinate) == targetIndex) {
			replaced = true
			KeyCell(Ints.of(coordinate), form)
		} else {
			cell
		}
	}
	return if (replaced) KeyGrid(axes, newCells) else KeyGrid(axes, newCells + KeyCell(Ints.of(coordinate), form))
}

/** This grid with [form] captured at [pose], inserting keys on axes whose pose is not on a key. */
public fun <F> KeyGrid<F>.withFormCaptured(
	pose: (String) -> Float,
	form: F,
	interpolator: FormInterpolator<F>,
): KeyGrid<F> {
	if (!isDense || axes.isEmpty()) return this
	var working = this
	for (axis in axes) {
		val poseValue = pose(axis.parameter)
		if (working.keyIndexAt(axis.parameter, poseValue) >= 0) continue
		working = working.withKeyInserted(axis.parameter, poseValue, interpolator)
	}
	val coordinate = IntArray(working.axes.size)
	for (axisIndex in working.axes.indices) {
		val axis = working.axes[axisIndex]
		val keyIndex = working.keyIndexAt(axis.parameter, pose(axis.parameter))
		if (keyIndex < 0) return this
		coordinate[axisIndex] = keyIndex
	}
	return working.withCellWritten(coordinate, form)
}

/** Span-clamped refinement onto [unionKeysByParameter], restoring compacted keys bit-for-bit. */
public fun <F> KeyGrid<F>.refinedToUnion(
	unionKeysByParameter: Map<String, FloatArray>,
	parameterRanges: Map<String, ClosedFloatingPointRange<Float>>,
	interpolator: FormInterpolator<F>,
	epsKey: Float = EPS_KEY,
	epsSpan: Float = EPS_SPAN,
): KeyGrid<F> {
	if (!isDense) return this
	var working = this
	for ((parameter, unionKeys) in unionKeysByParameter) {
		val axisIndex = working.axisIndexOf(parameter)
		if (axisIndex >= 0) {
			val ownKeys = working.axes[axisIndex].keys
			if (ownKeys.isEmpty()) continue
			val spanStart = ownKeys[0]
			val spanEnd = ownKeys[ownKeys.size - 1]
			for (unionKey in unionKeys.sortedArray()) {
				if (unionKey > spanStart && unionKey < spanEnd) {
					working = working.withKeyInserted(parameter, unionKey, interpolator, OutOfSpanKeyPolicy.Reject, epsKey, epsSpan)
				}
			}
		} else {
			val range = parameterRanges[parameter] ?: continue
			val appendedKeys = distinctSortedKeys(unionKeys + range.start + range.endInclusive, epsKey)
			if (appendedKeys.size < 2) continue
			val newAxis = KeyAxis(parameter, Floats.wrap(appendedKeys))
			val replicated = buildList {
				for (keyIndex in appendedKeys.indices) {
					for (cell in working.cells) {
						add(KeyCell(appendCoord(cell.coordinate, keyIndex), cell.form))
					}
				}
			}
			working = KeyGrid(working.axes + newAxis, replicated)
		}
	}
	return working
}

/** The outcome of compacting one track. */
public sealed interface CompactionResult<F> {
	public class Constant<F>(public val form: F) : CompactionResult<F>
	public class Reduced<F>(public val grid: KeyGrid<F>) : CompactionResult<F>
}

/** This grid with every redundant axis and interior key removed, or the constant it collapses to. */
public fun <F> KeyGrid<F>.compacted(
	interpolator: FormInterpolator<F>,
	isFlag: Boolean = false,
	axisSpansRange: (KeyAxis) -> Boolean = { true },
	epsKey: Float = EPS_KEY,
	epsSpan: Float = EPS_SPAN,
): CompactionResult<F> {
	if (!isDense) return CompactionResult.Reduced(this)
	var working = this
	var axisIndex = 0
	while (axisIndex < working.axes.size) {
		if (working.axes.size > 1 && axisSpansRange(working.axes[axisIndex]) && working.isConstantAlong(axisIndex, interpolator)) {
			working = working.withAxisDropped(axisIndex)
		} else {
			axisIndex++
		}
	}
	if (working.axes.size == 1 && axisSpansRange(working.axes[0]) && working.isConstantAlong(0, interpolator)) {
		val soleForm = working.cells.firstOrNull()?.form ?: return CompactionResult.Reduced(working)
		return CompactionResult.Constant(soleForm)
	}
	if (working.axes.isEmpty()) {
		val soleForm = working.cells.firstOrNull()?.form ?: return CompactionResult.Reduced(working)
		return CompactionResult.Constant(soleForm)
	}
	if (isFlag) return CompactionResult.Reduced(working)
	return CompactionResult.Reduced(working.withVerifiedInteriorKeyDrops(interpolator, epsKey, epsSpan))
}

/**
 * Finds redundant interior key indices across a dense multi-axis grid while verifying exact
 * round-trip interpolation. Returns per-axis keep masks, or null when no key can be dropped.
 */
public fun <F> compactDenseGridKeys(
	keys: List<FloatArray>,
	strides: IntArray,
	forms: Array<Any?>,
	interpolate: (F, F, Float) -> F,
	isExactlyEqual: (F, F) -> Boolean,
	epsKey: Float = EPS_KEY,
	epsSpan: Float = EPS_SPAN,
): List<BooleanArray>? {
	val dense = DenseKeyforms<F>(keys, strides, forms, epsKey, epsSpan)
	val mustKeep = keys.map { BooleanArray(it.size) }
	while (true) {
		val kept = dense.greedyKeptKeys(interpolate, isExactlyEqual, mustKeep)
		if (kept.all { mask -> mask.all { it } }) return null
		val restored = dense.restoredForms(kept, interpolate)
		when (dense.keepMismatchedKeys(restored, kept, mustKeep, isExactlyEqual)) {
			Verification.Restored -> return kept
			Verification.Retry -> continue
			Verification.Stuck -> return null
		}
	}
}

private enum class Verification { Restored, Retry, Stuck }

private class DenseKeyforms<F>(
	private val keys: List<FloatArray>,
	private val strides: IntArray,
	private val forms: Array<Any?>,
	private val epsKey: Float,
	private val epsSpan: Float,
) {
	fun greedyKeptKeys(
		interpolate: (F, F, Float) -> F,
		isExactlyEqual: (F, F) -> Boolean,
		mustKeep: List<BooleanArray>,
	): List<BooleanArray> {
		val kept = keys.map { axisKeys -> BooleanArray(axisKeys.size) { true } }
		for (axisIndex in keys.indices) {
			val axisKeys = keys[axisIndex]
			if (axisKeys.size < 3) continue
			val starts = lineStarts(axisIndex, List(keys.size) { other -> if (other < axisIndex) kept[other] else null })
			var lowerKeyIndex = 0
			for (keyIndex in 1 until axisKeys.size - 1) {
				if (!mustKeep[axisIndex][keyIndex] && isPlateau(axisIndex, starts, lowerKeyIndex, keyIndex, interpolate, isExactlyEqual)) {
					kept[axisIndex][keyIndex] = false
				} else {
					lowerKeyIndex = keyIndex
				}
			}
		}
		return kept
	}

	fun restoredForms(kept: List<BooleanArray>, interpolate: (F, F, Float) -> F): Array<Any?> {
		val restored = arrayOfNulls<Any?>(forms.size)
		forEachCell { linearIndex, coordinate ->
			if (coordinate.indices.all { axisIndex -> kept[axisIndex][coordinate[axisIndex]] }) {
				restored[linearIndex] = forms[linearIndex]
			}
		}
		val present = kept.map { it.copyOf() }
		for (axisIndex in keys.indices) {
			val axisKeys = keys[axisIndex]
			val axisPresent = present[axisIndex]
			if (axisPresent.all { it }) continue
			val starts = lineStarts(axisIndex, present)
			val stride = strides[axisIndex]
			for (keyIndex in axisKeys.indices) {
				if (axisPresent[keyIndex]) continue
				val keyValue = axisKeys[keyIndex]
				val lowerKeyIndex = (keyIndex - 1 downTo 0).first { axisPresent[it] }
				val upperKeyIndex = (keyIndex + 1 until axisKeys.size).first { axisPresent[it] }
				val lowerKey = axisKeys[lowerKeyIndex]
				val upperKey = axisKeys[upperKeyIndex]
				if (abs(lowerKey - keyValue) < epsKey || abs(upperKey - keyValue) < epsKey) continue
				if (keyValue - lowerKey < epsSpan || upperKey - keyValue < epsSpan) continue
				val span = upperKey - lowerKey
				val fraction = if (span >= epsSpan) (keyValue - lowerKey) / span else 0f
				for (start in starts) {
					val lowerForm = restored.formAt(start + lowerKeyIndex * stride) ?: continue
					val upperForm = restored.formAt(start + upperKeyIndex * stride) ?: continue
					restored[start + keyIndex * stride] = interpolate(lowerForm, upperForm, fraction)
				}
				axisPresent[keyIndex] = true
			}
		}
		return restored
	}

	fun keepMismatchedKeys(
		restored: Array<Any?>,
		kept: List<BooleanArray>,
		mustKeep: List<BooleanArray>,
		isExactlyEqual: (F, F) -> Boolean,
	): Verification {
		var mismatched = false
		var keptADroppedKey = false
		forEachCell { linearIndex, coordinate ->
			val restoredForm = restored.formAt(linearIndex)
			if (restoredForm == null || !isExactlyEqual(restoredForm, forms.formAt(linearIndex)!!)) {
				mismatched = true
				for (axisIndex in coordinate.indices) {
					val keyIndex = coordinate[axisIndex]
					if (!mustKeep[axisIndex][keyIndex]) {
						mustKeep[axisIndex][keyIndex] = true
						keptADroppedKey = keptADroppedKey || !kept[axisIndex][keyIndex]
					}
				}
			}
		}
		return when {
			!mismatched -> Verification.Restored
			keptADroppedKey -> Verification.Retry
			else -> Verification.Stuck
		}
	}

	private fun isPlateau(
		axisIndex: Int,
		starts: IntArray,
		lowerKeyIndex: Int,
		keyIndex: Int,
		interpolate: (F, F, Float) -> F,
		isExactlyEqual: (F, F) -> Boolean,
	): Boolean {
		val axisKeys = keys[axisIndex]
		val upperKeyIndex = keyIndex + 1
		val span = axisKeys[upperKeyIndex] - axisKeys[lowerKeyIndex]
		if (span < epsSpan) return false
		val fraction = (axisKeys[keyIndex] - axisKeys[lowerKeyIndex]) / span
		val stride = strides[axisIndex]
		for (start in starts) {
			val form = forms.formAt(start + keyIndex * stride)!!
			val lowerForm = forms.formAt(start + lowerKeyIndex * stride)!!
			val upperForm = forms.formAt(start + upperKeyIndex * stride)!!
			if (!isExactlyEqual(lowerForm, form) ||
				!isExactlyEqual(upperForm, form) ||
				!isExactlyEqual(interpolate(lowerForm, upperForm, fraction), form)
			) {
				return false
			}
		}
		return true
	}

	private fun lineStarts(axisIndex: Int, allowed: List<BooleanArray?>): IntArray {
		var starts = intArrayOf(0)
		for (otherAxis in keys.indices) {
			if (otherAxis == axisIndex) continue
			val mask = allowed[otherAxis]
			val keyIndices = keys[otherAxis].indices.filter { mask == null || mask[it] }
			val next = IntArray(starts.size * keyIndices.size)
			var writeIndex = 0
			for (keyIndex in keyIndices) {
				val offset = keyIndex * strides[otherAxis]
				for (start in starts) {
					next[writeIndex++] = start + offset
				}
			}
			starts = next
		}
		return starts
	}

	private inline fun forEachCell(action: (Int, IntArray) -> Unit) {
		val coordinate = IntArray(keys.size)
		for (linearIndex in forms.indices) {
			action(linearIndex, coordinate)
			var axisIndex = 0
			while (axisIndex < coordinate.size) {
				coordinate[axisIndex]++
				if (coordinate[axisIndex] < keys[axisIndex].size) break
				coordinate[axisIndex] = 0
				axisIndex++
			}
		}
	}

	@Suppress("UNCHECKED_CAST")
	private fun Array<Any?>.formAt(linearIndex: Int): F? = this[linearIndex] as F?
}

private fun <F> KeyGrid<F>.withVerifiedInteriorKeyDrops(
	interpolator: FormInterpolator<F>,
	epsKey: Float,
	epsSpan: Float,
): KeyGrid<F> {
	if (axes.distinctBy { it.parameter }.size != axes.size || axes.any { !it.keys.shared().isStrictlyAscending() }) {
		return this
	}
	val forms = arrayOfNulls<Any?>(cells.size)
	for (cell in cells) {
		forms[linearIndexOf(cell.coordinate)] = cell.form
	}
	val kept = compactDenseGridKeys(
		keys = axes.map { it.keys.shared() },
		strides = strides(),
		forms = forms,
		interpolate = interpolator::interpolate,
		isExactlyEqual = interpolator::isExactlyEqual,
		epsKey = epsKey,
		epsSpan = epsSpan,
	) ?: return this
	return withOnlyKeptKeys(kept)
}

private fun FloatArray.isStrictlyAscending(): Boolean = (0 until size - 1).all { this[it] < this[it + 1] }

private fun <F> KeyGrid<F>.withOnlyKeptKeys(kept: List<BooleanArray>): KeyGrid<F> {
	val newKeyIndex = kept.map { mask ->
		var nextIndex = 0
		IntArray(mask.size) { keyIndex -> if (mask[keyIndex]) nextIndex++ else -1 }
	}
	val newAxes = axes.mapIndexed { axisIndex, axis ->
		val src = axis.keys.shared()
		val filtered = src.filterIndexed { keyIndex, _ -> kept[axisIndex][keyIndex] }.toFloatArray()
		KeyAxis(axis.parameter, Floats.wrap(filtered))
	}
	val newCells = cells.mapNotNull { cell ->
		val coordinate = IntArray(cell.coordinate.size) { axisIndex -> newKeyIndex[axisIndex][cell.coordinate[axisIndex]] }
		when {
			coordinate.any { it < 0 } -> null
			coordinate.contentEquals(cell.coordinate.shared()) -> cell
			else -> KeyCell(Ints.wrap(coordinate), cell.form)
		}
	}
	return KeyGrid(newAxes, newCells)
}

private fun <F> KeyGrid<F>.isConstantAlong(axisIndex: Int, interpolator: FormInterpolator<F>): Boolean {
	val keyCount = axes[axisIndex].keys.size
	if (keyCount <= 1) return true
	val formByIndex = cells.associate { cell -> linearIndexOf(cell.coordinate) to cell.form }
	for (cell in cells) {
		if (cell.coordinate[axisIndex] == 0) continue
		val baseCoordinate = cell.coordinate.toArray().also { it[axisIndex] = 0 }
		val baseForm = formByIndex[linearIndexOf(baseCoordinate)] ?: return false
		if (!interpolator.isExactlyEqual(baseForm, cell.form)) return false
	}
	return true
}

private fun <F> KeyGrid<F>.withAxisDropped(axisIndex: Int): KeyGrid<F> {
	val newAxes = axes.filterIndexed { index, _ -> index != axisIndex }
	val newCells = cells
		.filter { it.coordinate[axisIndex] == 0 }
		.map { KeyCell(it.coordinate.withElementRemoved(axisIndex), it.form) }
	return KeyGrid(newAxes, newCells)
}

/** The result of collapsing an axis out of an owner's [Channels]. */
public class CollapsedChannels(
	public val channels: Channels,
	public val lifted: Map<Channel, ChannelValue>,
)

/**
 * Every channel track with [parameter] collapsed out, lifting the kept slice's value of any track
 * that drops entirely into [CollapsedChannels.lifted].
 */
public fun Channels.withAxisCollapsedLifting(parameter: String, keepKeyValue: Float): CollapsedChannels {
	var changed = false
	val scrubbed = LinkedHashMap<Channel, KeyGrid<ChannelValue>>(size)
	val lifted = LinkedHashMap<Channel, ChannelValue>()
	for ((channel, grid) in this) {
		if (grid.axisIndexOf(parameter) < 0) {
			scrubbed[channel] = grid
			continue
		}
		val collapsed = grid.withAxisCollapsedRetainingConstant(parameter, keepKeyValue, ChannelValueInterpolator)
		if (collapsed === grid) {
			scrubbed[channel] = grid
			continue
		}
		changed = true
		if (collapsed.axes.isNotEmpty()) {
			scrubbed[channel] = collapsed
		} else {
			collapsed.cells.firstOrNull()?.form?.let { lifted[channel] = it }
		}
	}
	return if (changed) CollapsedChannels(scrubbed, lifted) else CollapsedChannels(this, emptyMap())
}

public fun Map<Channel, ChannelValue>.scalarOr(channel: Channel, fallback: Float): Float =
	(this[channel] as? ChannelValue.Scalar)?.value ?: fallback

public fun Map<Channel, ChannelValue>.colorOr(channel: Channel, fallback: Rgb): Rgb =
	(this[channel] as? ChannelValue.Color)?.color ?: fallback

public fun Map<Channel, ChannelValue>.flagOr(channel: Channel, fallback: Boolean): Boolean =
	(this[channel] as? ChannelValue.Flag)?.value ?: fallback

public fun Map<Channel, ChannelValue>.integralDrawOrderOrNull(): Int? {
	val lifted = (this[Channel.DRAW_ORDER] as? ChannelValue.Scalar) ?: return null
	return lifted.value.toInt().takeIf { candidate -> candidate.toFloat() == lifted.value }
}

public fun Map<Channel, ChannelValue>.hasFractionalDrawOrder(): Boolean =
	this[Channel.DRAW_ORDER] is ChannelValue.Scalar && integralDrawOrderOrNull() == null

private fun distinctSortedKeys(candidates: FloatArray, epsKey: Float = EPS_KEY): FloatArray {
	val sorted = candidates.sortedArray()
	val kept = ArrayList<Float>(sorted.size)
	for (candidate in sorted) {
		if (kept.isEmpty() || abs(kept.last() - candidate) >= epsKey) {
			kept.add(candidate)
		}
	}
	return kept.toFloatArray()
}

private fun spansStayResolvable(existingKeys: FloatArray, keyValue: Float, insertPosition: Int, epsSpan: Float = EPS_SPAN): Boolean {
	if (insertPosition > 0 && keyValue - existingKeys[insertPosition - 1] < epsSpan) return false
	if (insertPosition < existingKeys.size && existingKeys[insertPosition] - keyValue < epsSpan) return false
	return true
}

private fun nearestKeyIndex(keys: FloatArray, value: Float): Int {
	if (keys.isEmpty()) return 0
	var bestIndex = 0
	var bestDistance = abs(keys[0] - value)
	for (keyIndex in 1 until keys.size) {
		val distance = abs(keys[keyIndex] - value)
		if (distance < bestDistance) {
			bestDistance = distance
			bestIndex = keyIndex
		}
	}
	return bestIndex
}

private fun Ints.withElementRemoved(removeIndex: Int): Ints {
	val result = IntArray(size - 1)
	var writeIndex = 0
	for (readIndex in 0 until size) {
		if (readIndex != removeIndex) {
			result[writeIndex++] = this[readIndex]
		}
	}
	return Ints.wrap(result)
}

private fun appendCoord(coord: Ints, trailing: Int): Ints {
	val out = IntArray(coord.size + 1)
	coord.shared().copyInto(out)
	out[coord.size] = trailing
	return Ints.wrap(out)
}
