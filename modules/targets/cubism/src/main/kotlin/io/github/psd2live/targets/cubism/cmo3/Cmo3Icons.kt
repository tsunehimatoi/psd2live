/** Builds CMO3 image icon nodes, archive path entries, and UV-cropped raster patches. */
package io.github.psd2live.targets.cubism.cmo3

import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CWritableImage
import io.github.psd2live.targets.cubism.cmo3.format.model.gen.CImageIcon
import io.github.psd2live.targets.cubism.cmo3.format.model.type.FileRef
import io.github.psd2live.targets.cubism.internal.LayerBounds
import io.github.psd2live.targets.cubism.internal.PngCodec
import io.github.psd2live.targets.cubism.internal.RasterImage
import io.github.psd2live.targets.cubism.internal.applyUvAffine
import io.github.psd2live.targets.cubism.internal.cropped
import io.github.psd2live.targets.cubism.internal.fittedInto
import io.github.psd2live.targets.cubism.internal.storedToArtAffineForTile
import kotlin.math.ceil
import kotlin.math.floor

internal object Cmo3Icons {
	val MODEL_ICON_SIZES: List<Int> = listOf(64, 32, 16)

	fun iconPngOf(raster: RasterImage, size: Int): ByteArray = PngCodec.write(raster.fittedInto(size))

	fun iconOf(raster: RasterImage, size: Int, path: String, entries: MutableList<Cmo3FreshFile.PngEntry>): CImageIcon =
		iconOf(iconPngOf(raster, size), size, path, entries)

	fun iconOf(png: ByteArray, size: Int, path: String, entries: MutableList<Cmo3FreshFile.PngEntry>): CImageIcon {
		entries.add(Cmo3FreshFile.PngEntry(path, png))
		return iconReferencing(size, path)
	}

	fun iconReferencing(size: Int, path: String): CImageIcon =
		CImageIcon().apply {
			image =
				CWritableImage().apply {
					width = size
					height = size
					type = "INT_ARGB"
					image = FileRef().apply { archivePath = path }
				}
		}

	fun archivePathOf(icon: Any?): String? = (((icon as? CImageIcon)?.image as? CWritableImage)?.image)?.archivePath

	fun patchOf(raster: RasterImage, artUvs: FloatArray?): RasterImage {
		if (artUvs == null || artUvs.size < 2 || raster.width <= 0 || raster.height <= 0) {
			return raster
		}
		var minU = Float.POSITIVE_INFINITY
		var minV = Float.POSITIVE_INFINITY
		var maxU = Float.NEGATIVE_INFINITY
		var maxV = Float.NEGATIVE_INFINITY
		var componentIndex = 0
		while (componentIndex + 1 < artUvs.size) {
			minU = minOf(minU, artUvs[componentIndex])
			maxU = maxOf(maxU, artUvs[componentIndex])
			minV = minOf(minV, artUvs[componentIndex + 1])
			maxV = maxOf(maxV, artUvs[componentIndex + 1])
			componentIndex += 2
		}
		if (!minU.isFinite() || !minV.isFinite() || !maxU.isFinite() || !maxV.isFinite()) {
			return raster
		}
		val left = floor(minU * raster.width).toInt().coerceIn(0, raster.width - 1)
		val top = floor(minV * raster.height).toInt().coerceIn(0, raster.height - 1)
		val right = ceil(maxU * raster.width).toInt().coerceIn(left + 1, raster.width)
		val bottom = ceil(maxV * raster.height).toInt().coerceIn(top + 1, raster.height)
		return raster.cropped(LayerBounds(left, top, right - left, bottom - top))
	}

	fun artUvsOf(ir: RigIR, drawable: Mesh): FloatArray? {
		val uvs = drawable.geometry?.uvs?.shared()?.takeIf { stored -> stored.isNotEmpty() } ?: return null
		val tileId = drawable.tile ?: return null
		val storedToArt = ir.textures.storedToArtAffineForTile(tileId) ?: return null
		return applyUvAffine(uvs, storedToArt)
	}
}
