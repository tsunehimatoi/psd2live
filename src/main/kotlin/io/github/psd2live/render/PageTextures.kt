package io.github.psd2live.render

import org.lwjgl.opengl.GL
import org.lwjgl.opengl.GL11
import org.lwjgl.opengl.GL12
import org.lwjgl.opengl.GL30
import org.lwjgl.opengl.GLCapabilities
import org.lwjgl.system.MemoryUtil
import java.awt.image.BufferedImage
import java.awt.image.ComponentColorModel
import java.awt.image.DataBuffer
import java.awt.image.DataBufferByte
import java.awt.image.DataBufferInt
import java.awt.image.PixelInterleavedSampleModel
import java.awt.image.SinglePixelPackedSampleModel
import java.nio.IntBuffer

/**
 * Atlas page images as premultiplied textures, sampled as the settings ask ([TextureFiltering]); the editing
 * canvas's renderer and the p2lrt preview's upload through here. Runs with the context current.
 */
internal object PageTextures {
	private const val PARALLEL_PIXEL_THRESHOLD = 262_144
	private const val STRIPE_PIXELS = 65_536

	private class ByteInterleavedRaster(
		val data: ByteArray,
		val base: Int,
		val stride: Int,
		val pixelStride: Int,
		val rOffset: Int,
		val gOffset: Int,
		val bOffset: Int,
		val aOffset: Int,
		val premultiplied: Boolean,
	)

	private fun forEachStripe(pixelCount: Int, action: (Int, Int) -> Unit) {
		if (pixelCount <= 0) return
		if (pixelCount >= PARALLEL_PIXEL_THRESHOLD) {
			val stripes = (pixelCount + STRIPE_PIXELS - 1) / STRIPE_PIXELS
			java.util.stream.IntStream.range(0, stripes).parallel().forEach { s ->
				val start = s * STRIPE_PIXELS
				action(start, minOf(start + STRIPE_PIXELS, pixelCount))
			}
		} else {
			action(0, pixelCount)
		}
	}

	private fun forEachRowStripe(width: Int, height: Int, action: (Int, Int) -> Unit) {
		if (width <= 0 || height <= 0) return
		val pixelCount = width.toLong() * height.toLong()
		if (pixelCount >= PARALLEL_PIXEL_THRESHOLD) {
			val rowsPerStripe = maxOf(1, STRIPE_PIXELS / width)
			val stripes = (height + rowsPerStripe - 1) / rowsPerStripe
			java.util.stream.IntStream.range(0, stripes).parallel().forEach { s ->
				val startY = s * rowsPerStripe
				action(startY, minOf(startY + rowsPerStripe, height))
			}
		} else {
			action(0, height)
		}
	}

	internal fun wholeIntRaster(image: BufferedImage, pixelCount: Int): IntArray? {
		val raster = image.raster
		val buffer = raster.dataBuffer as? DataBufferInt ?: return null
		val sample = raster.sampleModel as? SinglePixelPackedSampleModel ?: return null
		val data = buffer.data
		if (buffer.numBanks != 1 || buffer.offset != 0 || raster.parent != null ||
			raster.sampleModelTranslateX != 0 || raster.sampleModelTranslateY != 0 ||
			sample.scanlineStride != image.width || data.size < pixelCount
		) return null
		return data
	}

	private fun byteInterleavedSrgb(image: BufferedImage): ByteInterleavedRaster? {
		val model = image.colorModel as? ComponentColorModel ?: return null
		if (!model.colorSpace.isCS_sRGB || model.transferType != DataBuffer.TYPE_BYTE) return null
		val alpha = model.hasAlpha()
		val expectedBands = if (alpha) 4 else 3
		if (model.numComponents != expectedBands || model.componentSize.any { it != 8 }) return null
		val raster = image.raster
		val sample = raster.sampleModel as? PixelInterleavedSampleModel ?: return null
		val buffer = raster.dataBuffer as? DataBufferByte ?: return null
		if (sample.numBands != expectedBands || buffer.numBanks != 1 || raster.parent != null ||
			raster.sampleModelTranslateX != 0 || raster.sampleModelTranslateY != 0
		) return null
		val offsets = sample.bandOffsets
		if (offsets.size < expectedBands) return null
		val width = image.width
		val height = image.height
		if (width <= 0 || height <= 0) return null
		val stride = sample.scanlineStride
		val step = sample.pixelStride
		val base = buffer.offset
		val rOff = offsets[0]
		val gOff = offsets[1]
		val bOff = offsets[2]
		val aOff = if (alpha) offsets[3] else -1
		val maxBand = maxOf(rOff, gOff, bOff, if (alpha) aOff else 0)
		val minBand = minOf(rOff, gOff, bOff, if (alpha) aOff else 0)
		if (base < 0 || stride < 0 || step <= 0 || minBand < 0) return null
		val lastByte = base.toLong() + (height - 1).toLong() * stride.toLong() + (width - 1).toLong() * step.toLong() + maxBand.toLong()
		if (lastByte >= buffer.data.size.toLong()) return null
		return ByteInterleavedRaster(
			data = buffer.data,
			base = base,
			stride = stride,
			pixelStride = step,
			rOffset = rOff,
			gOffset = gOff,
			bOffset = bOff,
			aOffset = aOff,
			premultiplied = alpha && model.isAlphaPremultiplied,
		)
	}

