/**
 * Immediate-mode paint engine that writes brush dabs and pixel patches directly into the authoritative [AssetPool].
 */
package io.github.psd2live.core.paint

import io.github.psd2live.core.BuiltRig
import io.github.psd2live.core.LayerSpace
import io.github.psd2live.core.PackedAtlas
import io.github.psd2live.core.scene.SceneStateMapper
import io.github.psd2live.core.textureLayer
import io.github.psd2live.document.LayerCanvasRect
import io.github.psd2live.document.LayerTransform
import io.github.psd2live.document.art.LayerBounds
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceArt
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.document.asset.AssetBackedSourceArt
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.scene.ArtMeshNode
import io.github.psd2live.document.scene.SceneState
import io.github.psd2live.document.transform
import io.github.psd2live.rig.model.Drawable
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Pixel- and canvas-space bounds of newly painted visible pixels that lie outside a target [ArtMeshNode]'s
 * triangle coverage. Returned transparently so the UI can show a dashed outline and an explicit one-click
 * "Expand / Rebuild Mesh" button without ever silently mutating meshes or spawning `<layer>+` overflow layers.
 */
data class PaintOverflowBounds(
	val assetMinX: Int,
	val assetMinY: Int,
	val assetMaxX: Int,
	val assetMaxY: Int,
	val overflowPixelCount: Int,
	val canvasLeft: Float,
	val canvasTop: Float,
	val canvasRight: Float,
	val canvasBottom: Float,
)

/** Transparent pixel-grid expansion applied when painting extends past the asset's current `[0..w, 0..h]` rect. */
data class PaintAssetExpansion(
	val padLeft: Int,
	val padTop: Int,
	val padRight: Int,
	val padBottom: Int,
	val newWidth: Int,
	val newHeight: Int,
)

/** A single immediate-mode circular brush stamp in asset pixel coordinates (may extend outside `[0..w, 0..h]`). */
data class AssetPaintDab(
	val centerX: Float,
	val centerY: Float,
	val radius: Float,
	val r: Int,
	val g: Int,
	val b: Int,
	val a: Int,
	val erase: Boolean = false,
)

/** Reference overlay rectangle descriptor passed into [AssetPaintEngine] so canvas expansion keeps overlays aligned. */
data class PaintReferenceRect(
	val id: String,
	val assetId: AssetId,
	val rect: LayerCanvasRect,
	val rotationDeg: Float = 0f,
)

/** Complete immediate-mode result of painting directly onto [AssetPool]. */
data class AssetPaintResult(
	val assets: AssetPool,
	val source: AssetBackedSourceArt,
	val scene: SceneState,
	val assetId: AssetId,
	val expansion: PaintAssetExpansion?,
	val meshOverflow: PaintOverflowBounds?,
	val uncollapsedSolid: Boolean,
	val sharedLayerIds: List<String>,
	val sharedMeshIds: List<String>,
	val updatedReferenceRects: Map<String, LayerCanvasRect> = emptyMap(),
)

/**
 * Single Immediate-Mode paint engine shared by Canvas Painting and Material Editor Painting.
 *
 * Enforces every architectural invariant of the refactor:
 * 1. Writes directly into the single authoritative `AssetPool[assetId]` entry (zero staging pixel copies).
 * 2. Never spawns hidden `<name>+` overflow layers, never creates duplicate assets, never silently forks.
 * 3. When a dab falls outside `[0..asset.width, 0..asset.height]`, expands the asset canvas losslessly
 *    (untouched pixels remain 100% byte-identical) and shifts [ArtMeshNode.assetUvs] on EVERY referencing
 *    mesh by `(+padLeft, +padTop)` so visual canvas alignment stays invariant.
 * 4. Never silently rebuilds mesh topology: when newly painted visible pixels fall outside [targetMeshId]'s
 *    triangles, reports explicit [PaintOverflowBounds] while leaving mesh vertices/indices/keyforms untouched.
 * 5. Detects solid-color uncollapse (`uncollapsedSolid = true`) so folded solid-color atlas islands automatically
 *    expand to full resolution on the next atlas update.
 */
