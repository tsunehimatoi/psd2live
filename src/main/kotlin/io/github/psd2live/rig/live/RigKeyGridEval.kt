package io.github.psd2live.rig.live

import io.github.psd2live.format.model.BlendLimit
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.KeyGrid
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

internal const val EPS_KEY: Float = 0.001f
internal const val EPS_SPAN: Float = 0.0015f
internal const val PI_F: Float = 3.1415927f
private const val DIRECT_INDEX_LIMIT: Int = 4096

internal fun screenCompose(a: Float, b: Float): Float = a + b - a * b

/**
 * Pre-compiled keyform grid topology supporting zero-allocation multilinear corner resolution.
 *
 * Cell lookup uses a direct `IntArray` table when the cartesian grid cardinality is at most
 * [DIRECT_INDEX_LIMIT], falling back to binary search over sorted linear indices for sparse large grids.
 */
internal class CompiledKeyGridHeader(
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

internal class CompiledScalarChannel(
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

internal class CompiledColorChannel(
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

internal class CompiledFlagChannel(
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

internal class CompiledBlendLimit(
	val paramSlot: Int,
	val values: FloatArray,
	val weights: FloatArray,
) {
	fun evaluate(paramValues: FloatArray): Float {
		val count = values.size
		if (count == 0) return 1f
		val value = if (paramSlot in paramValues.indices) paramValues[paramSlot] else 0f
		if (value <= values[0]) return weights[0]
		if (value >= values[count - 1]) return weights[count - 1]
		var lo = 0
		while (lo + 1 < count && values[lo + 1] <= value) {
			lo++
		}
		val span = values[lo + 1] - values[lo]
		return if (span > 0f) {
			val fraction = (value - values[lo]) / span
			weights[lo] + fraction * (weights[lo + 1] - weights[lo])
		} else {
			weights[lo]
		}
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

internal fun evaluateLimitMultiplier(limits: Array<CompiledBlendLimit>, paramValues: FloatArray): Float {
	var multiplier = 1f
	for (i in limits.indices) {
		val capped = limits[i].evaluate(paramValues)
		if (capped < multiplier) multiplier = capped
	}
	return multiplier
}

internal fun resolveActiveBlendKeys(
	paramSlot: Int,
	keys: FloatArray,
	neutralIndex: Int,
	limitMultiplier: Float,
	paramValues: FloatArray,
	outKeyIndices: IntArray,
	outWeights: FloatArray,
): Int {
	if (limitMultiplier <= 0f || keys.size < 2) return 0
	val value = if (paramSlot in paramValues.indices) paramValues[paramSlot] else 0f
	var lo = 0
	while (lo + 1 < keys.size && keys[lo + 1] <= value) {
		lo++
	}
	val span = if (lo + 1 < keys.size) keys[lo + 1] - keys[lo] else 0f
	val fraction = when {
		value <= keys[0] -> 0f
		lo + 1 >= keys.size -> 0f
		span > 0f -> (value - keys[lo]) / span
		else -> 0f
	}
	var count = 0
	val lowerWeight = (1f - fraction) * limitMultiplier
	if (lo != neutralIndex && lowerWeight > 0f) {
		outKeyIndices[count] = lo
		outWeights[count] = lowerWeight
		count++
	}
	val upperWeight = fraction * limitMultiplier
	if (fraction > 0f && lo + 1 != neutralIndex && upperWeight > 0f) {
		outKeyIndices[count] = lo + 1
		outWeights[count] = upperWeight
		count++
	}
	return count
}

internal fun warpApply(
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
	if (u >= 0f && v >= 0f && u < 1f && v < 1f) {
		val pointsPerRow = cols + 1
		val gridU = cols * u
		val gridV = rows * v
		val cellU = gridU - gridU.toInt()
		val cellV = gridV - gridV.toInt()
		val cellIndex = gridV.toInt() * pointsPerRow + gridU.toInt()
		val p00 = cpOffset + cellIndex * 2
		val p10 = cpOffset + (cellIndex + 1) * 2
		val p01 = cpOffset + (cellIndex + pointsPerRow) * 2
		val p11 = cpOffset + (cellIndex + pointsPerRow + 1) * 2
		if (!bilinear) {
			if (cellU + cellV <= 1f) {
				out[outIndex] = cp[p10] * cellU + cp[p00] * (1f - cellU - cellV) + cp[p01] * cellV
				out[outIndex + 1] = (1f - cellU - cellV) * cp[p00 + 1] + cp[p10 + 1] * cellU + cp[p01 + 1] * cellV
			} else {
				val weight = (cellU - 1f) + cellV
				out[outIndex] = cp[p01] * (1f - cellU) + cp[p11] * weight + cp[p10] * (1f - cellV)
				out[outIndex + 1] = weight * cp[p11 + 1] + (1f - cellU) * cp[p01 + 1] + (1f - cellV) * cp[p10 + 1]
			}
		} else {
			val invCellV = 1f - cellV
			out[outIndex] = cp[p10] * cellU * invCellV + cp[p00] * (1f - cellU) * invCellV +
				cp[p01] * (1f - cellU) * cellV + cp[p11] * cellU * cellV
			out[outIndex + 1] = invCellV * cp[p10 + 1] * cellU + cp[p00 + 1] * (1f - cellU) * invCellV +
				(1f - cellU) * cp[p01 + 1] * cellV + cellU * cp[p11 + 1] * cellV
		}
		return
	}
	warpExtrap(cp, cpOffset, cols, rows, u, v, out, outIndex)
}

private fun warpExtrap(
	cp: FloatArray,
	cpOffset: Int,
	cols: Int,
	rows: Int,
	u: Float,
	v: Float,
	out: FloatArray,
	outIndex: Int,
) {
	val pointsPerRow = cols + 1
	val lastRowBase = rows * pointsPerRow
	val topLeftX = cp[cpOffset]
	val topLeftY = cp[cpOffset + 1]
	val topRightX = cp[cpOffset + cols * 2]
	val topRightY = cp[cpOffset + cols * 2 + 1]
	val botLeftX = cp[cpOffset + lastRowBase * 2]
	val botLeftY = cp[cpOffset + lastRowBase * 2 + 1]
	val botRightX = cp[cpOffset + (cols + lastRowBase) * 2]
	val botRightY = cp[cpOffset + (cols + lastRowBase) * 2 + 1]
	val gridU = cols * u
	val gridV = rows * v
	val dUx = ((botRightX - topLeftX) + (topRightX - botLeftX)) * 0.5f
	val dVx = ((botRightX - topLeftX) - (topRightX - botLeftX)) * 0.5f
	val dUy = ((botRightY - topLeftY) + (topRightY - botLeftY)) * 0.5f
	val dVy = ((botRightY - topLeftY) - (topRightY - botLeftY)) * 0.5f
	val originX = (topLeftX + topRightX + botLeftX + botRightX) * 0.25f - (botRightX - topLeftX) * 0.5f
	val originY = (topLeftY + topRightY + botLeftY + botRightY) * 0.25f - (botRightY - topLeftY) * 0.5f
	if (u <= -2f || u >= 3f || v <= -2f || v >= 3f) {
		out[outIndex] = dUx * u + originX + dVx * v
		out[outIndex + 1] = dVy * v + dUy * u + originY
		return
	}
	var blendU = 0f
	var blendV = 0f
	var corner0x = 0f
	var corner0y = 0f
	var corner1x = 0f
	var corner1y = 0f
	var corner2x = 0f
	var corner2y = 0f
	var corner3x = 0f
	var corner3y = 0f
	if (u <= 0f) {
		blendU = (u + 2f) * 0.5f
		corner3x = originX - 2f * dUx
		corner3y = originY - 2f * dUy
		if (v <= 0f) {
			corner2x = topLeftX
			corner2y = topLeftY
			blendV = (v + 2f) * 0.5f
			corner1x = originX - 2f * dVx
			corner0x = corner3x - 2f * dVx
			corner1y = originY - 2f * dVy
			corner0y = corner3y - 2f * dVy
		} else if (v < 1f) {
			var loIdx = gridV.toInt()
			val edgeHi: Float
			val hiIdx: Int
			if (rows == loIdx) {
				loIdx = rows - 1
				hiIdx = rows
				edgeHi = rows.toFloat()
			} else {
				hiIdx = loIdx + 1
				edgeHi = (loIdx + 1).toFloat()
			}
			blendV = gridV - loIdx
			val edgeLo = loIdx.toFloat() / rows
			corner1x = cp[cpOffset + loIdx * pointsPerRow * 2]
			corner1y = cp[cpOffset + loIdx * pointsPerRow * 2 + 1]
			corner2x = cp[cpOffset + hiIdx * pointsPerRow * 2]
			corner2y = cp[cpOffset + hiIdx * pointsPerRow * 2 + 1]
			corner0x = edgeLo * dVx + corner3x
			corner0y = edgeLo * dVy + corner3y
			corner3x = (edgeHi / rows) * dVx + corner3x
			corner3y = (edgeHi / rows) * dVy + corner3y
		} else {
			corner1x = botLeftX
			corner1y = botLeftY
			blendV = (v - 1f) * 0.5f
			corner0x = corner3x + dVx
			corner0y = corner3y + dVy
			corner3x = 3f * dVx + corner3x
			corner2x = 3f * dVx + originX
			corner3y = 3f * dVy + corner3y
			corner2y = 3f * dVy + originY
		}
	} else if (u < 1f) {
		if (v <= 0f) {
			var loIdx = gridU.toInt()
			val edgeX: Float
			val edgeY: Float
			val edgeHi: Float
			if (cols == loIdx) {
				loIdx = cols - 1
				edgeX = topRightX
				edgeY = topRightY
				edgeHi = cols.toFloat()
			} else {
				edgeX = cp[cpOffset + (loIdx + 1) * 2]
				edgeY = cp[cpOffset + (loIdx + 1) * 2 + 1]
				edgeHi = (loIdx + 1).toFloat()
			}
			corner2y = edgeY
			blendV = (v + 2f) * 0.5f
			blendU = gridU - loIdx
			val edgeLo = loIdx.toFloat() / cols
			corner3x = cp[cpOffset + loIdx * 2]
			corner3y = cp[cpOffset + loIdx * 2 + 1]
			corner2x = edgeX
			corner0x = (edgeLo * dUx + originX) - 2f * dVx
			corner0y = (edgeLo * dUy + originY) - 2f * dVy
			corner1x = ((edgeHi / cols) * dUx + originX) - 2f * dVx
			corner1y = ((edgeHi / cols) * dUy + originY) - 2f * dVy
		} else if (v >= 1f) {
			var loIdx = gridU.toInt()
			val edgeHi: Float
			val hiIdx: Int
			if (cols == loIdx) {
				loIdx = cols - 1
				hiIdx = cols
				edgeHi = cols.toFloat()
			} else {
				hiIdx = loIdx + 1
				edgeHi = (loIdx + 1).toFloat()
			}
			blendV = (v - 1f) * 0.5f
			blendU = gridU - loIdx
			val edgeLo = loIdx.toFloat() / cols
			corner0x = cp[cpOffset + (loIdx + lastRowBase) * 2]
			corner0y = cp[cpOffset + (loIdx + lastRowBase) * 2 + 1]
			corner1x = cp[cpOffset + (lastRowBase + hiIdx) * 2]
			corner1y = cp[cpOffset + (lastRowBase + hiIdx) * 2 + 1]
			corner2x = (edgeHi / cols) * dUx + originX + 3f * dVx
			corner3x = edgeLo * dUx + originX + 3f * dVx
			corner3y = edgeLo * dUy + originY + 3f * dVy
			corner2y = (edgeHi / cols) * dUy + originY + 3f * dVy
		} else {
			out[outIndex] = originX + dUx * u + dVx * v
			out[outIndex + 1] = originY + dVy * v + dUy * u
			return
		}
	} else {
		blendU = (u - 1f) * 0.5f
		corner2x = 3f * dUx + originX
		corner2y = 3f * dUy + originY
		if (v <= 0f) {
			corner3x = topRightX
			corner3y = topRightY
			blendV = (v + 2f) * 0.5f
			corner0x = (originX + dUx) - 2f * dVx
			corner1x = corner2x - 2f * dVx
			corner1y = corner2y - 2f * dVy
			corner0y = (originY + dUy) - 2f * dVy
		} else if (v < 1f) {
			var loIdx = gridV.toInt()
			val edgeHi: Float
			val hiIdx: Int
			if (rows == loIdx) {
				loIdx = rows - 1
				hiIdx = rows
				edgeHi = rows.toFloat()
			} else {
				hiIdx = loIdx + 1
				edgeHi = (loIdx + 1).toFloat()
			}
			blendV = gridV - loIdx
			corner0x = cp[cpOffset + (loIdx * pointsPerRow + cols) * 2]
			corner0y = cp[cpOffset + (loIdx * pointsPerRow + cols) * 2 + 1]
			corner3x = cp[cpOffset + (hiIdx * pointsPerRow + cols) * 2]
			corner3y = cp[cpOffset + (hiIdx * pointsPerRow + cols) * 2 + 1]
			val edgeLo = loIdx.toFloat() / rows
			corner1x = edgeLo * dVx + corner2x
			corner1y = edgeLo * dVy + corner2y
			corner2x = (edgeHi / rows) * dVx + corner2x
			corner2y = (edgeHi / rows) * dVy + corner2y
		} else {
			corner0x = botRightX
			corner0y = botRightY
			blendV = (v - 1f) * 0.5f
			corner1x = corner2x + dVx
			corner1y = corner2y + dVy
			corner3x = originX + dUx + 3f * dVx
			corner2x = 3f * dVx + corner2x
			corner3y = originY + dUy + 3f * dVy
			corner2y = 3f * dVy + corner2y
		}
	}
	if (blendU + blendV <= 1f) {
		out[outIndex] = (corner1x - corner0x) * blendU + corner0x + (corner3x - corner0x) * blendV
		out[outIndex + 1] = (corner1y - corner0y) * blendU + corner0y + (corner3y - corner0y) * blendV
	} else {
		out[outIndex] = (corner3x - corner2x) * (1f - blendU) + corner2x + (corner1x - corner2x) * (1f - blendV)
		out[outIndex + 1] = (1f - blendU) * (corner3y - corner2y) + corner2y + (1f - blendV) * (corner1y - corner2y)
	}
}

internal fun writeRotationXform(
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

internal fun wrapRadians(angle: Float): Float {
	var a = angle
	while (a > PI_F) a -= 2f * PI_F
	while (a < -PI_F) a += 2f * PI_F
	return a
}

internal fun atan2f(y: Float, x: Float): Float = atan2(y.toDouble(), x.toDouble()).toFloat()