	/**
	 * Premultiplies straight-alpha ARGB ints (rounded like Skia's premultiply) into a new [IntArray],
	 * parallelized across CPU cores for large atlas pages so EDT texture uploads do not stall.
	 */
	internal fun premultiplyArgb(source: IntArray, pixelCount: Int): IntArray {
		val out = IntArray(pixelCount)
		premultiplyArgbInto(source, pixelCount, IntBuffer.wrap(out))
		return out
	}

	/** Writes the premultiplied ARGB ints into [out] at their absolute indices, writing no extra buffer. */
	internal fun premultiplyArgbInto(source: IntArray, pixelCount: Int, out: IntBuffer) {
		require(pixelCount >= 0) { "Pixel count must not be negative" }
		require(pixelCount <= source.size) { "ARGB buffer does not match its pixel count" }
		require(pixelCount <= out.capacity()) { "Destination does not match its pixel count" }
		forEachStripe(pixelCount) { start, end ->
			for (i in start until end) {
				val c = source[i]
				val a = c ushr 24
				out.put(i, when (a) {
					255 -> c
					0 -> 0
					else -> (a shl 24) or ((((c ushr 16 and 0xff) * a + 127) / 255) shl 16) or
						((((c ushr 8 and 0xff) * a + 127) / 255) shl 8) or (((c and 0xff) * a + 127) / 255)
				})
			}
		}
	}

	/**
	 * Extracts [image] as premultiplied ARGB ints (BGRA8 premul bytes on little-endian), reading integer and
	 * 8-bit sRGB byte-interleaved rasters directly in parallel so large `ImageIO.read` (`TYPE_4BYTE_ABGR` /
	 * `TYPE_3BYTE_BGR`) pages never stall the EDT inside per-pixel [BufferedImage.getRGB].
	 *
	 * Returns [image]'s backing array directly (zero copy) when [image] is a tight [BufferedImage.TYPE_INT_ARGB_PRE];
	 * callers must not mutate the returned array.
	 */
	internal fun toPremultipliedArgb(image: BufferedImage): IntArray {
		val width = image.width
		val height = image.height
		val pixelCount = Math.multiplyExact(width, height)
		val intData = wholeIntRaster(image, pixelCount)
		if (intData != null && image.type == BufferedImage.TYPE_INT_ARGB_PRE) {
			return intData
		}
		if (intData != null && image.type == BufferedImage.TYPE_INT_ARGB) {
			return premultiplyArgb(intData, pixelCount)
		}
		if (intData == null && byteInterleavedSrgb(image) == null) {
			val straight = image.getRGB(0, 0, width, height, null, 0, width)
			premultiplyArgbInto(straight, pixelCount, IntBuffer.wrap(straight))
			return straight
		}
		val out = IntArray(pixelCount)
		writePremultipliedArgbInto(image, intData, pixelCount, IntBuffer.wrap(out))
		return out
	}

