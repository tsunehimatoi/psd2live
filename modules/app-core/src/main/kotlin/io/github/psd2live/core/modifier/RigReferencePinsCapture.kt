/** Captures workspace reference layers pinned to keyforms into the reference_pins/1 plugin contract. */
package io.github.psd2live.core.modifier

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import io.github.psd2live.document.art.SourceArt
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

/**
 * Captures workspace reference layers pinned to parameter keyforms into the neutral
 * `reference_pins/1` plugin author-context contract. Only invoked for external plugins
 * that explicitly declare `"authorContext": "reference_pins/1"`.
 */
object RigReferencePinsCapture {
	const val SCHEMA = "reference_pins/1"

	fun capture(artwork: SourceArt, pins: Map<String, List<Map<String, Float>>>): ModifierAlgorithmContext {
		val canvas = buildJsonObject {
			put("width", artwork.widthPx.toFloat())
			put("height", artwork.heightPx.toFloat())
		}
		if (pins.isEmpty()) {
			return ModifierAlgorithmContext(buildJsonObject {
				put("schema", SCHEMA)
				put("canvas", canvas)
				put("pins", buildJsonArray {})
			})
		}
		val layerById = artwork.layers.associateBy { it.id.raw }
		val resources = LinkedHashMap<String, ModifierAlgorithmResource>()
		val pinEntries = buildJsonArray {
			for ((layerId, points) in pins.entries.sortedBy { it.key }) {
				val layer = layerById[layerId] ?: continue
				if (points.isEmpty()) continue
				val raster = layer.raster
				if (raster.width <= 0 || raster.height <= 0) continue
				val resKey = "ref:$layerId"
				resources[resKey] = ModifierAlgorithmResource(encodePng(raster.width, raster.height, raster.rgba))
				add(buildJsonObject {
					put("id", layerId)
					put("name", layer.name)
					put("rect", buildJsonObject {
						put("left", layer.bounds.left.toFloat())
						put("top", layer.bounds.top.toFloat())
						put("width", layer.bounds.width.toFloat())
						put("height", layer.bounds.height.toFloat())
					})
					put("width", raster.width)
					put("height", raster.height)
					put("png", resKey)
					put("points", buildJsonArray {
						for (pt in points) {
							add(buildJsonObject {
								for ((paramId, value) in pt.entries.sortedBy { it.key }) {
									if (value.isFinite()) put(paramId, value)
								}
							})
						}
					})
				})
			}
		}
		return ModifierAlgorithmContext(buildJsonObject {
			put("schema", SCHEMA)
			put("canvas", canvas)
			put("pins", pinEntries)
		}, resources)
	}

	private fun encodePng(width: Int, height: Int, rgba: ByteArray): ByteArray {
		val img = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
		val argb = IntArray(width * height)
		for (i in 0 until width * height) {
			val r = rgba[i * 4].toInt() and 0xFF
			val g = rgba[i * 4 + 1].toInt() and 0xFF
			val b = rgba[i * 4 + 2].toInt() and 0xFF
			val a = rgba[i * 4 + 3].toInt() and 0xFF
			argb[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
		}
		img.setRGB(0, 0, width, height, argb, 0, width)
		val out = ByteArrayOutputStream()
		ImageIO.write(img, "png", out)
		return out.toByteArray()
	}
}
