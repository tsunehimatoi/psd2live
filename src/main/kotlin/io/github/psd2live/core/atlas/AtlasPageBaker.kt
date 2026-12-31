package io.github.psd2live.core.atlas

import io.github.psd2live.codec.image.PngCodec
import io.github.psd2live.core.AtlasPlacement
import io.github.psd2live.core.TileTurn
import io.github.psd2live.document.art.RasterImage
import io.github.psd2live.document.atlas.AtlasIslandKind
import io.github.psd2live.document.atlas.AtlasIslandPlacement
import io.github.psd2live.document.atlas.AtlasLayoutPlan
import java.util.stream.IntStream
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Baked atlas page with decoupled lazy PNG encoding and structural [recipe] for O(1) incremental reuse
 * of unchanged pages across edits.
 */
internal class BakedAtlasPage private constructor(
	val index: Int,
	val width: Int,
	val height: Int,
	private val eagerRgba: ByteArray?,
	private val preEncodedPng: ByteArray?,
	private val rgbaLoader: (() -> ByteArray)?,
	val recipe: String,
) {
	constructor(index: Int, width: Int, height: Int, rgba: ByteArray, recipe: String) :
		this(index, width, height, rgba, null, null, recipe)

	private val lazyRgba: Lazy<ByteArray>? = if (eagerRgba != null) null else lazy(LazyThreadSafetyMode.PUBLICATION) {
		requireNotNull(rgbaLoader).invoke()
	}

	val hasDecodedRgba: Boolean get() = eagerRgba != null || lazyRgba?.isInitialized() == true
	val rgba: ByteArray get() = eagerRgba ?: lazyRgba!!.value

	private val lazyPng: Lazy<ByteArray> = lazy(LazyThreadSafetyMode.PUBLICATION) {
		preEncodedPng ?: PngCodec.write(RasterImage(width, height, rgba))
	}

	val hasEncodedPng: Boolean get() = preEncodedPng != null || lazyPng.isInitialized()
	val pngBytes: ByteArray get() = preEncodedPng ?: lazyPng.value

	companion object {
		/** External lazy page (e.g. imported CMO3) backed by raw PNG bytes with zero eager decode/re-encode. */
		fun fromExternalPng(
			index: Int,
			width: Int,
			height: Int,
			pngBytes: ByteArray,
			recipe: String,
			rgbaLoader: () -> ByteArray = { PngCodec.read(pngBytes).rgba },
		): BakedAtlasPage = BakedAtlasPage(index, width, height, null, pngBytes, rgbaLoader, recipe)

		/**
		 * Lightweight recipe-bearing handle backed lazily by a resident [io.github.psd2live.core.AtlasPage]
		 * so `AtlasBuildCache` drops the duplicate 64 MB `ByteArray` immediately after creating the resident `BufferedImage`.
		 */
		fun fromResidentPage(index: Int, page: io.github.psd2live.core.AtlasPage, recipe: String): BakedAtlasPage =
			BakedAtlasPage(
				index = index,
				width = page.width,
				height = page.height,
				eagerRgba = null,
				preEncodedPng = if (page.hasCanonicalPng) page.png else null,
				rgbaLoader = {
					val img = page.image
					val argb = (img.raster.dataBuffer as java.awt.image.DataBufferInt).data
					val out = ByteArray(img.width * img.height * 4)
					for (i in argb.indices) {
						val p = argb[i]
						val o = i * 4
						out[o] = ((p ushr 16) and 0xFF).toByte()
						out[o + 1] = ((p ushr 8) and 0xFF).toByte()
						out[o + 2] = (p and 0xFF).toByte()
						out[o + 3] = ((p ushr 24) and 0xFF).toByte()
					}
					out
				},
				recipe = recipe,
			)
	}
}

/**
 * Decoupled parallel dirty-page baker for [AtlasLayoutPlan]:
 * 1. Reuses unchanged pages in O(1) by comparing per-page [BakedAtlasPage.recipe] (incorporating placement geometry,
 *    source crop, rotated offset, mesh UV/topology SHA-256, and cached `asset.pixels.sha256` without double hashing).
 * 2. Uses **polygon-masked blitting** so small islands nested inside a larger ArtMesh's hollow interior are NEVER overwritten.
 * 3. Uses **exact lossless integer copy / transpose** for `0°`, `90°`, `-90°`, and `180°` at `scale == 1` across ALL
 *    width/height parities (even×even, odd×even, even×odd, odd×odd) — 0-byte diff!
 * 4. Never lets the triangles decide which color hidden under fully transparent texels reaches the page, so a remeshed
 *    island keeps its page. The bleed replaces that color; without a bleed the whole source crop keeps it.
 * 5. Delegates edge color extrusion to [AtlasEdgeBleed] (`O(perimeter * passes)` BFS frontier).
 * 6. Lazily encodes PNG bytes only on demand.
 */
