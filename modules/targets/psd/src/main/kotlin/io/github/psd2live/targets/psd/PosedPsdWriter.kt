/** Self-contained 8-bit RGB layered PSD writer with PackBits RLE channels. */
package io.github.psd2live.targets.psd

import java.awt.AlphaComposite
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/**
 * Self-contained layered PSD writer for [PosedPsdTarget] (8-bit RGB, PackBits RLE channels,
 * Unicode `luni` names, `lyid` layer IDs, and Section 5 composite preview).
 */
internal object PosedPsdWriter {
	internal enum class BlendKey(val fourCc: String) {
		NORMAL("norm"),
		DARKEN("dark"),
		MULTIPLY("mul "),
		COLOR_BURN("idiv"),
		LINEAR_BURN("lbrn"),
		LIGHTEN("lite"),
		SCREEN("scrn"),
		COLOR_DODGE("div "),
		ADD("lddg"),
		ADD_GLOW("lddg"),
		OVERLAY("over"),
		SOFT_LIGHT("sLit"),
		HARD_LIGHT("hLit"),
		LINEAR_LIGHT("lLit"),
		HUE("hue "),
		COLOR("colr"),
	}

	internal data class Bounds(val left: Int, val top: Int, val width: Int, val height: Int)

	internal class Layer(
		val id: String,
		val name: String,
		val bounds: Bounds,
		val width: Int,
		val height: Int,
		val rgba: ByteArray,
		val blend: BlendKey,
	)

	private data class EncodedChannel(val id: Int, val data: ByteArray)

	private class Record(
		val name: String,
		val blendKey: String,
		val bounds: Bounds,
		val channels: List<EncodedChannel>,
		val layerId: Int,
		val width: Int,
		val height: Int,
		val rgba: ByteArray,
	)

	fun write(width: Int, height: Int, layers: List<Layer>): ByteArray {
		require(width in 1..30000 && height in 1..30000) {
			"PSD canvas dimensions must be between 1 and 30,000 pixels (was ${width}x${height})"
		}
		val emptyChannels = listOf(0, 1, 2, -1).map { chId ->
			EncodedChannel(chId, byteArrayOf(0, 0))
		}
		val usedIds = HashSet<Int>()
		layers.mapNotNullTo(usedIds) { parseLayerId(it.id) }
		var nextId = 1
		fun allocateId(preferred: Int?): Int {
			if (preferred != null) return preferred
			while (nextId in usedIds) nextId++
			return nextId.also { usedIds += it; nextId++ }
		}

		// Input layers are bottom-to-top; allocate IDs in top-to-bottom order matching PsdWriter.
		val records = layers.asReversed().map { layer ->
			val channels = if (layer.width <= 0 || layer.height <= 0) emptyChannels else encodeChannels(layer.width, layer.height, layer.rgba)
			Record(
				name = layer.name,
				blendKey = layer.blend.fourCc,
				bounds = Bounds(layer.bounds.left, layer.bounds.top, layer.width, layer.height),
				channels = channels,
				layerId = allocateId(parseLayerId(layer.id)),
				width = layer.width,
				height = layer.height,
				rgba = layer.rgba,
			)
		}.asReversed()

		val recordBytesList = records.map { record ->
			val addInfo = bytes { out ->
				val luni = encodeUtf16Be(record.name)
				out.writeAscii("8BIM")
				out.writeAscii("luni")
				out.writeInt(4 + luni.size)
				out.writeInt(record.name.length)
				out.write(luni)

				out.writeAscii("8BIM")
				out.writeAscii("lyid")
				out.writeInt(4)
				out.writeInt(record.layerId)
			}
			val nameBytes = record.name.encodeToByteArray().let { if (it.size > 255) it.copyOf(255) else it }
			val namePad = (4 - ((1 + nameBytes.size) % 4)) % 4
			val extraBytes = bytes { out ->
				out.writeInt(0)
				out.writeInt(0)
				out.writeByte(nameBytes.size)
				out.write(nameBytes)
				if (namePad > 0) out.write(ByteArray(namePad))
				out.write(addInfo)
			}
			bytes { out ->
				val b = record.bounds
				out.writeInt(b.top)
				out.writeInt(b.left)
				out.writeInt(b.top + b.height)
				out.writeInt(b.left + b.width)
				out.writeShort(record.channels.size)
				for (ch in record.channels) {
					out.writeShort(ch.id)
					out.writeInt(ch.data.size)
				}
				out.writeAscii("8BIM")
				out.writeAscii(record.blendKey)
				out.writeByte(255)
				out.writeByte(0)
				out.writeByte(0x00)
				out.writeByte(0)
				out.writeInt(extraBytes.size)
				out.write(extraBytes)
			}
		}

		val layerInfoBytes = bytes { out ->
			out.writeShort(records.size)
			for (rec in recordBytesList) out.write(rec)
			for (record in records) for (ch in record.channels) out.write(ch.data)
			if (out.size() % 2 != 0) out.writeByte(0)
		}

		val lmBytes = bytes { out ->
			out.writeInt(layerInfoBytes.size)
			out.write(layerInfoBytes)
			out.writeInt(0)
		}

		val composite = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
		val g = composite.createGraphics()
		try {
			g.color = Color.WHITE
			g.fillRect(0, 0, width, height)
			g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 1f)
			for (record in records) {
				if (record.width > 0 && record.height > 0) {
					g.drawImage(rgbaImage(record.width, record.height, record.rgba), record.bounds.left, record.bounds.top, null)
				}
			}
		} finally {
			g.dispose()
		}
		val rgbPixels = composite.getRGB(0, 0, width, height, null, 0, width)
		val rPlane = ByteArray(width * height)
		val gPlane = ByteArray(width * height)
		val bPlane = ByteArray(width * height)
		for (i in rgbPixels.indices) {
			val p = rgbPixels[i]
			rPlane[i] = ((p ushr 16) and 0xFF).toByte()
			gPlane[i] = ((p ushr 8) and 0xFF).toByte()
			bPlane[i] = (p and 0xFF).toByte()
		}
		val planePackedRows = listOf(rPlane, gPlane, bPlane).map { plane ->
			(0 until height).map { y -> packBits(plane, y * width, width) }
		}
		val section5Bytes = bytes { out ->
			out.writeShort(1)
			for (rows in planePackedRows) for (row in rows) out.writeShort(row.size)
			for (rows in planePackedRows) for (row in rows) out.write(row)
		}