object AssetPaintEngine {
	/**
	 * Applies [dabs] directly onto [assetId] inside [assets], synchronously updating [source] and [scene]
	 * with zero intermediate copies or silent mesh/layer generation.
	 */
	fun paintAsset(
		assets: AssetPool,
		source: AssetBackedSourceArt,
		scene: SceneState,
		assetId: AssetId,
		dabs: List<AssetPaintDab>,
		targetLayerId: String? = null,
		targetMeshId: String? = null,
		alphaThreshold: Int = 10,
		references: List<PaintReferenceRect> = emptyList(),
	): AssetPaintResult {
		val asset = assets.require(assetId)
		require(!asset.isReadOnly) { "Generated asset ${assetId.raw} is read-only" }
		val beforeRaster = asset.raster
		val wasSolid = isUniformSolidColor(beforeRaster)
		val sharedLayers = source.records.filter { it.assetId == assetId }.map { it.id.raw }
		val sharedMeshes = scene.meshesUsingAsset(assetId).map { it.id }

		if (dabs.isEmpty()) {
			return AssetPaintResult(
				assets = assets,
				source = source,
				scene = scene,
				assetId = assetId,
				expansion = null,
				meshOverflow = null,
				uncollapsedSolid = false,
				sharedLayerIds = sharedLayers,
				sharedMeshIds = sharedMeshes,
			)
		}

		// 1. Compute required lossless canvas expansion if any non-erasing dab extends beyond [0..w, 0..h].
		var minX = 0
		var minY = 0
		var maxX = beforeRaster.width
		var maxY = beforeRaster.height
		for (dab in dabs) {
			if (dab.erase || dab.a <= 0 || dab.radius <= 0f) continue
			minX = min(minX, floor(dab.centerX - dab.radius).toInt())
			minY = min(minY, floor(dab.centerY - dab.radius).toInt())
			maxX = max(maxX, ceil(dab.centerX + dab.radius).toInt())
			maxY = max(maxY, ceil(dab.centerY + dab.radius).toInt())
		}
		val padLeft = (-minX).coerceAtLeast(0)
		val padTop = (-minY).coerceAtLeast(0)
		val padRight = (maxX - beforeRaster.width).coerceAtLeast(0)
		val padBottom = (maxY - beforeRaster.height).coerceAtLeast(0)
		val expanded = padLeft > 0 || padTop > 0 || padRight > 0 || padBottom > 0
		val newW = beforeRaster.width + padLeft + padRight
		val newH = beforeRaster.height + padTop + padBottom
		val expansion = if (expanded) PaintAssetExpansion(padLeft, padTop, padRight, padBottom, newW, newH) else null

		// 2. Blit existing pixels byte-for-byte into the working buffer at (+padLeft, +padTop).
		val working = ByteArray(newW * newH * 4)
		val oldRowBytes = beforeRaster.width * 4
		for (y in 0 until beforeRaster.height) {
			System.arraycopy(beforeRaster.rgba, y * oldRowBytes, working, ((y + padTop) * newW + padLeft) * 4, oldRowBytes)
		}

		// 3. Apply brush dabs directly in asset pixel space (shifted by +padLeft, +padTop) and track painted pixels.
		val touchedMask = BitMask.allocate(newW * newH)
		for (dab in dabs) {
			if (dab.radius <= 0f) continue
			val cx = dab.centerX + padLeft
			val cy = dab.centerY + padTop
			val r2 = dab.radius * dab.radius
			val x0 = floor(cx - dab.radius).toInt().coerceIn(0, newW - 1)
			val y0 = floor(cy - dab.radius).toInt().coerceIn(0, newH - 1)
			val x1 = ceil(cx + dab.radius).toInt().coerceIn(0, newW - 1)
			val y1 = ceil(cy + dab.radius).toInt().coerceIn(0, newH - 1)
			val srcA = dab.a.coerceIn(0, 255) / 255f
			for (y in y0..y1) {
				val dy = (y + 0.5f) - cy
				for (x in x0..x1) {
					val dx = (x + 0.5f) - cx
					if (dx * dx + dy * dy > r2) continue
					val idx = y * newW + x
					val off = idx * 4
					if (dab.erase) {
						val keep = (1f - srcA).coerceIn(0f, 1f)
						val prevA = working[off + 3].toInt() and 0xFF
						val nextA = Math.round(prevA * keep).coerceIn(0, 255)
						working[off + 3] = nextA.toByte()
						if (nextA == 0) {
							working[off] = 0; working[off + 1] = 0; working[off + 2] = 0
						}
						if (nextA != prevA) touchedMask.set(idx)
					} else if (srcA > 0f) {
						val dstA = (working[off + 3].toInt() and 0xFF) / 255f
						val outA = srcA + dstA * (1f - srcA)
						if (outA > 0f) {
							val dr = working[off].toInt() and 0xFF
							val dg = working[off + 1].toInt() and 0xFF
							val db = working[off + 2].toInt() and 0xFF
							val invOut = 1f / outA
							working[off] = Math.round((dab.r.coerceIn(0, 255) * srcA + dr * dstA * (1f - srcA)) * invOut).coerceIn(0, 255).toByte()
							working[off + 1] = Math.round((dab.g.coerceIn(0, 255) * srcA + dg * dstA * (1f - srcA)) * invOut).coerceIn(0, 255).toByte()
							working[off + 2] = Math.round((dab.b.coerceIn(0, 255) * srcA + db * dstA * (1f - srcA)) * invOut).coerceIn(0, 255).toByte()
							working[off + 3] = Math.round(outA * 255f).coerceIn(0, 255).toByte()
						}
						touchedMask.set(idx)
					}
				}
			}
		}

		return commitPaintedRaster(
			assets = assets,
			source = source,
			scene = scene,
			assetId = assetId,
			beforeRaster = beforeRaster,
			wasSolid = wasSolid,
			nextRaster = LayerRaster(newW, newH, working),
			expansion = expansion,
			touchedMask = touchedMask,
			sharedLayers = sharedLayers,
			sharedMeshes = sharedMeshes,
			targetLayerId = targetLayerId,
			targetMeshId = targetMeshId,
			alphaThreshold = alphaThreshold,
			references = references,
		)
	}