internal object AtlasPageBaker {
	fun bake(
		plan: AtlasLayoutPlan,
		islands: List<UvIsland>,
		previousPages: List<BakedAtlasPage>? = null,
		checkCancelled: () -> Unit = {},
	): List<BakedAtlasPage> {
		if (plan.pages.isEmpty()) return emptyList()
		val islandById = islands.associateBy { it.id }
		val placementsByPage = plan.placements.values.groupBy { it.page }
		val margin = plan.config.safetyMarginPx
		val bleed = plan.config.bleedEdgeColors

		val stream = IntStream.range(0, plan.pages.size).mapToObj { pageIdx ->
			checkAtlasCancelled(checkCancelled)
			val spec = plan.pages[pageIdx]
			val onPage = placementsByPage[pageIdx].orEmpty().sortedBy { it.islandId }
			val recipe = buildPageRecipe(spec.index, spec.width, spec.height, margin, bleed, onPage, islandById)
			val prev = previousPages?.getOrNull(pageIdx)
			if (prev != null && prev.recipe == recipe) {
				prev
			} else {
				bakeSinglePage(spec.index, spec.width, spec.height, margin, bleed, onPage, islandById, recipe, checkCancelled)
			}
		}
		return (if (plan.pages.size > 1) stream.parallel() else stream).toList()
	}

	private fun bakeSinglePage(
		pageIndex: Int,
		pageW: Int,
		pageH: Int,
		margin: Int,
		bleed: Boolean,
		placements: List<AtlasIslandPlacement>,
		islandById: Map<String, UvIsland>,
		recipe: String,
		checkCancelled: () -> Unit,
	): BakedAtlasPage {
		val pageRgba = ByteArray(pageW * pageH * 4)
		val preserveUncovered = !bleed || margin <= 0
		val claimed = if (preserveUncovered) BooleanArray(pageW * pageH) else null
		val triMasks = if (preserveUncovered) arrayOfNulls<BooleanArray>(placements.size) else null
		for (i in placements.indices) {
			checkAtlasCancelled(checkCancelled)
			val p = placements[i]
			val island = islandById[p.islandId] ?: continue
			when (p.kind) {
				AtlasIslandKind.EMPTY_COLLAPSED -> Unit
				AtlasIslandKind.SOLID_COLLAPSED -> blitSolidSwatch(pageRgba, pageW, pageH, p, claimed)
				AtlasIslandKind.NORMAL -> {
					val mask = blitNormalIsland(pageRgba, pageW, pageH, p, island, margin, bleed, checkCancelled, claimed)
					if (triMasks != null) triMasks[i] = mask
				}
			}
		}
		if (claimed != null && triMasks != null) {
			for (i in placements.indices) {
				checkAtlasCancelled(checkCancelled)
				val p = placements[i]
				if (p.kind != AtlasIslandKind.NORMAL) continue
				val triMask = triMasks[i] ?: continue
				val island = islandById[p.islandId] ?: continue
				blitUncoveredHiddenColors(pageRgba, claimed, pageW, pageH, p, island, triMask, checkCancelled)
			}
		}
		return BakedAtlasPage(pageIndex, pageW, pageH, pageRgba, recipe)
	}

	private fun blitSolidSwatch(
		pageRgba: ByteArray,
		pageW: Int,
		pageH: Int,
		p: AtlasIslandPlacement,
		claimed: BooleanArray? = null,
	) {
		val r = ((p.collapsedRgba ushr 24) and 0xFF).toByte()
		val g = ((p.collapsedRgba ushr 16) and 0xFF).toByte()
		val b = ((p.collapsedRgba ushr 8) and 0xFF).toByte()
		val a = (p.collapsedRgba and 0xFF).toByte()
		val x0 = p.x.coerceIn(0, pageW)
		val y0 = p.y.coerceIn(0, pageH)
		val x1 = (p.x + p.width).coerceIn(0, pageW)
		val y1 = (p.y + p.height).coerceIn(0, pageH)
		for (y in y0 until y1) {
			val row = y * pageW
			for (x in x0 until x1) {
				val idx = row + x
				val o = idx * 4
				pageRgba[o] = r; pageRgba[o + 1] = g; pageRgba[o + 2] = b; pageRgba[o + 3] = a
				if (claimed != null) claimed[idx] = true
			}
		}
	}

