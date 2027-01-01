/** Duplicates shared atlas slots that map to distinct canvas placements. */
package io.github.psd2live.targets.cubism.cmo3

import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.internal.AtlasPackItem
import io.github.psd2live.targets.cubism.internal.AtlasPackOptions
import io.github.psd2live.targets.cubism.internal.AtlasPackReserve
import io.github.psd2live.targets.cubism.internal.AtlasPackSkipReason
import io.github.psd2live.targets.cubism.internal.PngCodec
import io.github.psd2live.targets.cubism.internal.RasterImage
import io.github.psd2live.targets.cubism.internal.packAtlas

internal object Cmo3AtlasUndedup {
	private const val PACK_GUTTER = 2
	private const val BILINEAR_HALO = 1

	internal class Result(
		val ir: RigIR,
		val pages: List<Cmo3Conversion.AtlasPage>,
		val pageIndexByDrawableId: Map<String, Int>,
		val duplicatedDrawableIds: List<String>,
		val sharedDrawableIds: List<String> = emptyList(),
	)

	private class SlotKey(
		val pageIndex: Int,
		private val uvs: FloatArray,
		private val indices: IntArray,
	) {
		override fun equals(other: Any?): Boolean =
			other is SlotKey &&
				pageIndex == other.pageIndex &&
				uvs.contentEquals(other.uvs) &&
				indices.contentEquals(other.indices)

		override fun hashCode(): Int {
			var result = pageIndex
			result = 31 * result + uvs.contentHashCode()
			result = 31 * result + indices.contentHashCode()
			return result
		}
	}

	private class DuplicationJob(
		val sourcePageIndex: Int,
		val sourceRect: IntArray,
		val drawableIds: List<String>,
		var patchOriginX: Int = sourceRect[0],
		var patchOriginY: Int = sourceRect[1],
	)