	/**
	 * Unified single-channel full or partial pixel replacement onto [assetId] inside [assets] (serving both
	 * Material Editor pixel commits and Canvas Editor region/filter edits through the exact same SSOT path).
	 *
	 * - When [patchOffsetX]/[patchOffsetY] are provided with [fullReplace] == false, blits [replacement] into
	 *   the asset at `(patchOffsetX, patchOffsetY)`, auto-expanding the asset canvas if the patch extends outside
	 *   `[0..width, 0..height]`, shifting `SceneLayerRecord` bounds, `ArtMeshNode.assetUvs`, and reference rects.
	 * - When [fullReplace] == true, replaces the asset raster wholesale with [replacement], optionally shifting
	 *   referencing layers/meshes/references by `(padLeft, padTop)` when the caller resized the canvas.
	 */
	fun replaceAssetPixels(
		assets: AssetPool,
		source: AssetBackedSourceArt,
		scene: SceneState,
		assetId: AssetId,
		replacement: LayerRaster,
		fullReplace: Boolean = true,
		patchOffsetX: Int = 0,
		patchOffsetY: Int = 0,
		padLeft: Int = 0,
		padTop: Int = 0,
		targetLayerId: String? = null,
		targetMeshId: String? = null,
		alphaThreshold: Int = 10,
		references: List<PaintReferenceRect> = emptyList(),
		preserveCanvasRect: Boolean = false,
	): AssetPaintResult {
		val asset = assets.require(assetId)
		require(!asset.isReadOnly) { "Generated asset ${assetId.raw} is read-only" }
		val beforeRaster = asset.raster
		val wasSolid = isUniformSolidColor(beforeRaster)
		val sharedLayers = source.records.filter { it.assetId == assetId }.map { it.id.raw }
		val sharedMeshes = scene.meshesUsingAsset(assetId).map { it.id }

		val nextRaster: LayerRaster
		val expansion: PaintAssetExpansion?
		val touchedMask: BitMask

		if (fullReplace) {
			val effPadLeft = padLeft
			val effPadTop = padTop
			val effPadRight = replacement.width - beforeRaster.width - effPadLeft
			val effPadBottom = replacement.height - beforeRaster.height - effPadTop
			val expanded = !preserveCanvasRect && (effPadLeft != 0 || effPadTop != 0 || effPadRight != 0 || effPadBottom != 0 ||
				replacement.width != beforeRaster.width || replacement.height != beforeRaster.height)
			expansion = if (expanded) {
				PaintAssetExpansion(effPadLeft, effPadTop, effPadRight, effPadBottom, replacement.width, replacement.height)
			} else null
			nextRaster = LayerRaster(replacement.width, replacement.height, replacement.rgba.copyOf())
			touchedMask = BitMask.ALL_SET
		} else {
			val effPadLeft = (-patchOffsetX).coerceAtLeast(0)
			val effPadTop = (-patchOffsetY).coerceAtLeast(0)
			val effPadRight = (patchOffsetX + replacement.width - beforeRaster.width).coerceAtLeast(0)
			val effPadBottom = (patchOffsetY + replacement.height - beforeRaster.height).coerceAtLeast(0)
			val expanded = effPadLeft > 0 || effPadTop > 0 || effPadRight > 0 || effPadBottom > 0
			val newW = beforeRaster.width + effPadLeft + effPadRight
			val newH = beforeRaster.height + effPadTop + effPadBottom
			expansion = if (expanded) PaintAssetExpansion(effPadLeft, effPadTop, effPadRight, effPadBottom, newW, newH) else null
			val working = ByteArray(newW * newH * 4)
			val oldRowBytes = beforeRaster.width * 4
			for (y in 0 until beforeRaster.height) {
				System.arraycopy(beforeRaster.rgba, y * oldRowBytes, working, ((y + effPadTop) * newW + effPadLeft) * 4, oldRowBytes)
			}
			touchedMask = BitMask.allocate(newW * newH)
			val dstX0 = patchOffsetX + effPadLeft
			val dstY0 = patchOffsetY + effPadTop
			val patchRowBytes = replacement.width * 4
			for (y in 0 until replacement.height) {
				val dstY = dstY0 + y
				System.arraycopy(replacement.rgba, y * patchRowBytes, working, (dstY * newW + dstX0) * 4, patchRowBytes)
				val rowStart = dstY * newW + dstX0
				for (x in 0 until replacement.width) touchedMask.set(rowStart + x)
			}
			nextRaster = LayerRaster(newW, newH, working)
		}

		val rescaledScene = if (expansion == null && preserveCanvasRect &&
			beforeRaster.width > 0 && beforeRaster.height > 0 &&
			(nextRaster.width != beforeRaster.width || nextRaster.height != beforeRaster.height)
		) {
			val sx = nextRaster.width.toFloat() / beforeRaster.width.toFloat()
			val sy = nextRaster.height.toFloat() / beforeRaster.height.toFloat()
			scene.copy(
				meshes = scene.meshes.map { mesh ->
					if (mesh.assetId != assetId) mesh else {
						val uvs = FloatArray(mesh.assetUvs.size) { idx ->
							mesh.assetUvs[idx] * if (idx % 2 == 0) sx else sy
						}
						mesh.copy(assetUvs = uvs)
					}
				},
			)
		} else scene

		return commitPaintedRaster(
			assets = assets,
			source = source,
			scene = rescaledScene,
			assetId = assetId,
			beforeRaster = beforeRaster,
			wasSolid = wasSolid,
			nextRaster = nextRaster,
			expansion = expansion,
			touchedMask = touchedMask,
			sharedLayers = sharedLayers,
			sharedMeshes = sharedMeshes,
			targetLayerId = targetLayerId,
			targetMeshId = targetMeshId,
			alphaThreshold = alphaThreshold,
			references = references,
		)
	}