	private fun isOrthogonalExactFastPath(p: AtlasIslandPlacement, normDeg: Float): Boolean {
		val isUnitScale = abs(p.scaleX - 1f) < 1e-4f && abs(p.scaleY - 1f) < 1e-4f
		val zeroOffset = abs(p.rotatedOffsetX) < 1e-4f && abs(p.rotatedOffsetY) < 1e-4f
		if (!isUnitScale || !zeroOffset) return false
		return when (normDeg) {
			0f, 180f -> p.width == p.sourceWidth && p.height == p.sourceHeight
			90f, -90f -> p.width == p.sourceHeight && p.height == p.sourceWidth
			else -> false
		}
	}

	private fun blitNormalIsland(
		pageRgba: ByteArray,
		pageW: Int,
		pageH: Int,
		p: AtlasIslandPlacement,
		island: UvIsland,
		margin: Int,
		bleed: Boolean,
		checkCancelled: () -> Unit,
		claimed: BooleanArray? = null,
	): BooleanArray? {
		val src = island.raster
		val srcW = src.width
		val srcH = src.height
		val srcRgba = src.rgba
		if (srcW <= 0 || srcH <= 0) return null

		val pad = if (bleed) margin.coerceAtLeast(0) else 0
		val localW = p.width + pad * 2
		val localH = p.height + pad * 2
		val localRgba = ByteArray(localW * localH * 4)
		val written = BooleanArray(localW * localH)

		val triMask: BooleanArray? = if (island.localIndices.size >= 3) rasterizeLocalTriangles(island, p) else null
		val normDeg = AtlasIslandPlacement.normalizeAngleDeg(p.rotationDeg)
		val fastPath = isOrthogonalExactFastPath(p, normDeg)

		// Strictly clamp all sampling to the island's crop [minSx..maxSx] x [minSy..maxSy] to prevent neighbor bleed.
		val minSx = p.sourceX.coerceIn(0, srcW - 1)
		val maxSx = (p.sourceX + p.sourceWidth - 1).coerceIn(minSx, srcW - 1)
		val minSy = p.sourceY.coerceIn(0, srcH - 1)
		val maxSy = (p.sourceY + p.sourceHeight - 1).coerceIn(minSy, srcH - 1)

		if (fastPath) {
			// Exact lossless integer copy / transpose fast path for ALL width/height parities (0-byte diff!).
			for (dy in 0 until p.height) {
				if ((dy and 63) == 0) checkAtlasCancelled(checkCancelled)
				val triRow = dy * p.width
				val lRow = (dy + pad) * localW + pad
				for (dx in 0 until p.width) {
					if (triMask != null && !triMask[triRow + dx]) continue
					val sx: Int
					val sy: Int
					when (normDeg) {
						0f -> { sx = p.sourceX + dx; sy = p.sourceY + dy }
						90f -> { sx = p.sourceX + dy; sy = p.sourceY + (p.sourceHeight - 1 - dx) }
						-90f -> { sx = p.sourceX + (p.sourceWidth - 1 - dy); sy = p.sourceY + dx }
						else -> { sx = p.sourceX + (p.sourceWidth - 1 - dx); sy = p.sourceY + (p.sourceHeight - 1 - dy) }
					}
					if (sx < minSx || sx > maxSx || sy < minSy || sy > maxSy) continue
					val srcOff = (sy * srcW + sx) * 4
					if (srcRgba[srcOff + 3].toInt() == 0 && pad > 0) continue
					val lIdx = lRow + dx
					val dstOff = lIdx * 4
					localRgba[dstOff] = srcRgba[srcOff]
					localRgba[dstOff + 1] = srcRgba[srcOff + 1]
					localRgba[dstOff + 2] = srcRgba[srcOff + 2]
					localRgba[dstOff + 3] = srcRgba[srcOff + 3]
					written[lIdx] = true
				}
			}
		} else {
			// Exact inverse of AtlasIslandPlacement.assetPixelToPagePixel (preserving rotatedOffsetX/Y!).
			val rad = Math.toRadians(normDeg.toDouble())
			val cosA = cos(rad).toFloat()
			val sinA = sin(rad).toFloat()
			val dstCx = p.width * 0.5f
			val dstCy = p.height * 0.5f
			val srcCx = p.sourceWidth * 0.5f
			val srcCy = p.sourceHeight * 0.5f
			val invSx = 1f / p.scaleX
			val invSy = 1f / p.scaleY
			val rotOffX = p.rotatedOffsetX
			val rotOffY = p.rotatedOffsetY

			for (dy in 0 until p.height) {
				if ((dy and 63) == 0) checkAtlasCancelled(checkCancelled)
				val py = dy + 0.5f - dstCy + rotOffY
				val triRow = dy * p.width
				val lRow = (dy + pad) * localW + pad
				for (dx in 0 until p.width) {
					if (triMask != null && !triMask[triRow + dx]) continue
					val px = dx + 0.5f - dstCx + rotOffX
					val unrotX = px * cosA + py * sinA
					val unrotY = -px * sinA + py * cosA
					val sx = p.sourceX + srcCx + unrotX * invSx - 0.5f
					val sy = p.sourceY + srcCy + unrotY * invSy - 0.5f
					if (sx < minSx - 0.5f || sy < minSy - 0.5f || sx > maxSx + 0.5f || sy > maxSy + 0.5f) continue
					val lIdx = lRow + dx
					sampleBilinearPremul(srcRgba, srcW, minSx, maxSx, minSy, maxSy, sx, sy, localRgba, lIdx * 4)
					written[lIdx] = localRgba[lIdx * 4 + 3].toInt() != 0
				}
			}
		}

		if (pad > 0) {
			AtlasEdgeBleed.bleedTransparentRing(localRgba, written, localW, localH, pad, checkCancelled)
		}

		val originX = p.x - pad
		val originY = p.y - pad
		for (ly in 0 until localH) {
			val py = originY + ly
			if (py !in 0 until pageH) continue
			val lRow = ly * localW
			val pRow = py * pageW
			for (lx in 0 until localW) {
				val lIdx = lRow + lx
				if (!written[lIdx]) continue
				val px = originX + lx
				if (px !in 0 until pageW) continue
				val lOff = lIdx * 4
				val pIdx = pRow + px
				val pOff = pIdx * 4
				if ((localRgba[lOff + 3].toInt() and 0xFF) == 0 && (pageRgba[pOff + 3].toInt() and 0xFF) > 0) continue
				pageRgba[pOff] = localRgba[lOff]
				pageRgba[pOff + 1] = localRgba[lOff + 1]
				pageRgba[pOff + 2] = localRgba[lOff + 2]
				pageRgba[pOff + 3] = localRgba[lOff + 3]
				if (claimed != null) claimed[pIdx] = true
			}
		}
		if (claimed != null && !fastPath) {
			// Record triangle coverage of scaled/rotated islands too so Pass 2 never writes another island's hidden RGB into them.
			for (dy in 0 until p.height) {
				val py = p.y + dy
				if (py !in 0 until pageH) continue
				val triRow = dy * p.width
				val pRow = py * pageW
				for (dx in 0 until p.width) {
					if (triMask != null && !triMask[triRow + dx]) continue
					val px = p.x + dx
					if (px in 0 until pageW) claimed[pRow + px] = true
				}
			}
		}
		return if (fastPath) triMask else null
	}

