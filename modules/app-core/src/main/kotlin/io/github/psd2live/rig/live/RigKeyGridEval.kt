/**
 * Compiled keyform grid headers, scalar/color/flag channel samplers, blend limits,
 * and warp/rotation math helpers for zero-allocation live evaluation.
 */
package io.github.psd2live.rig.live

import io.github.psd2live.format.eval.DEFORM_PI_F
import io.github.psd2live.format.eval.evalBlendBracket
import io.github.psd2live.format.eval.evalPiecewiseLimit
import io.github.psd2live.format.eval.warpApply as kernelWarpApply
import io.github.psd2live.format.model.BlendLimit
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.KeyGrid
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

const val EPS_KEY: Float = 1e-5f
const val EPS_SPAN: Float = 1.5e-5f
const val PI_F: Float = DEFORM_PI_F
private const val DIRECT_INDEX_LIMIT: Int = 4096

fun screenCompose(a: Float, b: Float): Float = a + b - a * b

/**
 * Pre-compiled keyform grid topology supporting zero-allocation multilinear corner resolution.
 *
 * Cell lookup uses a direct `IntArray` table when the cartesian grid cardinality is at most
 * [DIRECT_INDEX_LIMIT], falling back to binary search over sorted linear indices for sparse large grids.
 */
class CompiledKeyGridHeader(
	val axisParamSlots: IntArray,
	val axisKeys: Array<FloatArray>,
	val axisStrides: IntArray,
	val maxCorners: Int,
	private val directCellSlots: IntArray?,
	private val sortedLinearIndices: IntArray?,
	private val sortedCellSlots: IntArray?,
) {
	val axisCount: Int get() = axisParamSlots.size

	fun lookupCellSlot(linearIndex: Int): Int {
		val direct = directCellSlots
		if (direct != null) {
			return if (linearIndex in direct.indices) direct[linearIndex] else -1
		}
		val keys = sortedLinearIndices ?: return -1
		val pos = keys.binarySearch(linearIndex)
		return if (pos >= 0) sortedCellSlots!![pos] else -1
	}

	/**
	 * Resolves active corners for [paramValues] into [cornerIndicesOut] and [cornerWeightsOut].
	 * Returns the number of corners (`>= 1`), or `0` when any axis falls outside its key range.
	 */
	fun resolveCorners(
		paramValues: FloatArray,
		cornerIndicesOut: IntArray,
		cornerWeightsOut: FloatArray,
	): Int {
		cornerIndicesOut[0] = 0
		cornerWeightsOut[0] = 1f
		var cornerCount = 1

		for (axisIndex in axisParamSlots.indices) {
			val slot = axisParamSlots[axisIndex]
			val value = if (slot in paramValues.indices) paramValues[slot] else 0f
			val keys = axisKeys[axisIndex]
			val keyCount = keys.size

			var bracketIndex = 0
			var fraction = 0f

			if (keyCount == 1) {
				if (value <= keys[0] - EPS_KEY || value >= keys[0] + EPS_KEY) {
					return 0
				}
			} else if (keyCount > 1) {
				if (value < keys[0] - EPS_KEY || value >= keys[keyCount - 1] + EPS_KEY) {
					return 0
				}
				if (value >= keys[0] + EPS_KEY) {
					var hi = 1
					while (hi < keyCount && keys[hi] + EPS_KEY <= value) {
						hi++
					}
					if (value <= keys[hi] - EPS_KEY) {
						val span = keys[hi] - keys[hi - 1]
						bracketIndex = hi - 1
						fraction = if (span >= EPS_SPAN) (value - keys[hi - 1]) / span else 0f
					} else {
						bracketIndex = hi
					}
				}
			}

			val stride = axisStrides[axisIndex]
			if (fraction > 0f) {
				val loOffset = bracketIndex * stride
				val hiOffset = (bracketIndex + 1) * stride
				val loWeight = 1f - fraction
				val hiWeight = fraction
				for (i in cornerCount - 1 downTo 0) {
					val baseIdx = cornerIndicesOut[i]
					val baseWeight = cornerWeightsOut[i]
					cornerIndicesOut[i * 2 + 1] = baseIdx + hiOffset
					cornerWeightsOut[i * 2 + 1] = baseWeight * hiWeight
					cornerIndicesOut[i * 2] = baseIdx + loOffset
					cornerWeightsOut[i * 2] = baseWeight * loWeight
				}
				cornerCount *= 2
			} else if (bracketIndex != 0) {
				val offset = bracketIndex * stride
				for (i in 0 until cornerCount) {
					cornerIndicesOut[i] += offset
				}
			}
		}

		return cornerCount
	}

	companion object {
		fun <F> compile(
			grid: KeyGrid<F>,
			slots: ParameterSlotTable,
			boundParamMask: BooleanArray?,
		): CompiledKeyGridHeader {
			val axes = grid.axes
			val axisCount = axes.size
			val axisParamSlots = IntArray(axisCount)
			val axisKeys = Array(axisCount) { FloatArray(0) }
			val axisStrides = IntArray(axisCount)

			var stride = 1
			var totalCapacity = 1L
			for (i in 0 until axisCount) {
				val axis = axes[i]
				val paramSlot = slots.slotOf(axis.parameter)
				axisParamSlots[i] = paramSlot
				if (paramSlot >= 0 && boundParamMask != null) {
					boundParamMask[paramSlot] = true
				}
				val keys = axis.keys.shared()
				axisKeys[i] = keys
				axisStrides[i] = stride
				val kLen = keys.size.coerceAtLeast(1)
				stride *= kLen
				totalCapacity = (totalCapacity * kLen).coerceAtMost(Int.MAX_VALUE.toLong())
			}

			val maxCorners = if (axisCount >= 30) Int.MAX_VALUE else (1 shl axisCount)
			val cells = grid.cells
			val cellLinear = IntArray(cells.size)
			for (c in cells.indices) {
				val coord = cells[c].coordinate.shared()
				var linear = 0
				val limit = minOf(axisCount, coord.size)
				for (a in 0 until limit) {
					linear += coord[a] * axisStrides[a]
				}
				cellLinear[c] = linear
			}

			return if (totalCapacity <= DIRECT_INDEX_LIMIT) {
				val direct = IntArray(totalCapacity.toInt()) { -1 }
				for (c in cells.indices) {
					val lin = cellLinear[c]
					if (lin in direct.indices) {
						direct[lin] = c
					}
				}
				CompiledKeyGridHeader(axisParamSlots, axisKeys, axisStrides, maxCorners, direct, null, null)
			} else {
				val order = Array(cells.size) { it }
				order.sortWith { a, b -> cellLinear[a].compareTo(cellLinear[b]) }
				val sortedLin = IntArray(cells.size) { cellLinear[order[it]] }
				val sortedSlots = IntArray(cells.size) { order[it] }
				CompiledKeyGridHeader(axisParamSlots, axisKeys, axisStrides, maxCorners, null, sortedLin, sortedSlots)
			}
		}
	}
}