	/** Expands [oldRect] to match [expansion] while keeping all existing pixels pinned at their exact canvas position. */
	fun expandRect(
		oldRect: LayerCanvasRect,
		oldWidth: Int,
		oldHeight: Int,
		expansion: PaintAssetExpansion,
		rotationDeg: Float = 0f,
	): LayerCanvasRect = SceneState.expandCanvasRect(
		oldRect = oldRect,
		oldWidth = oldWidth,
		oldHeight = oldHeight,
		padLeft = expansion.padLeft,
		padTop = expansion.padTop,
		padRight = expansion.padRight,
		padBottom = expansion.padBottom,
		rotationDeg = rotationDeg,
	)

	private fun commitPaintedRaster(
		assets: AssetPool,
		source: AssetBackedSourceArt,
		scene: SceneState,
		assetId: AssetId,
		beforeRaster: LayerRaster,
		wasSolid: Boolean,
		nextRaster: LayerRaster,
		expansion: PaintAssetExpansion?,
		touchedMask: BitMask,
		sharedLayers: List<String>,
		sharedMeshes: List<String>,
		targetLayerId: String?,
		targetMeshId: String?,
		alphaThreshold: Int,
		references: List<PaintReferenceRect>,
	): AssetPaintResult {
		val isNowSolid = isUniformSolidColor(nextRaster)
		val uncollapsedSolid = wasSolid && !isNowSolid
		val padLeft = expansion?.padLeft ?: 0
		val padTop = expansion?.padTop ?: 0
		val padRight = expansion?.padRight ?: 0
		val padBottom = expansion?.padBottom ?: 0
		val expanded = expansion != null

		// Commit updated raster directly into the single AssetPool entry.
		val nextAssets = assets.updateAsset(assetId) { cur ->
			val nextPlacement = if (expansion == null || cur.defaultPlacement == null) cur.defaultPlacement else {
				expandRect(cur.defaultPlacement, beforeRaster.width, beforeRaster.height, expansion)
			}
			cur.copy(
				pixels = DirectRasterPixelData(nextRaster),
				kind = AssetKind.BITMAP,
				svg = null,
				origin = AssetOrigin.PAINTED,
				defaultPlacement = nextPlacement,
			)
		}

		// Update every referencing layer record's canvas rect if the asset expanded (preserving exact visual position).
		val nextRecords = if (expansion == null) source.records else source.records.map { rec ->
			if (rec.assetId != assetId) rec else {
				val oldRect = rec.rect ?: LayerCanvasRect.of(rec.bounds)
				val expandedRect = expandRect(oldRect, beforeRaster.width, beforeRaster.height, expansion)
				val leftInt = floor(expandedRect.left).toInt()
				val topInt = floor(expandedRect.top).toInt()
				val rightInt = ceil(expandedRect.right).toInt().coerceAtLeast(leftInt + 1)
				val bottomInt = ceil(expandedRect.bottom).toInt().coerceAtLeast(topInt + 1)
				val nextBounds = LayerBounds(leftInt, topInt, rightInt - leftInt, bottomInt - topInt)
				val exactInt = expandedRect.left == leftInt.toFloat() && expandedRect.top == topInt.toFloat() &&
					expandedRect.width == nextBounds.width.toFloat() && expandedRect.height == nextBounds.height.toFloat()
				rec.copy(bounds = nextBounds, rect = if (exactInt) null else expandedRect)
			}
		}
		val nextSource = source.withAssets(nextAssets).withRecords(nextRecords)

		// Remap assetUvs on EVERY ArtMeshNode AND update every SceneReferenceNode referencing this asset when resized.
		val shrank = padLeft < 0 || padTop < 0 || padRight < 0 || padBottom < 0
		val nextScene = if (!expanded) scene else {
			scene
				.remapAssetUvs(
					assetId = assetId,
					dx = padLeft.toFloat(),
					dy = padTop.toFloat(),
					clampWidth = if (shrank) nextRaster.width.toFloat() else null,
					clampHeight = if (shrank) nextRaster.height.toFloat() else null,
				)
				.shiftReferenceRects(assetId, beforeRaster.width, beforeRaster.height, padLeft, padTop, padRight, padBottom)
				.let { s ->
					if (s.layers.isEmpty()) s
					else s.copy(layers = s.layers.map { rec ->
						nextRecords.firstOrNull { it.id == rec.id } ?: rec
					})
				}
		}

		// Compute updated canvas rects for SceneState references (and any caller-supplied overlay rects) pointing to assetId.
		val updatedRefRects = if (expansion == null) emptyMap() else buildMap {
			for (ref in nextScene.references) {
				if (ref.assetId == assetId) put(ref.id, ref.rect)
			}
			for (ref in references) {
				if (ref.assetId == assetId) {
					put(ref.id, expandRect(ref.rect, beforeRaster.width, beforeRaster.height, expansion, ref.rotationDeg))
				}
			}
		}

		// Compute explicit mesh-contour overflow bounds without mutating any mesh topology!
		val meshForCheck: ArtMeshNode? = targetMeshId?.let(nextScene::mesh)
			?: targetLayerId?.let { lid -> nextScene.meshes.firstOrNull { it.layerId == lid && it.assetId == assetId } }
			?: nextScene.meshesUsingAsset(assetId).firstOrNull()
		val layerForCheck = (targetLayerId ?: meshForCheck?.layerId)?.let { lid ->
			nextSource.layers.firstOrNull { it.id.raw == lid }
		}
		val overflow = if (meshForCheck != null && meshForCheck.indices.size >= 3) {
			detectMeshOverflow(meshForCheck, nextRaster, touchedMask, alphaThreshold, layerForCheck)
		} else null

		return AssetPaintResult(
			assets = nextAssets,
			source = nextSource,
			scene = nextScene,
			assetId = assetId,
			expansion = expansion,
			meshOverflow = overflow,
			uncollapsedSolid = uncollapsedSolid,
			sharedLayerIds = sharedLayers,
			sharedMeshIds = sharedMeshes,
			updatedReferenceRects = updatedRefRects,
		)
	}

