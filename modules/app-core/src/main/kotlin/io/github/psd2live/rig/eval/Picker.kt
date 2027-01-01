/** Geometry helpers for triangle hit-testing, barycentric interpolation, and UV opacity centrality scoring. */
package io.github.psd2live.rig.eval

import io.github.psd2live.rig.model.DrawableId
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Minimum atlas-texel alpha (0..1) for a click to count as a hit — rejects the transparent triangle
 *  overhang that art meshes carry past the visible art edge, while keeping faint-but-real art (~10/255). */
const val PICK_ALPHA_THRESHOLD = 0.04f

// Centrality (how deep inside the opaque region a hit is) ray-march tuning, in texture-space texels.
private const val CENTRALITY_RAY_COUNT = 16
private const val CENTRALITY_MAX_RADIUS_TEXELS = 64f
private const val CENTRALITY_STEP_TEXELS = 2f

/**
 * Reports whether a point lies inside (or on an edge of) a triangle, using the sign of the three edge
 * cross products. Works for either winding order; a point exactly on an edge counts as inside. A
 * degenerate (zero-area) triangle accepts only points lying on its collapsed span.
 *
 * 点が三角形の内部（辺上を含む）にあるかを、3辺の外積の符号で判定する。巻き方向に依存しない。
 *
 * @param Float pointX  The test point X.
 * @param Float pointY  The test point Y.
 * @param Float firstX  First vertex X.
 * @param Float firstY  First vertex Y.
 * @param Float secondX Second vertex X.
 * @param Float secondY Second vertex Y.
 * @param Float thirdX  Third vertex X.
 * @param Float thirdY  Third vertex Y.
 * @return Boolean True when the point is inside or on the triangle.
 */
fun pointInTriangle(
	pointX: Float,
	pointY: Float,
	firstX: Float,
	firstY: Float,
	secondX: Float,
	secondY: Float,
	thirdX: Float,
	thirdY: Float,
): Boolean {
	val sideAb = edgeSide(pointX, pointY, firstX, firstY, secondX, secondY)
	val sideBc = edgeSide(pointX, pointY, secondX, secondY, thirdX, thirdY)
	val sideCa = edgeSide(pointX, pointY, thirdX, thirdY, firstX, firstY)
	val hasNegative = sideAb < 0f || sideBc < 0f || sideCa < 0f
	val hasPositive = sideAb > 0f || sideBc > 0f || sideCa > 0f
	// Inside when the point is not strictly on both sides of the edges (zero counts as on-edge).
	return !(hasNegative && hasPositive)
}

/**
 * The signed area term for the point relative to the directed edge (start to end): positive on one
 * side, negative on the other, zero on the line. The sign, not the magnitude, is what
 * [pointInTriangle] consumes.
 *
 * 点と有向辺の符号付き面積項。
 *
 * @param Float pointX The test point X.
 * @param Float pointY The test point Y.
 * @param Float startX Edge start X.
 * @param Float startY Edge start Y.
 * @param Float endX   Edge end X.
 * @param Float endY   Edge end Y.
 * @return Float The signed area term.
 */
private fun edgeSide(
	pointX: Float,
	pointY: Float,
	startX: Float,
	startY: Float,
	endX: Float,
	endY: Float,
): Float = (pointX - endX) * (startY - endY) - (startX - endX) * (pointY - endY)

/**
 * The barycentric weights (w0, w1, w2) of a point relative to a triangle, used to interpolate
 * per-vertex attributes (the UV) at a hit point. Weights sum to 1; a degenerate (zero-area) triangle
 * returns equal thirds rather than dividing by zero.
 *
 * 三角形に対する点の重心座標。頂点属性（UV）の補間に使う。退化三角形は 1/3 ずつを返す。
 *
 * @param Float pointX The point X.
 * @param Float pointY The point Y.
 * @param Float firstX  First vertex X.
 * @param Float firstY  First vertex Y.
 * @param Float secondX Second vertex X.
 * @param Float secondY Second vertex Y.
 * @param Float thirdX  Third vertex X.
 * @param Float thirdY  Third vertex Y.
 * @return FloatArray The three weights (w0, w1, w2).
 */
