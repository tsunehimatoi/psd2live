/**
 * Shared deformation math kernels for parameter normalization, lattice warps, offset summation, bone skinning, and blend curves.
 */
package io.github.psd2live.format.eval

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/** Single-precision pi constant shared across deformation math kernels. */
public const val DEFORM_PI_F: Float = 3.1415927f

/**
 * Normalizes a raw parameter value into `[min, max]` (non-finite values fall back to [defaultValue]).
 * Repeating parameters wrap values into `[min, max)` via Euclidean modulo, matching the native runtime.
 */
public fun normalizeParameterScalar(
	min: Float,
	max: Float,
	defaultValue: Float,
	repeat: Boolean,
	raw: Float,
): Float {
	val lo = minOf(min, max)
	val hi = maxOf(min, max)
	val span = hi - lo
	if (span <= 0f) return lo
	val value = if (raw.isFinite()) raw else if (defaultValue.isFinite()) defaultValue else 0f
	if (repeat && (value < lo || value >= hi)) {
		return ((value - lo).mod(span)) + lo
	}
	return value.coerceIn(lo, hi)
}

/**
 * Moves vertices from rest by weighted offsets: `rest + Σ wᵢ·Δᵢ`, where the weights add up to 1.
 *
 * A rest and its offsets can be thousands of pixels large while the place they add up to is a lattice coordinate
 * within 0..1: rigs imported from `.cmo3` rest in canvas pixels under a warp too. Added one by one, they would leave
 * the rounding of those pixels on the coordinate, and the warp scales it up to a pixel. So the sum is taken around the
 * first offsets, `(rest + Δ₀) + Σ wᵢ·(Δᵢ - Δ₀)`: the pixels cancel before anything is weighted. The native runtime
 * sums the same way.
 *
 * One instance can serve many sums, each from [start] to [finish].
 */
public class OffsetSum {
	private var out: FloatArray = NONE
	private var size: Int = 0
	private var first: FloatArray? = null

	/** The weight of keys without offsets. They hold the vertices at rest, so this share of [first] does not count. */
	private var held: Float = 0f

	/** Begins a sum over the first [size] coordinates of [out], which hold the rest and will hold the result. */
	public fun start(out: FloatArray, size: Int = out.size): OffsetSum {
		this.out = out
		this.size = size
		first = null
		held = 0f
		return this
	}

	/** Adds a key's [offsets] by [weight]. Null or empty ones, and those of vertices past their end, are at rest. */
	public fun add(offsets: FloatArray?, weight: Float) {
		val out = out
		val around = first
		if (offsets == null || offsets.size < size) {
			held += weight
			if (offsets != null) for (k in offsets.indices) out[k] += weight * offsets[k]
		} else if (around == null) {
			first = offsets
			// Exactly 1 when every key has offsets, so no rounding of the weights reaches the pixels.
			val share = 1f - held
			held = 0f
			for (k in 0 until size) out[k] += share * offsets[k]
		} else {
			for (k in 0 until size) out[k] += weight * (offsets[k] - around[k])
		}
	}

	public fun finish() {
		val around = first ?: return
		val held = held
		if (held != 0f) for (k in 0 until size) out[k] -= held * around[k]
	}

	private companion object {
		val NONE = FloatArray(0)
	}
}

/**
 * In-grid lattice warp transform reading control points starting at [cpOffset]: maps `(u, v)`
 * inside `[0, 1)^2` through interleaved control points [cp] (`(cols + 1) * (rows + 1)` x,y pairs).
 * Returns false without writing when `(u, v)` is outside `[0, 1)^2`.
 */
public fun warpInGrid(
	cp: FloatArray,
	cols: Int,
	rows: Int,
	bilinear: Boolean,
	u: Float,
	v: Float,
	out: FloatArray,
	outIndex: Int,
	cpOffset: Int = 0,
): Boolean {
	if (u < 0f || v < 0f || u >= 1f || v >= 1f) return false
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
		out[outIndex] =
			cp[p10] * cellU * invCellV + cp[p00] * (1f - cellU) * invCellV + cp[p01] * (1f - cellU) * cellV + cp[p11] * cellU * cellV
		out[outIndex + 1] =
			invCellV * cp[p10 + 1] * cellU + cp[p00 + 1] * (1f - cellU) * invCellV + (1f - cellU) * cp[p01 + 1] * cellV + cellU * cp[p11 + 1] * cellV
	}
	return true
}