	/**
	 * Checks whether EVERY pixel in [raster] shares one uniform RGBA value (eligible for Blender-style
	 * solid-color / empty-region UV island collapse).
	 *
	 * Does NOT skip `a == 0` pixels: a flat-colored silhouette surrounded by transparent pixels has mixed
	 * transparent and opaque pixels and is therefore NOT a uniform solid color.
	 */
	fun isUniformSolidColor(raster: LayerRaster): Boolean {
		val rgba = raster.rgba
		val n = raster.width * raster.height
		if (n == 0) return true
		val a0 = rgba[3].toInt() and 0xFF
		val r0 = rgba[0].toInt() and 0xFF
		val g0 = rgba[1].toInt() and 0xFF
		val b0 = rgba[2].toInt() and 0xFF
		for (i in 1 until n) {
			val o = i * 4
			val a = rgba[o + 3].toInt() and 0xFF
			if (a != a0) return false
			if (a == 0) continue
			val r = rgba[o].toInt() and 0xFF
			val g = rgba[o + 1].toInt() and 0xFF
			val b = rgba[o + 2].toInt() and 0xFF
			if (r != r0 || g != g0 || b != b0) return false
		}
		return true
	}

	class BitMask private constructor(private val words: LongArray, private val allSet: Boolean = false) {
		fun set(index: Int) {
			if (allSet) return
			words[index ushr 6] = words[index ushr 6] or (1L shl (index and 63))
		}