	/** Adds only the hidden color of transparent texels outside [triMask] onto unclaimed, still-empty page pixels. */
	private fun blitUncoveredHiddenColors(
		pageRgba: ByteArray,
		claimed: BooleanArray,
		pageW: Int,
		pageH: Int,
		p: AtlasIslandPlacement,
		island: UvIsland,
		triMask: BooleanArray,
		checkCancelled: () -> Unit,
	) {
		val src = island.raster
		val srcW = src.width
		val srcH = src.height
		val srcRgba = src.rgba
		if (srcW <= 0 || srcH <= 0) return

		val normDeg = AtlasIslandPlacement.normalizeAngleDeg(p.rotationDeg)
		val minSx = p.sourceX.coerceIn(0, srcW - 1)
		val maxSx = (p.sourceX + p.sourceWidth - 1).coerceIn(minSx, srcW - 1)
		val minSy = p.sourceY.coerceIn(0, srcH - 1)
		val maxSy = (p.sourceY + p.sourceHeight - 1).coerceIn(minSy, srcH - 1)

		for (dy in 0 until p.height) {
			if ((dy and 63) == 0) checkAtlasCancelled(checkCancelled)
			val py = p.y + dy
			if (py !in 0 until pageH) continue
			val triRow = dy * p.width
			val pRow = py * pageW
			for (dx in 0 until p.width) {
				if (triMask[triRow + dx]) continue
				val px = p.x + dx
				if (px !in 0 until pageW) continue
				val pIdx = pRow + px
				if (claimed[pIdx]) continue
				val pOff = pIdx * 4
				if ((pageRgba[pOff].toInt() or pageRgba[pOff + 1].toInt() or pageRgba[pOff + 2].toInt() or pageRgba[pOff + 3].toInt()) != 0) continue
				val sx: Int
				val sy: Int
				when (normDeg) {
					0f -> { sx = p.sourceX + dx; sy = p.sourceY + dy }
					90f -> { sx = p.sourceX + dy; sy = p.sourceY + (p.sourceHeight - 1 - dx) }
					-90f -> { sx = p.sourceX + (p.sourceWidth - 1 - dy); sy = p.sourceY + dx }
					else -> { sx = p.sourceX + (p.sourceWidth - 1 - dx); sy = p.sourceY + (p.sourceHeight - 1 - dy) }
				}
				if (sx < minSx || sx > maxSx || sy < minSy || sy > maxSy) continue
				val srcOff = (sy * srcW + sx) * 4
				if (srcRgba[srcOff + 3].toInt() != 0) continue
				pageRgba[pOff] = srcRgba[srcOff]
				pageRgba[pOff + 1] = srcRgba[srcOff + 1]
				pageRgba[pOff + 2] = srcRgba[srcOff + 2]
				pageRgba[pOff + 3] = 0
			}
		}
	}