	/**
	 * Writes [image]'s pixels as premultiplied ARGB ints into [out] at absolute indices `0 until pixelCount`,
	 * parallelized across CPU cores for large images without allocating intermediate buffers for standard formats.
	 */
	internal fun writePremultipliedArgbInto(
		image: BufferedImage,
		intData: IntArray?,
		pixelCount: Int,
		out: IntBuffer,
	) {
		val width = image.width
		val height = image.height
		require(pixelCount == width * height && pixelCount <= out.capacity()) {
			"Destination buffer does not match ${width}x$height image"
		}
		if (intData != null) {
			when (image.type) {
				BufferedImage.TYPE_INT_ARGB_PRE -> {
					forEachStripe(pixelCount) { start, end ->
						for (i in start until end) out.put(i, intData[i])
					}
					return
				}
				BufferedImage.TYPE_INT_ARGB -> {
					premultiplyArgbInto(intData, pixelCount, out)
					return
				}
				BufferedImage.TYPE_INT_RGB -> {
					forEachStripe(pixelCount) { start, end ->
						for (i in start until end) out.put(i, intData[i] or 0xFF000000.toInt())
					}
					return
				}
				BufferedImage.TYPE_INT_BGR -> {
					forEachStripe(pixelCount) { start, end ->
						for (i in start until end) {
							val c = intData[i]
							out.put(i, 0xFF000000.toInt() or ((c and 0xff) shl 16) or (c and 0x0000ff00) or ((c ushr 16) and 0xff))
						}
					}
					return
				}
			}
		}
		val byteRaster = byteInterleavedSrgb(image)
		if (byteRaster != null) {
			val data = byteRaster.data
			val base = byteRaster.base
			val stride = byteRaster.stride
			val step = byteRaster.pixelStride
			val rOff = byteRaster.rOffset
			val gOff = byteRaster.gOffset
			val bOff = byteRaster.bOffset
			val aOff = byteRaster.aOffset
			val premul = byteRaster.premultiplied
			forEachRowStripe(width, height) { startY, endY ->
				for (y in startY until endY) {
					var src = base + y * stride
					var dst = y * width
					if (aOff < 0) {
						for (x in 0 until width) {
							val r = data[src + rOff].toInt() and 0xff
							val g = data[src + gOff].toInt() and 0xff
							val b = data[src + bOff].toInt() and 0xff
							out.put(dst++, 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b)
							src += step
						}
					} else if (premul) {
						for (x in 0 until width) {
							val a = data[src + aOff].toInt() and 0xff
							val r = data[src + rOff].toInt() and 0xff
							val g = data[src + gOff].toInt() and 0xff
							val b = data[src + bOff].toInt() and 0xff
							out.put(dst++, (a shl 24) or (r shl 16) or (g shl 8) or b)
							src += step
						}
					} else {
						for (x in 0 until width) {
							val a = data[src + aOff].toInt() and 0xff
							out.put(dst++, when (a) {
								0 -> 0
								255 -> 0xFF000000.toInt() or
									((data[src + rOff].toInt() and 0xff) shl 16) or
									((data[src + gOff].toInt() and 0xff) shl 8) or
									(data[src + bOff].toInt() and 0xff)
								else -> {
									val r = ((data[src + rOff].toInt() and 0xff) * a + 127) / 255
									val g = ((data[src + gOff].toInt() and 0xff) * a + 127) / 255
									val b = ((data[src + bOff].toInt() and 0xff) * a + 127) / 255
									(a shl 24) or (r shl 16) or (g shl 8) or b
								}
							})
							src += step
						}
					}
				}
			}
			return
		}
		val straight = image.getRGB(0, 0, width, height, null, 0, width)
		premultiplyArgbInto(straight, pixelCount, out)
	}

	/**
	 * Premultiplies straight-alpha RGBA8888 bytes (rounded like Skia's premultiply) into a new [ByteArray],
	 * parallelized across CPU cores for large rasters.
	 */
	internal fun premultiplyRgba(rgba: ByteArray, pixelCount: Int): ByteArray {
		val out = ByteArray(pixelCount * 4)
		premultiplyRgbaInto(rgba, pixelCount, java.nio.ByteBuffer.wrap(out))
		return out
	}

	/** Writes the premultiplied RGBA bytes into [out] at their absolute indices, writing no extra buffer. */
	internal fun premultiplyRgbaInto(rgba: ByteArray, pixelCount: Int, out: java.nio.ByteBuffer) {
		require(pixelCount >= 0) { "Pixel count must not be negative" }
		require(pixelCount.toLong() * 4 <= rgba.size.toLong()) { "RGBA buffer does not match its pixel count" }
		require(pixelCount.toLong() * 4 <= out.capacity().toLong()) { "Destination does not match its pixel count" }
		forEachStripe(pixelCount) { start, end ->
			for (i in start until end) {
				val o = i * 4
				val a = rgba[o + 3].toInt() and 0xff
				if (a == 0) {
					// The destination may be uninitialized off-heap memory: write transparent black explicitly.
					out.put(o, 0)
					out.put(o + 1, 0)
					out.put(o + 2, 0)
					out.put(o + 3, 0)
				} else if (a == 255) {
					out.put(o, rgba[o])
					out.put(o + 1, rgba[o + 1])
					out.put(o + 2, rgba[o + 2])
					out.put(o + 3, (-1).toByte())
				} else {
					out.put(o, (((rgba[o].toInt() and 0xff) * a + 127) / 255).toByte())
					out.put(o + 1, (((rgba[o + 1].toInt() and 0xff) * a + 127) / 255).toByte())
					out.put(o + 2, (((rgba[o + 2].toInt() and 0xff) * a + 127) / 255).toByte())
					out.put(o + 3, a.toByte())
				}
			}
		}
	}

