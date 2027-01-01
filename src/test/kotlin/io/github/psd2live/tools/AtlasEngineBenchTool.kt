/**
 * Developer benchmark harness (`PSD2LIVE_TOOLS=1`) profiling the hollow-aware AtlasEngine
 * across synthetic ring and concave ArtMeshes for each rotation mode.
 */
package io.github.psd2live.tools

import io.github.psd2live.core.atlas.AtlasEngine
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.asset.AssetId
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.asset.AssetOrigin
import io.github.psd2live.document.asset.AssetPool
import io.github.psd2live.document.asset.DirectRasterPixelData
import io.github.psd2live.document.asset.ImageAsset
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.atlas.AtlasRotationMode
import io.github.psd2live.document.scene.ArtMeshNode
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Developer benchmark harness (`PSD2LIVE_TOOLS=1`) profiling the single unified hollow-aware [AtlasEngine]
 * across 200+ realistic 100+ triangle hollow/concave ArtMeshes on 4096x4096 pages.
 */
object AtlasEngineBenchTool {
	@JvmStatic
	fun main(args: Array<String>) {
		val count = args.firstOrNull()?.toIntOrNull() ?: 240
		val ringCount = (count / 12).coerceAtLeast(16)
		val assets = ArrayList<ImageAsset>(count)
		val meshes = ArrayList<ArtMeshNode>(count)
		for (i in 0 until ringCount) {
			val aid = AssetId("ring_$i")
			val rgba = ByteArray(256 * 256 * 4)
			for (y in 0 until 256) for (x in 0 until 256) {
				val dx = x - 128; val dy = y - 128; val d2 = dx * dx + dy * dy
				if (d2 in (58 * 58)..(126 * 126)) {
					val o = (y * 256 + x) * 4
					rgba[o] = ((x + i * 19) and 0xFF).toByte()
					rgba[o + 1] = ((y + i * 11) and 0xFF).toByte()
					rgba[o + 2] = 180.toByte(); rgba[o + 3] = 255.toByte()
				}
			}
			assets += ImageAsset(aid, "Ring$i", null, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(LayerRaster(256, 256, rgba)))
			val segs = 64
			val pts = FloatArray(segs * 4)
			val idx = IntArray(segs * 6)
			for (k in 0 until segs) {
				val ang = (2.0 * PI * k) / segs
				val c = cos(ang).toFloat(); val s = sin(ang).toFloat()
				pts[k * 4] = (128f + 125f * c).coerceIn(0f, 256f)
				pts[k * 4 + 1] = (128f + 125f * s).coerceIn(0f, 256f)
				pts[k * 4 + 2] = (128f + 62f * c).coerceIn(0f, 256f)
				pts[k * 4 + 3] = (128f + 62f * s).coerceIn(0f, 256f)
				val next = (k + 1) % segs
				val b = k * 6
				idx[b] = k * 2; idx[b + 1] = next * 2; idx[b + 2] = next * 2 + 1
				idx[b + 3] = k * 2; idx[b + 4] = next * 2 + 1; idx[b + 5] = k * 2 + 1
			}
			meshes += ArtMeshNode("ring_$i", "Ring$i", aid, restPositions = pts, assetUvs = pts.copyOf(), indices = idx)
		}
		for (i in ringCount until count) {
			val w = 48 + ((i * 37) % 144)
			val h = 40 + ((i * 53) % 128)
			val aid = AssetId("piece_$i")
			val rgba = ByteArray(w * h * 4)
			for (p in 0 until w * h) {
				val o = p * 4
				rgba[o] = ((p + i) and 0xFF).toByte()
				rgba[o + 1] = ((p * 3 + i) and 0xFF).toByte()
				rgba[o + 2] = 200.toByte(); rgba[o + 3] = 255.toByte()
			}
			assets += ImageAsset(aid, "Piece$i", null, AssetKind.BITMAP, AssetOrigin.PSD_LAYER, DirectRasterPixelData(LayerRaster(w, h, rgba)))
			val tris = 108
			val pts = FloatArray((tris + 1) * 2)
			pts[0] = w * 0.5f; pts[1] = h * 0.5f
			for (k in 0 until tris) {
				val ang = (2.0 * PI * k) / tris
				val wave = 0.72f + 0.28f * sin(ang * (3 + i % 4) + i).toFloat()
				pts[(k + 1) * 2] = (w * 0.5f + w * 0.48f * wave * cos(ang).toFloat()).coerceIn(0f, w.toFloat())
				pts[(k + 1) * 2 + 1] = (h * 0.5f + h * 0.48f * wave * sin(ang).toFloat()).coerceIn(0f, h.toFloat())
			}
			val idx = IntArray(tris * 3)
			for (k in 0 until tris) {
				idx[k * 3] = 0; idx[k * 3 + 1] = k + 1; idx[k * 3 + 2] = if (k + 1 < tris) k + 2 else 1
			}
			meshes += ArtMeshNode("piece_$i", "Piece$i", aid, restPositions = pts, assetUvs = pts.copyOf(), indices = idx)
		}
		val pool = AssetPool(assets = assets)
		for (mode in listOf(AtlasRotationMode.NONE, AtlasRotationMode.ORTHOGONAL_90, AtlasRotationMode.FREE_ANGLE)) {
			val cfg = AtlasPackConfig(pageSize = 4096, maxPages = 8, safetyMarginPx = 3, rotationMode = mode)
			AtlasEngine.solve(pool, meshes.take(16), cfg, AtlasMode.AUTO) // warm-up
			val t0 = System.nanoTime()
			val out = AtlasEngine.solveAndBake(pool, meshes, cfg, AtlasMode.AUTO)
			val ms = (System.nanoTime() - t0) / 1_000_000.0
			println("AtlasEngine [$mode] count=$count pages=${out.plan.pages.size} fit=${out.plan.fit} time=${"%.1f".format(ms)}ms")
		}
	}
}