	fun undeduplicate(
		ir: RigIR,
		pages: List<Cmo3Conversion.AtlasPage>,
		pageIndexByDrawableId: Map<String, Int>,
		canvasBase: Cmo3CanvasBase = Cmo3CanvasBase(ir),
	): Result {
		val placementsBySlot = LinkedHashMap<SlotKey, LinkedHashMap<List<Long>, MutableList<String>>>()
		val rectBySlot = HashMap<SlotKey, IntArray>()
		for (mesh in ir.meshes) {
			val pageIndex = pageIndexByDrawableId[mesh.id] ?: continue
			val page = pages.getOrNull(pageIndex) ?: continue
			val geometry = mesh.geometry ?: continue
			val uvs = geometry.uvs.shared()
			val positions = canvasBase.of(mesh) ?: continue
			val indices = geometry.indices.shared()
			val rect = Cmo3ImageChainBuilder.patchRectOf(uvs, page.width, page.height) ?: continue
			val slotKey = SlotKey(pageIndex, uvs, indices)
			rectBySlot[slotKey] = rect
			val fit = fitAtlasPageToCanvasTransform(uvs, positions, page.width, page.height)
			val placementKey =
				listOf(
					Math.round(fit.m00.toDouble() * 1024),
					Math.round(fit.m01.toDouble() * 1024),
					Math.round(fit.m10.toDouble() * 1024),
					Math.round(fit.m11.toDouble() * 1024),
					Math.round(fit.m02.toDouble()),
					Math.round(fit.m12.toDouble()),
				)
			placementsBySlot
				.getOrPut(slotKey) { LinkedHashMap() }
				.getOrPut(placementKey) { ArrayList() }
				.add(mesh.id)
		}

		val jobs = ArrayList<DuplicationJob>()
		for ((slotKey, placements) in placementsBySlot) {
			if (placements.size < 2) {
				continue
			}
			for ((placementIndex, drawableIds) in placements.values.withIndex()) {
				if (placementIndex == 0) {
					continue
				}
				jobs.add(DuplicationJob(slotKey.pageIndex, rectBySlot.getValue(slotKey), drawableIds))
			}
		}
		if (jobs.isEmpty()) {
			return Result(ir, pages, pageIndexByDrawableId, emptyList())
		}

		val pageCap = maxOf(1024, pages.maxOf { page -> maxOf(page.width, page.height) })
		val decodedPages = HashMap<Int, RasterImage>()
		val jobByKey = LinkedHashMap<String, DuplicationJob>()
		val items =
			jobs.map { job ->
				val sourcePage = decodedPages.getOrPut(job.sourcePageIndex) { PngCodec.read(pages[job.sourcePageIndex].pngBytes) }
				val key = job.drawableIds.first()
				jobByKey[key] = job
				val baseWidth = job.sourceRect[2] - job.sourceRect[0]
				val baseHeight = job.sourceRect[3] - job.sourceRect[1]
				// Include a 1-texel bilinear halo from the source page (clamped at page edges to match
				// CLAMP_TO_EDGE) so UVs that land within 0.5px of a patch boundary sample the exact same
				// neighbor texels as on the original page instead of bleeding transparent gutter pixels.
				val haloX = if (baseWidth + 2 * BILINEAR_HALO + 2 * PACK_GUTTER <= pageCap) BILINEAR_HALO else 0
				val haloY = if (baseHeight + 2 * BILINEAR_HALO + 2 * PACK_GUTTER <= pageCap) BILINEAR_HALO else 0
				val patchLeft = job.sourceRect[0] - haloX
				val patchTop = job.sourceRect[1] - haloY
				val width = baseWidth + 2 * haloX
				val height = baseHeight + 2 * haloY
				job.patchOriginX = patchLeft
				job.patchOriginY = patchTop
				AtlasPackItem(
					key,
					width,
					height,
					cutPatch(sourcePage, patchLeft, patchTop, width, height),
					reserve = AtlasPackReserve(0, 0, width, height),
				)
			}
		val packed =
			packAtlas(
				items,
				AtlasPackOptions(
					maxPageSize = pageCap,
					gutter = PACK_GUTTER,
					extrude = 0,
					allowRotation = false,
					powerOfTwoPages = true,
					squarePages = true,
					shrinkPages = true,
					alphaThreshold = 1,
				),
			)

		val newPageIndexByDrawableId = HashMap(pageIndexByDrawableId)
		val remapByDrawableId = HashMap<String, FloatArray>()
		val duplicatedIds = ArrayList<String>()
		for (placement in packed.placements) {
			check(placement.quarterTurns == 0) { "the un-dedup packs without rotation" }
			val job = jobByKey.getValue(placement.key)
			val sourcePage = pages[job.sourcePageIndex]
			val page = packed.pages[placement.pageIndex]
			val pageIndex = pages.size + placement.pageIndex
			val deltaX = (placement.pageX - job.patchOriginX - placement.trimLeft).toFloat()
			val deltaY = (placement.pageY - job.patchOriginY - placement.trimTop).toFloat()
			for (drawableId in job.drawableIds) {
				newPageIndexByDrawableId[drawableId] = pageIndex
				remapByDrawableId[drawableId] =
					floatArrayOf(deltaX, deltaY, sourcePage.width.toFloat(), sourcePage.height.toFloat(), page.width.toFloat(), page.height.toFloat())
				duplicatedIds.add(drawableId)
			}
		}
		val sharedIds =
			packed.skipped
				.filter { skip -> skip.reason == AtlasPackSkipReason.LargerThanPage }
				.flatMap { skip -> jobByKey.getValue(skip.key).drawableIds }
		val builtPages = pages + packed.pages.parallelStream().map { page -> Cmo3Conversion.AtlasPage(PngCodec.write(page), page.width, page.height) }.toList()

		val remappedMeshes =
			ir.meshes.map { mesh ->
				val remap = remapByDrawableId[mesh.id] ?: return@map mesh
				val geometry = mesh.geometry ?: return@map mesh
				val uvs = geometry.uvs.shared()
				val newUvs = FloatArray(uvs.size)
				var componentIndex = 0
				while (componentIndex + 1 < uvs.size) {
					newUvs[componentIndex] = (uvs[componentIndex] * remap[2] + remap[0]) / remap[4]
					newUvs[componentIndex + 1] = (uvs[componentIndex + 1] * remap[3] + remap[1]) / remap[5]
					componentIndex += 2
				}
				mesh.copy(geometry = MeshGeometry(geometry.positions, Floats.wrap(newUvs), geometry.indices))
			}
		return Result(
			ir.copy(meshes = remappedMeshes),
			builtPages,
			newPageIndexByDrawableId,
			duplicatedIds,
			sharedIds,
		)
	}

	private fun cutPatch(page: RasterImage, originX: Int, originY: Int, width: Int, height: Int): ByteArray {
		val rgba = ByteArray(width * height * 4)
		val maxX = page.width - 1
		val maxY = page.height - 1
		val fastInside = originX >= 0 && originY >= 0 && originX + width <= page.width && originY + height <= page.height
		if (fastInside) {
			for (rowIndex in 0 until height) {
				val sourceOffset = ((originY + rowIndex) * page.width + originX) * 4
				page.rgba.copyInto(rgba, rowIndex * width * 4, sourceOffset, sourceOffset + width * 4)
			}
			return rgba
		}
		for (rowIndex in 0 until height) {
			val sy = (originY + rowIndex).coerceIn(0, maxY)
			val dstRow = rowIndex * width * 4
			val srcRow = sy * page.width * 4
			for (colIndex in 0 until width) {
				val sx = (originX + colIndex).coerceIn(0, maxX)
				val srcOff = srcRow + sx * 4
				val dstOff = dstRow + colIndex * 4
				rgba[dstOff] = page.rgba[srcOff]
				rgba[dstOff + 1] = page.rgba[srcOff + 1]
				rgba[dstOff + 2] = page.rgba[srcOff + 2]
				rgba[dstOff + 3] = page.rgba[srcOff + 3]
			}
		}
		return rgba
	}
}
