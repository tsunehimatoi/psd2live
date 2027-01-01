/** Asset-to-atlas UV projection and exact unprojection helpers for SceneStateMapper. */
package io.github.psd2live.core.scene

import io.github.psd2live.core.AtlasPlacement
import io.github.psd2live.core.LayerSpace
import io.github.psd2live.core.PackedAtlas
import io.github.psd2live.core.modifier.RigModifierRasterAssets
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.art.SourceLayer
import io.github.psd2live.document.atlas.AtlasIslandKind
import io.github.psd2live.document.atlas.AtlasIslandPlacement
import io.github.psd2live.document.atlas.AtlasLayoutPlan
import io.github.psd2live.document.transform
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.PuppetAtlas
import kotlin.math.abs

private class SolidCollapsedTransform(
	val posX: Float,
	val posY: Float,
	val sx: Float,
	val sy: Float,
)

private fun solidCollapsedTransform(
	x: Int,
	y: Int,
	width: Int,
	height: Int,
	sourceWidth: Int,
	sourceHeight: Int,
): SolidCollapsedTransform {
	val rw = sourceWidth.coerceAtLeast(1).toFloat()
	val rh = sourceHeight.coerceAtLeast(1).toFloat()
	val w = width.toFloat()
	val h = height.toFloat()
	val insetX = minOf(1f, w * 0.25f)
	val insetY = minOf(1f, h * 0.25f)
	val innerW = (w - 2f * insetX).coerceAtLeast(0.5f)
	val innerH = (h - 2f * insetY).coerceAtLeast(0.5f)
	return SolidCollapsedTransform(
		posX = x + (w - innerW) * 0.5f,
		posY = y + (h - innerH) * 0.5f,
		sx = innerW / rw,
		sy = innerH / rh,
	)
}

private fun unprojectSolidCollapsedUvs(
	uvs: FloatArray,
	x: Int,
	y: Int,
	width: Int,
	height: Int,
	sourceWidth: Int,
	sourceHeight: Int,
	pageWidth: Int,
	pageHeight: Int,
): FloatArray? {
	val t = solidCollapsedTransform(x, y, width, height, sourceWidth, sourceHeight)
	val hasSpread = uvs.size >= 4 && (2 until uvs.size step 2).any {
		uvs[it] != uvs[0] || uvs[it + 1] != uvs[1]
	}
	if (!hasSpread || t.sx <= 0f || t.sy <= 0f) return null
	val out = FloatArray(uvs.size)
	var i = 0
	while (i + 1 < uvs.size) {
		out[i] = invertCollapsedCoord(uvs[i], t.posX, t.sx, pageWidth)
		out[i + 1] = invertCollapsedCoord(uvs[i + 1], t.posY, t.sy, pageHeight)
		i += 2
	}
	return out
}

private fun invertCollapsedCoord(targetUv: Float, pos: Float, scale: Float, pageSize: Int): Float {
	fun fwd(c: Float): Float = ((pos.toDouble() + c.toDouble() * scale.toDouble()) / pageSize.toDouble()).toFloat()
	val approx = ((targetUv.toDouble() * pageSize - pos.toDouble()) / scale.toDouble()).toFloat()
	if (fwd(approx) == targetUv) return approx
	val halfStep = (Math.ulp(pos + approx * scale) / scale) * 0.5f
	for (k in intArrayOf(1, -1, 2, -2, 3, -3, 4, -4)) {
		val cand = approx + k * halfStep
		if (fwd(cand) == targetUv) return cand
	}
	for (cand in floatArrayOf(Math.nextUp(approx), Math.nextDown(approx))) {
		if (fwd(cand) == targetUv) return cand
	}
	return approx
}

internal fun projectAssetUvsToPlacement(
	assetUvs: FloatArray,
	placement: AtlasPlacement,
	pageWidth: Int,
	pageHeight: Int,
): FloatArray {
	require(pageWidth > 0 && pageHeight > 0) { "Atlas page dimensions must be positive" }
	val pw = pageWidth.toFloat()
	val ph = pageHeight.toFloat()
	val out = FloatArray(assetUvs.size)
	var i = 0
	while (i + 1 < assetUvs.size) {
		val pagePt = placement.toPage(assetUvs[i], assetUvs[i + 1])
		out[i] = pagePt[0] / pw
		out[i + 1] = pagePt[1] / ph
		i += 2
	}
	return out
}