		fun get(index: Int): Boolean =
			allSet || ((words[index ushr 6] ushr (index and 63)) and 1L) != 0L

		companion object {
			val ALL_SET = BitMask(LongArray(0), allSet = true)
			fun allocate(size: Int): BitMask = BitMask(LongArray((size + 63) ushr 6))
		}
	}

	/**
	 * Rasterizes [mesh]'s triangles in asset pixel space (`mesh.assetUvs`) and finds newly painted visible pixels
	 * (`touchedMask[i] && alpha > alphaThreshold`) lying strictly outside all triangles.
	 */
	fun detectMeshOverflow(
		mesh: ArtMeshNode,
		raster: LayerRaster,
		touchedMask: BitMask,
		alphaThreshold: Int,
		layer: SourceLayer?,
	): PaintOverflowBounds? {
		val w = raster.width
		val h = raster.height
		val covered = rasterizeMeshCoverage(mesh.assetUvs, mesh.indices, w, h)
		return scanOverflowBounds(
			w = w,
			h = h,
			rgba = raster.rgba,
			covered = covered,
			touchedMask = touchedMask,
			alphaThreshold = alphaThreshold,
			layer = layer,
		)
	}

	/**
	 * Live production mesh-overflow inspection: checks whether visible pixels (`alpha > alphaThreshold`) of
	 * [drawable]'s backing asset/layer extend outside its ArtMesh triangles without mutating any mesh or layer.
	 */
	fun detectDrawableOverflow(
		drawable: Drawable,
		rig: BuiltRig,
		source: SourceArt,
		assets: AssetPool,
		atlas: PackedAtlas,
		alphaThreshold: Int = 10,
	): PaintOverflowBounds? {
		val node = SceneStateMapper.meshNodeOf(drawable, rig, source, assets, atlas) ?: return null
		if (node.indices.size < 3) return null
		val effectiveLayerId = node.layerId ?: drawable.textureSourceId?.raw?.let { rig.layerIdByDrawableId[it] }
		val layer = effectiveLayerId?.let { lid -> source.layers.firstOrNull { it.id.raw == lid } }
		val raster = assets.asset(node.assetId)?.raster ?: layer?.textureLayer?.raster ?: return null
		if (raster.width <= 0 || raster.height <= 0) return null
		val covered = rasterizeMeshCoverage(node.assetUvs, node.indices, raster.width, raster.height)
		return scanOverflowBounds(
			w = raster.width,
			h = raster.height,
			rgba = raster.rgba,
			covered = covered,
			touchedMask = null,
			alphaThreshold = alphaThreshold,
			layer = layer,
		)
	}