	private fun sampleBilinearPremul(
		src: ByteArray,
		srcW: Int,
		minSx: Int,
		maxSx: Int,
		minSy: Int,
		maxSy: Int,
		fx: Float,
		fy: Float,
		dst: ByteArray,
		dstOff: Int,
	) {
		val x0 = floor(fx).toInt()
		val y0 = floor(fy).toInt()
		val tx = fx - x0
		val ty = fy - y0
		val ix0 = x0.coerceIn(minSx, maxSx); val ix1 = (x0 + 1).coerceIn(minSx, maxSx)
		val iy0 = y0.coerceIn(minSy, maxSy); val iy1 = (y0 + 1).coerceIn(minSy, maxSy)

		val w00 = (1f - tx) * (1f - ty)
		val w10 = tx * (1f - ty)
		val w01 = (1f - tx) * ty
		val w11 = tx * ty

		val o00 = (iy0 * srcW + ix0) * 4; val o10 = (iy0 * srcW + ix1) * 4
		val o01 = (iy1 * srcW + ix0) * 4; val o11 = (iy1 * srcW + ix1) * 4

		val a00 = (src[o00 + 3].toInt() and 0xFF) * w00
		val a10 = (src[o10 + 3].toInt() and 0xFF) * w10
		val a01 = (src[o01 + 3].toInt() and 0xFF) * w01
		val a11 = (src[o11 + 3].toInt() and 0xFF) * w11
		val aSum = a00 + a10 + a01 + a11
		if (aSum <= 1e-3f) {
			dst[dstOff] = 0; dst[dstOff + 1] = 0; dst[dstOff + 2] = 0; dst[dstOff + 3] = 0
			return
		}
		val invA = 1f / aSum
		val r = ((src[o00].toInt() and 0xFF) * a00 + (src[o10].toInt() and 0xFF) * a10 +
			(src[o01].toInt() and 0xFF) * a01 + (src[o11].toInt() and 0xFF) * a11) * invA
		val g = ((src[o00 + 1].toInt() and 0xFF) * a00 + (src[o10 + 1].toInt() and 0xFF) * a10 +
			(src[o01 + 1].toInt() and 0xFF) * a01 + (src[o11 + 1].toInt() and 0xFF) * a11) * invA
		val b = ((src[o00 + 2].toInt() and 0xFF) * a00 + (src[o10 + 2].toInt() and 0xFF) * a10 +
			(src[o01 + 2].toInt() and 0xFF) * a01 + (src[o11 + 2].toInt() and 0xFF) * a11) * invA
		dst[dstOff] = Math.round(r).coerceIn(0, 255).toByte()
		dst[dstOff + 1] = Math.round(g).coerceIn(0, 255).toByte()
		dst[dstOff + 2] = Math.round(b).coerceIn(0, 255).toByte()
		dst[dstOff + 3] = Math.round(aSum).coerceIn(0, 255).toByte()
	}