internal fun projectAssetUvsToIsland(
	assetUvs: FloatArray,
	placement: AtlasIslandPlacement,
	pageWidth: Int,
	pageHeight: Int,
	assetWidth: Int,
	assetHeight: Int,
): FloatArray {
	require(pageWidth > 0 && pageHeight > 0) { "Atlas page dimensions must be positive" }
	if (placement.kind == AtlasIslandKind.SOLID_COLLAPSED) {
		val t = solidCollapsedTransform(
			x = placement.x,
			y = placement.y,
			width = placement.width,
			height = placement.height,
			sourceWidth = assetWidth,
			sourceHeight = assetHeight,
		)
		val out = FloatArray(assetUvs.size)
		var i = 0
		while (i + 1 < assetUvs.size) {
			out[i] = ((t.posX.toDouble() + assetUvs[i].toDouble() * t.sx.toDouble()) / pageWidth.toDouble()).toFloat()
			out[i + 1] = ((t.posY.toDouble() + assetUvs[i + 1].toDouble() * t.sy.toDouble()) / pageHeight.toDouble()).toFloat()
			i += 2
		}
		return out
	}
	val pw = pageWidth.toFloat()
	val ph = pageHeight.toFloat()
	val out = FloatArray(assetUvs.size)
	val scratch = FloatArray(2)
	var i = 0
	while (i + 1 < assetUvs.size) {
		placement.assetPixelToPagePixel(assetUvs[i], assetUvs[i + 1], scratch)
		out[i] = scratch[0] / pw
		out[i + 1] = scratch[1] / ph
		i += 2
	}
	return out
}