	private fun scanOverflowBounds(
		w: Int,
		h: Int,
		rgba: ByteArray,
		covered: BitMask,
		touchedMask: BitMask?,
		alphaThreshold: Int,
		layer: SourceLayer?,
	): PaintOverflowBounds? {
		val space = layer?.let { LayerSpace.of(it) }
		val transform = layer?.transform ?: LayerTransform.IDENTITY
		val rotatedOrTransformed = space != null && !transform.isIdentity
		var minX = w
		var minY = h
		var maxX = -1
		var maxY = -1
		var count = 0
		var cMinX = Float.POSITIVE_INFINITY
		var cMinY = Float.POSITIVE_INFINITY
		var cMaxX = Float.NEGATIVE_INFINITY
		var cMaxY = Float.NEGATIVE_INFINITY

		fun includeCanvasCorner(fx: Float, fy: Float) {
			val cx = transform.x(fx, fy)
			val cy = transform.y(fx, fy)
			if (cx < cMinX) cMinX = cx
			if (cy < cMinY) cMinY = cy
			if (cx > cMaxX) cMaxX = cx
			if (cy > cMaxY) cMaxY = cy
		}

		for (y in 0 until h) {
			val row = y * w
			for (x in 0 until w) {
				val idx = row + x
				if (covered.get(idx)) continue
				if (touchedMask != null && !touchedMask.get(idx)) continue
				val alpha = rgba[idx * 4 + 3].toInt() and 0xFF
				if (alpha <= alphaThreshold) continue
				count++
				if (x < minX) minX = x
				if (y < minY) minY = y
				if (x + 1 > maxX) maxX = x + 1
				if (y + 1 > maxY) maxY = y + 1
				if (rotatedOrTransformed) {
					val fx0 = space.rasterToCanvasX(x.toFloat())
					val fy0 = space.rasterToCanvasY(y.toFloat())
					val fx1 = space.rasterToCanvasX((x + 1).toFloat())
					val fy1 = space.rasterToCanvasY((y + 1).toFloat())
					includeCanvasCorner(fx0, fy0)
					includeCanvasCorner(fx1, fy0)
					includeCanvasCorner(fx1, fy1)
					includeCanvasCorner(fx0, fy1)
				}
			}
		}
		if (count == 0) return null
		val cLeft: Float
		val cTop: Float
		val cRight: Float
		val cBottom: Float
		if (rotatedOrTransformed) {
			cLeft = cMinX; cTop = cMinY; cRight = cMaxX; cBottom = cMaxY
		} else {
			cLeft = space?.rasterToCanvasX(minX.toFloat()) ?: minX.toFloat()
			cTop = space?.rasterToCanvasY(minY.toFloat()) ?: minY.toFloat()
			cRight = space?.rasterToCanvasX(maxX.toFloat()) ?: maxX.toFloat()
			cBottom = space?.rasterToCanvasY(maxY.toFloat()) ?: maxY.toFloat()
		}
		return PaintOverflowBounds(minX, minY, maxX, maxY, count, cLeft, cTop, cRight, cBottom)
	}