	/** Allocation-free rasterization of [island]'s triangles into `[0..p.width) x [0..p.height)`. */
	private fun rasterizeLocalTriangles(island: UvIsland, p: AtlasIslandPlacement): BooleanArray {
		val w = p.width; val h = p.height
		val mask = BooleanArray(w * h)
		val uvs = island.localUvs
		val indices = island.localIndices
		val uvSize = uvs.size
		val ptA = FloatArray(2)
		val ptB = FloatArray(2)
		val ptC = FloatArray(2)
		var t = 0
		while (t + 2 < indices.size) {
			val ia = indices[t] * 2; val ib = indices[t + 1] * 2; val ic = indices[t + 2] * 2
			t += 3
			if (ia < 0 || ia + 1 >= uvSize || ib < 0 || ib + 1 >= uvSize || ic < 0 || ic + 1 >= uvSize) continue
			p.assetPixelToPagePixel(island.sourceX + uvs[ia], island.sourceY + uvs[ia + 1], ptA)
			p.assetPixelToPagePixel(island.sourceX + uvs[ib], island.sourceY + uvs[ib + 1], ptB)
			p.assetPixelToPagePixel(island.sourceX + uvs[ic], island.sourceY + uvs[ic + 1], ptC)
			val ax = ptA[0] - p.x; val ay = ptA[1] - p.y
			val bx = ptB[0] - p.x; val by = ptB[1] - p.y
			val cx = ptC[0] - p.x; val cy = ptC[1] - p.y
			val denom = (by - cy) * (ax - cx) + (cx - bx) * (ay - cy)
			if (abs(denom) < 1e-6f) continue
			val invD = 1f / denom
			val x0 = floor(min(ax, min(bx, cx))).toInt().coerceIn(0, w - 1)
			val x1 = ceil(max(ax, max(bx, cx))).toInt().coerceIn(0, w - 1)
			val y0 = floor(min(ay, min(by, cy))).toInt().coerceIn(0, h - 1)
			val y1 = ceil(max(ay, max(by, cy))).toInt().coerceIn(0, h - 1)
			for (y in y0..y1) {
				val py = y + 0.5f
				val row = y * w
				for (x in x0..x1) {
					val px = x + 0.5f
					val w0 = ((by - cy) * (px - cx) + (cx - bx) * (py - cy)) * invD
					val w1 = ((cy - ay) * (px - cx) + (ax - cx) * (py - cy)) * invD
					val w2 = 1f - w0 - w1
					if (w0 >= -1e-3f && w1 >= -1e-3f && w2 >= -1e-3f) mask[row + x] = true
				}
			}
		}
		return mask
	}

	private fun buildPageRecipe(
		pageIndex: Int,
		w: Int,
		h: Int,
		margin: Int,
		bleed: Boolean,
		placements: List<AtlasIslandPlacement>,
		islandById: Map<String, UvIsland>,
	): String = buildString {
		append(pageIndex).append(':').append(w).append('x').append(h)
		append(":m=").append(margin).append(":b=").append(bleed)
		for (p in placements) {
			append('|').append(p.islandId).append('@')
				.append(p.x).append(',').append(p.y).append(',')
				.append(p.width).append('x').append(p.height)
				.append(":src=").append(p.sourceX).append(',').append(p.sourceY).append(',')
				.append(p.sourceWidth).append('x').append(p.sourceHeight)
				.append(':').append(p.rotationDeg.toRawBits())
				.append(':').append(p.rotatedOffsetX.toRawBits()).append(',').append(p.rotatedOffsetY.toRawBits())
				.append(':').append(p.scaleX.toRawBits()).append(',').append(p.scaleY.toRawBits())
				.append(':').append(p.kind.ordinal).append(':').append(p.collapsedRgba)
			islandById[p.islandId]?.let { isl ->
				append('#').append(isl.pixelSha256)
				append(':').append(isl.topologySha256)
			}
		}
	}
}