class CompiledScalarChannel(
	val header: CompiledKeyGridHeader,
	val values: FloatArray,
) {
	fun sampleOrNaN(
		paramValues: FloatArray,
		cornerIndices: IntArray,
		cornerWeights: FloatArray,
	): Float {
		val cornerCount = header.resolveCorners(paramValues, cornerIndices, cornerWeights)
		if (cornerCount == 0) return Float.NaN
		var total = 0f
		var contributed = false
		for (i in 0 until cornerCount) {
			val cellSlot = header.lookupCellSlot(cornerIndices[i])
			if (cellSlot < 0) continue
			val v = values[cellSlot]
			if (v.isNaN()) continue
			contributed = true
			total += cornerWeights[i] * v
		}
		return if (contributed) total else Float.NaN
	}

	fun sampleOrStatic(
		staticValue: Float,
		paramValues: FloatArray,
		cornerIndices: IntArray,
		cornerWeights: FloatArray,
	): Float {
		val sampled = sampleOrNaN(paramValues, cornerIndices, cornerWeights)
		return if (sampled.isNaN()) staticValue else sampled
	}

	companion object {
		fun compile(
			grid: KeyGrid<ChannelValue>?,
			slots: ParameterSlotTable,
			boundParamMask: BooleanArray?,
		): CompiledScalarChannel? {
			if (grid == null) return null
			val header = CompiledKeyGridHeader.compile(grid, slots, boundParamMask)
			val values = FloatArray(grid.cells.size) { i ->
				(grid.cells[i].form as? ChannelValue.Scalar)?.value ?: Float.NaN
			}
			return CompiledScalarChannel(header, values)
		}
	}
}