	/** Exact scanline triangle coverage in `[0..width) x [0..height)` asset pixel coordinates. */
	fun rasterizeMeshCoverage(assetUvs: FloatArray, indices: IntArray, width: Int, height: Int): BitMask {
		val covered = BitMask.allocate(width * height)
		var t = 0
		while (t + 2 < indices.size) {
			val ia = indices[t] * 2
			val ib = indices[t + 1] * 2
			val ic = indices[t + 2] * 2
			t += 3
			if (ia < 0 || ib < 0 || ic < 0 || ia + 1 >= assetUvs.size || ib + 1 >= assetUvs.size || ic + 1 >= assetUvs.size) continue
			val ax = assetUvs[ia]; val ay = assetUvs[ia + 1]
			val bx = assetUvs[ib]; val by = assetUvs[ib + 1]
			val cx = assetUvs[ic]; val cy = assetUvs[ic + 1]
			val denom = (by - cy) * (ax - cx) + (cx - bx) * (ay - cy)
			if (kotlin.math.abs(denom) < 1e-6f) continue
			val invDenom = 1f / denom
			val x0 = floor(min(ax, min(bx, cx))).toInt().coerceIn(0, width - 1)
			val x1 = ceil(max(ax, max(bx, cx))).toInt().coerceIn(0, width - 1)
			val y0 = floor(min(ay, min(by, cy))).toInt().coerceIn(0, height - 1)
			val y1 = ceil(max(ay, max(by, cy))).toInt().coerceIn(0, height - 1)
			for (y in y0..y1) {
				val py = y + 0.5f
				val row = y * width
				for (x in x0..x1) {
					val px = x + 0.5f
					val w0 = ((by - cy) * (px - cx) + (cx - bx) * (py - cy)) * invDenom
					val w1 = ((cy - ay) * (px - cx) + (ax - cx) * (py - cy)) * invDenom
					val w2 = 1f - w0 - w1
					if (w0 >= -1e-4f && w1 >= -1e-4f && w2 >= -1e-4f) {
						covered.set(row + x)
					}
				}
			}
		}
		return covered
	}

	/** Resolves the source layer backing [targetId] (either a layer ID directly or an ArtMesh/drawable ID). */
	fun sourceLayerFor(
		model: io.github.psd2live.core.RigPreviewModel,
		analysis: io.github.psd2live.core.PipelineAnalysis,
		targetId: String,
	): SourceLayer? {
		analysis.source.layers.firstOrNull { it.id.raw == targetId }?.let { return it }
		val mappedLayerId = model.rig.layerOf(targetId) ?: return null
		return analysis.source.layers.firstOrNull { it.id.raw == mappedLayerId }
	}
}