	/**
	 * [image] as a premultiplied texture, with mipmaps unless [mipmaps] is off. Java's ARGB ints go up as they are,
	 * as BGRA in 8-8-8-8 reversed: the order of an ARGB int's bytes in memory, and the one Windows and NVIDIA drivers
	 * keep textures in. A premultiplied image then needs no pass over its pixels, others convert and premultiply
	 * directly into the staging buffer.
	 */
	fun upload(image: BufferedImage, mipmaps: Boolean, filtering: TextureFiltering): Int {
		val width = image.width
		val height = image.height
		val pixelCount = width * height
		val intData = wholeIntRaster(image, pixelCount)
		val premultipliedDirect = intData != null && image.type == BufferedImage.TYPE_INT_ARGB_PRE && intData.size == pixelCount
		val pixels = if (premultipliedDirect) null else MemoryUtil.memAllocInt(pixelCount)
		try {
			if (pixels != null) {
				writePremultipliedArgbInto(image, intData, pixelCount, pixels)
				// Absolute writes leave the buffer at position 0 with its full limit, as GL expects.
				pixels.position(0)
			}
			val texture = GL11.glGenTextures()
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture)
			GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4)
			clearGlErrors()
			if (pixels != null) GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, width, height, 0, GL12.GL_BGRA, GL12.GL_UNSIGNED_INT_8_8_8_8_REV, pixels)
			else GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, width, height, 0, GL12.GL_BGRA, GL12.GL_UNSIGNED_INT_8_8_8_8_REV, intData!!)
			if (mipmaps) GL30.glGenerateMipmap(GL11.GL_TEXTURE_2D)
			checkTextureUpload(texture, width, height)
			applyFiltering(filtering, mipmaps)
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR)
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE)
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE)
			return texture
		} finally {
			pixels?.let(MemoryUtil::memFree)
		}
	}

	/** Sets the bound texture's minification for [filtering]; [mipmapped] is whether it has mipmaps to filter between. */
	fun applyFiltering(filtering: TextureFiltering, mipmapped: Boolean) {
		val trilinear = mipmapped && filtering.mipmaps
		GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, if (trilinear) GL11.GL_LINEAR_MIPMAP_LINEAR else GL11.GL_LINEAR)
		val most = maxAnisotropy()
		if (most > 1f) GL11.glTexParameterf(GL11.GL_TEXTURE_2D, TEXTURE_MAX_ANISOTROPY,
			if (trilinear) filtering.anisotropy.toFloat().coerceAtMost(most) else 1f)
	}

	/** The capabilities [anisotropyLimit] was read for: one context in the app, one per tool. */
	@Volatile private var anisotropyCapabilities: GLCapabilities? = null
	@Volatile private var anisotropyLimit = 1f

	/** The most anisotropy the current context filters with; 1 without the extension (core in GL 4.6). */
	private fun maxAnisotropy(): Float {
		val caps = GL.getCapabilities()
		if (caps !== anisotropyCapabilities) {
			anisotropyCapabilities = caps
			anisotropyLimit = if (caps.OpenGL46 || caps.GL_ARB_texture_filter_anisotropic || caps.GL_EXT_texture_filter_anisotropic)
				GL11.glGetFloat(MAX_TEXTURE_MAX_ANISOTROPY).coerceAtLeast(1f) else 1f
		}
		return anisotropyLimit
	}

	/** GL 4.6's anisotropic filtering, the same values as the ARB and EXT extensions'. */
	private const val TEXTURE_MAX_ANISOTROPY = 0x84FE
	private const val MAX_TEXTURE_MAX_ANISOTROPY = 0x84FF
}

/**
 * Keeps a renderer's textures on the filtering the settings ask for: [follow] at the start of each draw re-filters
 * them when the setting changed, and [current] is what new textures upload with.
 */
internal class FilteringFollower(private val mipmaps: Boolean) {
	var current: TextureFiltering = wanted()
		private set

	private fun wanted() = if (mipmaps) GraphicsSettings.current.textureFiltering else TextureFiltering.BILINEAR

	fun follow(textures: () -> Sequence<Int>) {
		val wanted = wanted()
		if (wanted == current) return
		current = wanted
		for (texture in textures()) {
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture)
			PageTextures.applyFiltering(wanted, mipmaps)
		}
		GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0)
	}
}