class CompiledColorChannel(
	val header: CompiledKeyGridHeader,
	val red: FloatArray,
	val green: FloatArray,
	val blue: FloatArray,
	val valid: BooleanArray,
) {
	fun sampleInto(
		staticR: Float,
		staticG: Float,
		staticB: Float,
		paramValues: FloatArray,
		cornerIndices: IntArray,
		cornerWeights: FloatArray,
		out: FloatArray,
		outOffset: Int,
	) {
		val cornerCount = header.resolveCorners(paramValues, cornerIndices, cornerWeights)
		if (cornerCount == 0) {
			out[outOffset] = staticR
			out[outOffset + 1] = staticG
			out[outOffset + 2] = staticB
			return
		}
		var r = 0f
		var g = 0f
		var b = 0f
		var contributed = false
		for (i in 0 until cornerCount) {
			val cellSlot = header.lookupCellSlot(cornerIndices[i])
			if (cellSlot < 0 || !valid[cellSlot]) continue
			val w = cornerWeights[i]
			contributed = true
			r += w * red[cellSlot]
			g += w * green[cellSlot]
			b += w * blue[cellSlot]
		}
		if (contributed) {
			out[outOffset] = r
			out[outOffset + 1] = g
			out[outOffset + 2] = b
		} else {
			out[outOffset] = staticR
			out[outOffset + 1] = staticG
			out[outOffset + 2] = staticB
		}
	}

	companion object {
		fun compile(
			grid: KeyGrid<ChannelValue>?,
			slots: ParameterSlotTable,
			boundParamMask: BooleanArray?,
		): CompiledColorChannel? {
			if (grid == null) return null
			val header = CompiledKeyGridHeader.compile(grid, slots, boundParamMask)
			val n = grid.cells.size
			val red = FloatArray(n)
			val green = FloatArray(n)
			val blue = FloatArray(n)
			val valid = BooleanArray(n)
			for (i in 0 until n) {
				val c = (grid.cells[i].form as? ChannelValue.Color)?.color
				if (c != null) {
					valid[i] = true
					red[i] = c.red
					green[i] = c.green
					blue[i] = c.blue
				}
			}
			return CompiledColorChannel(header, red, green, blue, valid)
		}
	}
}

class CompiledFlagChannel(
	val header: CompiledKeyGridHeader,
	val flags: BooleanArray,
	val valid: BooleanArray,
) {
	fun sampleOrStatic(
		staticValue: Boolean,
		paramValues: FloatArray,
		cornerIndices: IntArray,
		cornerWeights: FloatArray,
	): Boolean {
		val cornerCount = header.resolveCorners(paramValues, cornerIndices, cornerWeights)
		if (cornerCount == 0) return staticValue
		val cellSlot = header.lookupCellSlot(cornerIndices[0])
		if (cellSlot < 0 || !valid[cellSlot]) return staticValue
		return flags[cellSlot]
	}

	companion object {
		fun compile(
			grid: KeyGrid<ChannelValue>?,
			slots: ParameterSlotTable,
			boundParamMask: BooleanArray?,
		): CompiledFlagChannel? {
			if (grid == null) return null
			val header = CompiledKeyGridHeader.compile(grid, slots, boundParamMask)
			val n = grid.cells.size
			val flags = BooleanArray(n)
			val valid = BooleanArray(n)
			for (i in 0 until n) {
				val f = (grid.cells[i].form as? ChannelValue.Flag)?.value
				if (f != null) {
					valid[i] = true
					flags[i] = f
				}
			}
			return CompiledFlagChannel(header, flags, valid)
		}
	}
}