internal fun computeAssetUvsInternal(
	drawable: Drawable,
	canvasPositions: FloatArray,
	layerId: String?,
	layersById: Map<String, SourceLayer>,
	atlas: PackedAtlas,
	plan: AtlasLayoutPlan?,
	assetRaster: LayerRaster?,
	puppetAtlas: PuppetAtlas?,
): FloatArray {
	val mesh = requireNotNull(drawable.mesh)
	val islandPlacement = plan?.placementForMesh(drawable.id.raw)
		?: drawable.textureSourceId?.raw?.let { plan?.placementForMesh(it) }
	val islandPage = if (islandPlacement != null && plan != null) plan.pages.getOrNull(islandPlacement.page) else null
	if (islandPlacement != null &&
		islandPage != null &&
		islandPage.width > 0 &&
		islandPage.height > 0 &&
		mesh.uvs.size == canvasPositions.size
	) {
		if (islandPlacement.kind == AtlasIslandKind.NORMAL) {
			val pw = islandPage.width.toFloat()
			val ph = islandPage.height.toFloat()
			val out = FloatArray(mesh.uvs.size)
			val pt = FloatArray(2)
			val check = FloatArray(2)
			val invScale = 1f / maxOf(abs(islandPlacement.scaleX), abs(islandPlacement.scaleY), 1e-4f)
			var i = 0
			while (i + 1 < mesh.uvs.size) {
				val targetU = mesh.uvs[i]
				val targetV = mesh.uvs[i + 1]
				val px = targetU * pw
				val py = targetV * ph
				islandPlacement.pagePixelToAssetPixel(px, py, pt)
				var ax = pt[0]
				var ay = pt[1]
				islandPlacement.assetPixelToPagePixel(ax, ay, check)
				if (check[0] / pw != targetU || check[1] / ph != targetV) {
					val stepX = maxOf(Math.ulp(ax), Math.ulp(px) * invScale * 0.5f)
					val stepY = maxOf(Math.ulp(ay), Math.ulp(py) * invScale * 0.5f)
					val candsX = floatArrayOf(ax, Math.nextUp(ax), Math.nextDown(ax), ax + stepX, ax - stepX, ax + 2f * stepX, ax - 2f * stepX)
					val candsY = floatArrayOf(ay, Math.nextUp(ay), Math.nextDown(ay), ay + stepY, ay - stepY, ay + 2f * stepY, ay - 2f * stepY)
					outer@ for (cx in candsX) {
						for (cy in candsY) {
							islandPlacement.assetPixelToPagePixel(cx, cy, check)
							if (check[0] / pw == targetU && check[1] / ph == targetV) {
								ax = cx; ay = cy; break@outer
							}
						}
					}
				}
				out[i] = ax
				out[i + 1] = ay
				i += 2
			}
			return out
		}
		if (islandPlacement.kind == AtlasIslandKind.SOLID_COLLAPSED) {
			val layer = layerId?.let(layersById::get)
			unprojectSolidCollapsedUvs(
				uvs = mesh.uvs,
				x = islandPlacement.x,
				y = islandPlacement.y,
				width = islandPlacement.width,
				height = islandPlacement.height,
				sourceWidth = assetRaster?.width ?: layer?.raster?.width ?: islandPlacement.sourceWidth,
				sourceHeight = assetRaster?.height ?: layer?.raster?.height ?: islandPlacement.sourceHeight,
				pageWidth = islandPage.width,
				pageHeight = islandPage.height,
			)?.let { return it }
		}
	}

	val placement = layerId?.let(atlas.placementByLayerId::get)
	val page = placement?.let { atlas.pages.getOrNull(it.page) }
	if (placement != null && page != null && page.width > 0 && page.height > 0 && mesh.uvs.size == canvasPositions.size) {
		if (!placement.collapsed) {
			val invW = 1f / page.width.toFloat()
			val invH = 1f / page.height.toFloat()
			val layer = layerId.let(layersById::get)
			val space = layer?.let(LayerSpace::of)
			val invTransform = layer?.transform?.takeUnless { it.isIdentity }?.inverse()
			val out = FloatArray(mesh.uvs.size)
			var i = 0
			while (i + 1 < mesh.uvs.size) {
				val targetU = mesh.uvs[i]
				val targetV = mesh.uvs[i + 1]
				if (space != null) {
					val cx = canvasPositions[i]
					val cy = canvasPositions[i + 1]
					val fx = invTransform?.x(cx, cy) ?: cx
					val fy = invTransform?.y(cx, cy) ?: cy
					val exactAx = space.canvasToRasterX(fx)
					val exactAy = space.canvasToRasterY(fy)
					val exactPt = placement.toPage(exactAx, exactAy)
					if (exactPt[0] * invW == targetU && exactPt[1] * invH == targetV) {
						out[i] = exactAx
						out[i + 1] = exactAy
						i += 2
						continue
					}
				}
				val px = targetU * page.width
				val py = targetV * page.height
				val local = placement.toRaster(px, py)
				var ax = local[0]
				var ay = local[1]
				val check = placement.toPage(ax, ay)
				if (check[0] * invW != targetU || check[1] * invH != targetV) {
					val axUp = Math.nextUp(ax); val axDn = Math.nextDown(ax)
					val ayUp = Math.nextUp(ay); val ayDn = Math.nextDown(ay)
					outer@ for (cx in floatArrayOf(ax, axUp, axDn)) {
						for (cy in floatArrayOf(ay, ayUp, ayDn)) {
							val pt = placement.toPage(cx, cy)
							if (pt[0] * invW == targetU && pt[1] * invH == targetV) {
								ax = cx; ay = cy; break@outer
							}
						}
					}
				}
				out[i] = ax
				out[i + 1] = ay
				i += 2
			}
			return out
		}
		val layer = layerId.let(layersById::get)
		unprojectSolidCollapsedUvs(
			uvs = mesh.uvs,
			x = placement.x,
			y = placement.y,
			width = placement.width,
			height = placement.height,
			sourceWidth = assetRaster?.width ?: layer?.raster?.width ?: placement.sourceWidth,
			sourceHeight = assetRaster?.height ?: layer?.raster?.height ?: placement.sourceHeight,
			pageWidth = page.width,
			pageHeight = page.height,
		)?.let { return it }
	}

	// Fallback for modifier-derived tiles (e.g. MouthLipLayer) whose UVs live in puppet.atlas pages
	// rather than the pre-modifier author atlas.
	val tilePlacement = drawable.atlasTileId?.let { puppetAtlas?.tileById?.get(it) }?.placement
	val tilePage = tilePlacement?.let { puppetAtlas?.pages?.getOrNull(it.pageIndex) }
	if (tilePlacement != null && tilePage != null && tilePage.width > 0 && tilePage.height > 0 &&
		mesh.uvs.size == canvasPositions.size && tilePlacement.scaleX != 0f && tilePlacement.scaleY != 0f
	) {
		return RigModifierRasterAssets.unprojectTilePlacementUvs(
			uvs = mesh.uvs,
			tp = tilePlacement,
			pageW = tilePage.width,
			pageH = tilePage.height,
			assetW = assetRaster?.width ?: tilePage.width,
			assetH = assetRaster?.height ?: tilePage.height,
		)
	}
	val layer = layerId?.let(layersById::get)
	if (layer != null) {
		val space = LayerSpace.of(layer)
		val invTransform = layer.transform.takeUnless { it.isIdentity }?.inverse()
		val out = FloatArray(canvasPositions.size)
		var i = 0
		while (i + 1 < canvasPositions.size) {
			val cx = canvasPositions[i]
			val cy = canvasPositions[i + 1]
			val fx = invTransform?.x(cx, cy) ?: cx
			val fy = invTransform?.y(cx, cy) ?: cy
			out[i] = space.canvasToRasterX(fx)
			out[i + 1] = space.canvasToRasterY(fy)
			i += 2
		}
		return out
	}
	return canvasPositions.copyOf()
}