/** Out-of-grid lattice warp extrapolation for `(u, v)` outside `[0, 1)^2`, reading control points from [cpOffset]. */
public fun warpExtrap(
	cp: FloatArray,
	cols: Int,
	rows: Int,
	u: Float,
	v: Float,
	out: FloatArray,
	outIndex: Int,
	cpOffset: Int = 0,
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

/** Transforms `(u, v)` through lattice [cp] starting at [cpOffset], using [warpInGrid] inside `[0, 1)^2` and [warpExtrap] outside. */
public fun warpApply(
	cp: FloatArray,
	cols: Int,
	rows: Int,
	bilinear: Boolean,
	u: Float,
	v: Float,
	out: FloatArray,
	outIndex: Int,
	cpOffset: Int = 0,
) {
	if (!warpInGrid(cp, cols, rows, bilinear, u, v, out, outIndex, cpOffset)) {
		warpExtrap(cp, cols, rows, u, v, out, outIndex, cpOffset)
	}
}

/**
 * Probes the local rotation angle inherited from a parent transform at `(originX, originY)`.
 * Returns the angle offset in radians wrapped to `[-pi, pi]`, or `0f` if the parent mapping is collapsed.
 */
public fun probeInheritedAngleRadians(
	originX: Float,
	originY: Float,
	worldPosX: Float,
	worldPosY: Float,
	disp: Float,
	scratch: FloatArray,
	applyParent: (Float, Float, FloatArray, Int) -> Unit,
): Float {
	var dx = 0f
	var dy = 0f
	var found = false
	val epsX = 4f * Math.ulp(worldPosX)
	val epsY = 4f * Math.ulp(worldPosY)
	var probeScale = 1f
	var iteration = 0
	while (iteration < 10) {
		applyParent(originX, originY + disp * probeScale, scratch, 0)
		dx = scratch[0] - worldPosX
		dy = scratch[1] - worldPosY
		if (abs(dx) > epsX || abs(dy) > epsY) {
			found = true
			break
		}
		applyParent(originX, originY - disp * probeScale, scratch, 0)
		dx = worldPosX - scratch[0]
		dy = worldPosY - scratch[1]
		if (abs(dx) > epsX || abs(dy) > epsY) {
			found = true
			break
		}
		probeScale *= 0.1f
		iteration++
	}
	var inherited = if (!found) {
		0f
	} else {
		atan2(disp.toDouble(), 0.0).toFloat() - atan2(dy.toDouble(), dx.toDouble()).toFloat()
	}
	while (inherited > DEFORM_PI_F) inherited -= 2f * DEFORM_PI_F
	while (inherited < -DEFORM_PI_F) inherited += 2f * DEFORM_PI_F
	return inherited
}

/**
 * Per-bone skinning delta transform `S = T_posed * T_bind^-1` in pre-Y-flip canvas space,
 * carrying both 2D affine coefficients (for LBS) and 2D unit dual quaternion + uniform scale (for DQS).
 */
public class BoneSkinMatrix(
	public val a00: Float,
	public val a01: Float,
	public val a10: Float,
	public val a11: Float,
	public val tx: Float,
	public val ty: Float,
	public val rw: Float,
	public val rz: Float,
	public val dx: Float,
	public val dy: Float,
	public val scale: Float,
) {
	public fun applyAffine(x: Float, y: Float, out: FloatArray, outIndex: Int) {
		out[outIndex] = a00 * x + a01 * y + tx
		out[outIndex + 1] = a10 * x + a11 * y + ty
	}

	public companion object {
		public val Identity: BoneSkinMatrix = BoneSkinMatrix(
			a00 = 1f, a01 = 0f, a10 = 0f, a11 = 1f, tx = 0f, ty = 0f,
			rw = 1f, rz = 0f, dx = 0f, dy = 0f, scale = 1f,
		)

		/** Computes `T_posed * T_bind^-1` from two world affines `x' = c12*x + c15*y + ox, y' = c14*x + c13*y + oy`. */
		public fun fromWorldAffinePair(
			bindC12: Float,
			bindC13: Float,
			bindC14: Float,
			bindC15: Float,
			bindOx: Float,
			bindOy: Float,
			posedC12: Float,
			posedC13: Float,
			posedC14: Float,
			posedC15: Float,
			posedOx: Float,
			posedOy: Float,
		): BoneSkinMatrix {
			val det = bindC12 * bindC13 - bindC15 * bindC14
			if (abs(det) < 1e-12f) return Identity
			val invDet = 1f / det
			val inv00 = bindC13 * invDet
			val inv01 = -bindC15 * invDet
			val inv10 = -bindC14 * invDet
			val inv11 = bindC12 * invDet
			val invTx = -(inv00 * bindOx + inv01 * bindOy)
			val invTy = -(inv10 * bindOx + inv11 * bindOy)
			val a00 = posedC12 * inv00 + posedC15 * inv10
			val a01 = posedC12 * inv01 + posedC15 * inv11
			val a10 = posedC14 * inv00 + posedC13 * inv10
			val a11 = posedC14 * inv01 + posedC13 * inv11
			val tx = posedC12 * invTx + posedC15 * invTy + posedOx
			val ty = posedC14 * invTx + posedC13 * invTy + posedOy
			val scale = hypot(a00.toDouble(), a10.toDouble()).toFloat().let { if (it > 1e-8f) it else 1f }
			val half = atan2(a10.toDouble(), a00.toDouble()) * 0.5
			val rw = cos(half).toFloat()
			val rz = sin(half).toFloat()
			val dx = 0.5f * (tx * rw + ty * rz)
			val dy = 0.5f * (ty * rw - tx * rz)
			return BoneSkinMatrix(a00, a01, a10, a11, tx, ty, rw, rz, dx, dy, scale)
		}
	}
}

/** Lightweight bone-skin input binding fed to [applyBoneSkinLbs] / [applyBoneSkinDqs]. */
public class BoneSkinEntry(
	public val skin: BoneSkinMatrix,
	public val effectiveIntensity: Float,
	public val vertexIndices: IntArray,
	public val weights: FloatArray,
	public val isLbs: Boolean,
	public val isDqs: Boolean,
)

/** Applies 2D linear blend skinning in place to [world] (interleaved x,y). */
public fun applyBoneSkinLbs(world: FloatArray, vertexCount: Int, entries: List<BoneSkinEntry>) {
	val totalWeight = FloatArray(vertexCount)
	val accum = FloatArray(world.size)
	val scratch = FloatArray(2)
	for (entry in entries) {
		if (!entry.isLbs) continue
		val skin = entry.skin
		val phi = entry.effectiveIntensity
		val sparse = entry.vertexIndices
		val isSparse = sparse.isNotEmpty()
		val count = if (isSparse) sparse.size else vertexCount
		val weights = entry.weights
		for (i in 0 until count) {
			if (i >= weights.size) break
			val alpha = weights[i] * phi
			if (alpha == 0f) continue
			val v = if (isSparse) sparse[i] else i
			if (v < 0 || v >= vertexCount) continue
			val vx = v * 2
			skin.applyAffine(world[vx], world[vx + 1], scratch, 0)
			accum[vx] += alpha * scratch[0]
			accum[vx + 1] += alpha * scratch[1]
			totalWeight[v] += alpha
		}
	}
	for (v in 0 until vertexCount) {
		val w = totalWeight[v]
		if (w == 0f) continue
		val rem = 1f - w
		val vx = v * 2
		world[vx] = rem * world[vx] + accum[vx]
		world[vx + 1] = rem * world[vx + 1] + accum[vx + 1]
	}
}

/** Applies 2D dual-quaternion skinning (with overweight scale normalization) in place to [world]. */
public fun applyBoneSkinDqs(world: FloatArray, vertexCount: Int, entries: List<BoneSkinEntry>) {
	val totalWeight = FloatArray(vertexCount)
	val rwAcc = FloatArray(vertexCount)
	val rzAcc = FloatArray(vertexCount)
	val dxAcc = FloatArray(vertexCount)
	val dyAcc = FloatArray(vertexCount)
	val scaleAcc = FloatArray(vertexCount)
	val refRw = FloatArray(vertexCount)
	val refRz = FloatArray(vertexCount)
	val hasRef = BooleanArray(vertexCount)
	for (entry in entries) {
		if (!entry.isDqs && !entry.isLbs) continue
		val skin = entry.skin
		val phi = entry.effectiveIntensity
		val sparse = entry.vertexIndices
		val isSparse = sparse.isNotEmpty()
		val count = if (isSparse) sparse.size else vertexCount
		val weights = entry.weights
		for (i in 0 until count) {
			if (i >= weights.size) break
			val alpha = weights[i] * phi
			if (alpha == 0f) continue
			val v = if (isSparse) sparse[i] else i
			if (v < 0 || v >= vertexCount) continue
			var rw = skin.rw
			var rz = skin.rz
			var dx = skin.dx
			var dy = skin.dy
			if (!hasRef[v]) {
				refRw[v] = rw
				refRz[v] = rz
				hasRef[v] = true
			} else if (rw * refRw[v] + rz * refRz[v] < 0f) {
				rw = -rw
				rz = -rz
				dx = -dx
				dy = -dy
			}
			rwAcc[v] += alpha * rw
			rzAcc[v] += alpha * rz
			dxAcc[v] += alpha * dx
			dyAcc[v] += alpha * dy
			scaleAcc[v] += alpha * skin.scale
			totalWeight[v] += alpha
		}
	}
	for (v in 0 until vertexCount) {
		val wSum = totalWeight[v]
		if (wSum == 0f) continue
		var rw = rwAcc[v]
		var rz = rzAcc[v]
		var dx = dxAcc[v]
		var dy = dyAcc[v]
		var scale = scaleAcc[v]
		val rem = 1f - wSum
		if (rem > 1e-6f) {
			val sign = if (refRw[v] < 0f) -1f else 1f
			rw += rem * sign
			scale += rem
		} else if (wSum > 1f) {
			scale /= wSum
		}
		val norm = sqrt(rw * rw + rz * rz)
		if (norm < 1e-8f) continue
		val invNorm = 1f / norm
		rw *= invNorm
		rz *= invNorm
		dx *= invNorm
		dy *= invNorm
		val cosA = rw * rw - rz * rz
		val sinA = 2f * rw * rz
		val tx = 2f * (dx * rw - dy * rz)
		val ty = 2f * (dy * rw + dx * rz)
		val vx = v * 2
		val px = world[vx]
		val py = world[vx + 1]
		world[vx] = scale * (cosA * px - sinA * py) + tx
		world[vx + 1] = scale * (sinA * px + cosA * py) + ty
	}
}

/** Saturating linear blend-shape bracket evaluation (no snap epsilon; skips [neutralIndex]). */
public inline fun evalBlendBracket(
	keyCount: Int,
	keyAt: (Int) -> Float,
	neutralIndex: Int,
	value: Float,
	limitMultiplier: Float,
	emit: (keyIndex: Int, weight: Float) -> Unit,
) {
	if (limitMultiplier <= 0f || keyCount < 2) return
	var lowerKeyIndex = 0
	while (lowerKeyIndex + 1 < keyCount && keyAt(lowerKeyIndex + 1) <= value) {
		lowerKeyIndex++
	}
	val span = if (lowerKeyIndex + 1 < keyCount) keyAt(lowerKeyIndex + 1) - keyAt(lowerKeyIndex) else 0f
	val fraction = when {
		value <= keyAt(0) -> 0f
		lowerKeyIndex + 1 >= keyCount -> 0f
		span > 0f -> (value - keyAt(lowerKeyIndex)) / span
		else -> 0f
	}
	val lowerWeight = (1f - fraction) * limitMultiplier
	if (lowerKeyIndex != neutralIndex && lowerWeight > 0f) {
		emit(lowerKeyIndex, lowerWeight)
	}
	val upperWeight = fraction * limitMultiplier
	if (fraction > 0f && lowerKeyIndex + 1 != neutralIndex && upperWeight > 0f) {
		emit(lowerKeyIndex + 1, upperWeight)
	}
}

/** End-clamped piecewise-linear limit curve evaluation matching the runtime's tie semantics. */
public inline fun evalPiecewiseLimit(
	pointCount: Int,
	valueAt: (Int) -> Float,
	weightAt: (Int) -> Float,
	x: Float,
): Float {
	if (pointCount == 0) return 1f
	if (x <= valueAt(0)) return weightAt(0)
	if (x >= valueAt(pointCount - 1)) return weightAt(pointCount - 1)
	var lower = 0
	while (lower + 1 < pointCount && valueAt(lower + 1) <= x) {
		lower++
	}
	if (lower + 1 >= pointCount) return weightAt(pointCount - 1)
	val x0 = valueAt(lower)
	val x1 = valueAt(lower + 1)
	val w0 = weightAt(lower)
	val w1 = weightAt(lower + 1)
	val span = x1 - x0
	return if (span > 0f) w0 + ((x - x0) / span) * (w1 - w0) else w0
}