class CompiledBlendLimit(
	val paramSlot: Int,
	val values: FloatArray,
	val weights: FloatArray,
) {
	fun evaluate(paramValues: FloatArray): Float {
		val value = if (paramSlot in paramValues.indices) paramValues[paramSlot] else 0f
		return evalPiecewiseLimit(values.size, { values[it] }, { weights[it] }, value)
	}

	companion object {
		fun compileAll(
			limits: List<BlendLimit>,
			slots: ParameterSlotTable,
			boundParamMask: BooleanArray?,
		): Array<CompiledBlendLimit> {
			if (limits.isEmpty()) return EMPTY_LIMITS
			return Array(limits.size) { idx ->
				val limit = limits[idx]
				val slot = slots.slotOf(limit.parameter)
				if (slot >= 0 && boundParamMask != null) {
					boundParamMask[slot] = true
				}
				val pts = limit.points
				CompiledBlendLimit(
					paramSlot = slot,
					values = FloatArray(pts.size) { pts[it].value },
					weights = FloatArray(pts.size) { pts[it].weight },
				)
			}
		}

		val EMPTY_LIMITS = emptyArray<CompiledBlendLimit>()
	}
}

fun evaluateLimitMultiplier(limits: Array<CompiledBlendLimit>, paramValues: FloatArray): Float {
	var multiplier = 1f
	for (i in limits.indices) {
		val capped = limits[i].evaluate(paramValues)
		if (capped < multiplier) multiplier = capped
	}
	return multiplier
}

fun resolveActiveBlendKeys(
	paramSlot: Int,
	keys: FloatArray,
	neutralIndex: Int,
	limitMultiplier: Float,
	paramValues: FloatArray,
	outKeyIndices: IntArray,
	outWeights: FloatArray,
): Int {
	val value = if (paramSlot in paramValues.indices) paramValues[paramSlot] else 0f
	var count = 0
	evalBlendBracket(keys.size, { keys[it] }, neutralIndex, value, limitMultiplier) { keyIndex, weight ->
		outKeyIndices[count] = keyIndex
		outWeights[count] = weight
		count++
	}
	return count
}

fun warpApply(
	cp: FloatArray,
	cpOffset: Int,
	cols: Int,
	rows: Int,
	bilinear: Boolean,
	u: Float,
	v: Float,
	out: FloatArray,
	outIndex: Int,
) {
	kernelWarpApply(cp, cols, rows, bilinear, u, v, out, outIndex, cpOffset)
}

fun writeRotationXform(
	angleDegrees: Float,
	scale: Float,
	flipX: Boolean,
	flipY: Boolean,
	ox: Float,
	oy: Float,
	outC12: FloatArray,
	outC13: FloatArray,
	outC14: FloatArray,
	outC15: FloatArray,
	outOx: FloatArray,
	outOy: FloatArray,
	index: Int,
) {
	val radians = (angleDegrees * PI_F / 180f).toDouble()
	val sn = sin(radians).toFloat()
	val cs = cos(radians).toFloat()
	val fx = if (flipX) -1f else 1f
	val fy = if (flipY) -1f else 1f
	outC12[index] = cs * scale * fx
	outC13[index] = fy * cs * scale
	outC14[index] = fx * scale * sn
	outC15[index] = -sn * scale * fy
	outOx[index] = ox
	outOy[index] = oy
}

fun atan2f(y: Float, x: Float): Float = atan2(y.toDouble(), x.toDouble()).toFloat()