		return bytes { out ->
			out.writeAscii("8BPS")
			out.writeShort(1)
			out.write(ByteArray(6))
			out.writeShort(3)
			out.writeInt(height)
			out.writeInt(width)
			out.writeShort(8)
			out.writeShort(3)
			out.writeInt(0)
			out.writeInt(0)
			out.writeInt(lmBytes.size)
			out.write(lmBytes)
			out.write(section5Bytes)
		}
	}

	private fun parseLayerId(raw: String): Int? =
		if (raw.startsWith("lyid:")) raw.removePrefix("lyid:").toIntOrNull() else null

	private fun encodeChannels(w: Int, h: Int, rgba: ByteArray): List<EncodedChannel> =
		listOf(0 to 0, 1 to 1, 2 to 2, -1 to 3).map { (chId, offset) ->
			val rowCounts = IntArray(h)
			val packedRows = ArrayList<ByteArray>(h)
			val row = ByteArray(w)
			for (y in 0 until h) {
				val base = y * w * 4 + offset
				for (x in 0 until w) row[x] = rgba[base + x * 4]
				val packed = packBits(row)
				packedRows += packed
				rowCounts[y] = packed.size
			}
			val data = bytes { out ->
				out.writeShort(1)
				for (count in rowCounts) out.writeShort(count)
				for (packed in packedRows) out.write(packed)
			}
			EncodedChannel(chId, data)
		}

	private fun packBits(input: ByteArray, offset: Int = 0, length: Int = input.size): ByteArray {
		if (length <= 0) return ByteArray(0)
		val out = ByteArrayOutputStream(length)
		var i = offset
		val end = offset + length
		while (i < end) {
			var runLength = 1
			while (i + runLength < end && runLength < 128 && input[i + runLength] == input[i]) {
				runLength++
			}
			if (runLength >= 2) {
				out.write(1 - runLength)
				out.write(input[i].toInt() and 0xFF)
				i += runLength
			} else {
				var litLength = 1
				while (i + litLength < end && litLength < 128) {
					if (i + litLength + 2 < end &&
						input[i + litLength] == input[i + litLength + 1] &&
						input[i + litLength] == input[i + litLength + 2]
					) {
						break
					}
					litLength++
				}
				out.write(litLength - 1)
				out.write(input, i, litLength)
				i += litLength
			}
		}
		return out.toByteArray()
	}

	private fun encodeUtf16Be(text: String): ByteArray = ByteArray(text.length * 2).apply {
		for (i in text.indices) {
			val c = text[i].code
			this[i * 2] = ((c ushr 8) and 0xFF).toByte()
			this[i * 2 + 1] = (c and 0xFF).toByte()
		}
	}

	private fun rgbaImage(width: Int, height: Int, rgba: ByteArray): BufferedImage {
		val argb = IntArray(width * height) { index ->
			val offset = index * 4
			((rgba[offset + 3].toInt() and 0xff) shl 24) or ((rgba[offset].toInt() and 0xff) shl 16) or
				((rgba[offset + 1].toInt() and 0xff) shl 8) or (rgba[offset + 2].toInt() and 0xff)
		}
		return BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB).also { it.setRGB(0, 0, width, height, argb, 0, width) }
	}

	private fun DataOutputStream.writeAscii(text: String) {
		for (ch in text) writeByte(ch.code)
	}

	private inline fun bytes(block: (DataOutputStream) -> Unit): ByteArray {
		val buffer = ByteArrayOutputStream()
		DataOutputStream(buffer).use(block)
		return buffer.toByteArray()
	}
}