fun barycentricWeights(
	pointX: Float,
	pointY: Float,
	firstX: Float,
	firstY: Float,
	secondX: Float,
	secondY: Float,
	thirdX: Float,
	thirdY: Float,
): FloatArray {
	val denominator = (secondY - thirdY) * (firstX - thirdX) + (thirdX - secondX) * (firstY - thirdY)
	if (abs(denominator) < 1e-7f) {
		return floatArrayOf(1f / 3f, 1f / 3f, 1f / 3f)
	}
	val weightFirst = ((secondY - thirdY) * (pointX - thirdX) + (thirdX - secondX) * (pointY - thirdY)) / denominator
	val weightSecond = ((thirdY - firstY) * (pointX - thirdX) + (firstX - thirdX) * (pointY - thirdY)) / denominator
	val weightThird = 1f - weightFirst - weightSecond
	return floatArrayOf(weightFirst, weightSecond, weightThird)
}

/**
 * Approximate "depth inside the opaque region" at a UV hit, in 0..1. Casts [CENTRALITY_RAY_COUNT] rays
 * outward in texture space (stepping [CENTRALITY_STEP_TEXELS]) up to [CENTRALITY_MAX_RADIUS_TEXELS],
 * finds the nearest texel where alpha drops below [alphaThreshold], and returns that min distance
 * normalised by the cap (1 = no transparent texel within the cap, i.e. deep inside). The middle of a
 * large opaque region scores high; a hit near a transparent boundary scores low. Approximate
 * (ray-sampled, not an exact distance transform), and it cannot tell apart adjacently-packed atlas art.
 *
 * UV ヒット位置が不透明領域のどれだけ奥かを近似する（0..1）。テクスチャ空間で放射状にレイを飛ばし、
 * 最も近い透明テクセルまでの距離を上限で正規化する。
 *
 * @param DrawableId id          The drawable being scored.
 * @param Float u                The hit U (full-atlas).
 * @param Float v                The hit V (full-atlas).
 * @param Int atlasWidth         The drawable's atlas page width in texels.
 * @param Int atlasHeight        The drawable's atlas page height in texels.
 * @param Function sampleAlpha   (id, u, v) -> texel alpha 0..1.
 * @param Float alphaThreshold   The transparent cutoff.
 * @return Float The centrality, 0..1.
 */
fun centralityAt(
	id: DrawableId,
	u: Float,
	v: Float,
	atlasWidth: Int,
	atlasHeight: Int,
	sampleAlpha: (DrawableId, Float, Float) -> Float,
	alphaThreshold: Float = PICK_ALPHA_THRESHOLD,
): Float {
	if (atlasWidth <= 0 || atlasHeight <= 0) {
		return 1f
	}
	var minRadius = CENTRALITY_MAX_RADIUS_TEXELS
	for (rayIndex in 0 until CENTRALITY_RAY_COUNT) {
		val angle = 2.0 * PI * rayIndex / CENTRALITY_RAY_COUNT
		val directionX = cos(angle).toFloat()
		val directionY = sin(angle).toFloat()
		var radius = CENTRALITY_STEP_TEXELS
		while (radius <= CENTRALITY_MAX_RADIUS_TEXELS) {
			val sampleU = u + directionX * radius / atlasWidth
			val sampleV = v + directionY * radius / atlasHeight
			if (sampleAlpha(id, sampleU, sampleV) < alphaThreshold) {
				if (radius < minRadius) {
					minRadius = radius
				}
				break
			}
			radius += CENTRALITY_STEP_TEXELS
		}
	}
	return (minRadius / CENTRALITY_MAX_RADIUS_TEXELS).coerceIn(0f, 1f)
}