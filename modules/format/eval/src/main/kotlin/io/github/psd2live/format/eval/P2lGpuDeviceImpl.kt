/** Internal off-heap staging state and binary command encoder backing `P2lRuntime.GpuDevice` and `GpuSceneEncoder`. */
package io.github.psd2live.format.eval

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.nio.ByteOrder
import java.nio.IntBuffer

internal fun p2lCreateGpuHandle(fallbackMsg: String, create: (MemorySegment, Long) -> MemorySegment): MemorySegment =
	Arena.ofConfined().use { arena ->
		val error = arena.allocate(512L)
		val handle = create(error, 512L)
		if (handle == MemorySegment.NULL) {
			throw IllegalStateException(error.getString(0, Charsets.UTF_8).ifBlank { fallbackMsg })
		}
		handle
	}

internal class P2lGpuDeviceState(
	private val native: P2lNativeBindings,
	var handle: MemorySegment?,
) {
	private val scratchArena: Arena = Arena.ofShared()
	private val fixedScratch: MemorySegment = scratchArena.allocate(64L)
	private var pageIdsSeg: MemorySegment = MemorySegment.NULL
	private var pageIdsCap: Int = 0
	private var uploadArena: Arena = Arena.ofShared()
	private var uploadSeg: MemorySegment = uploadArena.allocate(65_536L, 8L)
	private var uploadCapBytes: Long = 65_536L

	fun h(): MemorySegment = checkNotNull(handle) { "GpuDevice is closed" }

	fun ensureUploadBytes(neededBytes: Long): MemorySegment {
		if (neededBytes <= uploadCapBytes) return uploadSeg
		var nextCap = uploadCapBytes
		while (nextCap < neededBytes) nextCap = nextCap shl 1
		val nextArena = Arena.ofShared()
		val nextSeg = nextArena.allocate(nextCap, 8L)
		val prev = uploadArena
		uploadArena = nextArena
		uploadSeg = nextSeg
		uploadCapBytes = nextCap
		prev.close()
		return nextSeg
	}

	fun uploadTextureInts(
		argbOrBgraInts: IntArray,
		width: Int,
		height: Int,
		format: Int,
		mipmaps: Boolean,
		filtering: Int,
	): Int {
		val count = width.toLong() * height.toLong()
		require(width > 0 && height > 0 && count <= Int.MAX_VALUE / 4 && argbOrBgraInts.size >= count.toInt()) {
			"Invalid int texture dimensions"
		}
		val seg = ensureUploadBytes(count * 4L)
		MemorySegment.copy(argbOrBgraInts, 0, seg, P2L_INT, 0L, count.toInt())
		return native.gpuUploadTexture(h(), seg, width, height, format, mipmaps, filtering)
	}

	fun uploadTextureFromIntWriter(
		width: Int,
		height: Int,
		format: Int,
		mipmaps: Boolean,
		filtering: Int,
		write: (IntBuffer) -> Unit,
	): Int {
		val count = width.toLong() * height.toLong()
		require(width > 0 && height > 0 && count <= Int.MAX_VALUE / 4) {
			"Invalid int texture dimensions"
		}
		val seg = ensureUploadBytes(count * 4L)
		val intBuf = seg.asSlice(0L, count * 4L).asByteBuffer().order(ByteOrder.nativeOrder()).asIntBuffer()
		write(intBuf)
		return native.gpuUploadTexture(h(), seg, width, height, format, mipmaps, filtering)
	}

	fun uploadTextureBytes(
		pixels: ByteArray?,
		width: Int,
		height: Int,
		format: Int,
		mipmaps: Boolean,
		filtering: Int,
	): Int {
		require(width > 0 && height > 0) { "Invalid texture dimensions" }
		if (pixels == null) {
			return native.gpuUploadTexture(h(), MemorySegment.NULL, width, height, format, mipmaps, filtering)
		}
		val byteLenLong = width.toLong() * height.toLong() * 4L
		require(byteLenLong <= Int.MAX_VALUE && pixels.size >= byteLenLong.toInt()) { "Pixel buffer too small" }
		val byteLen = byteLenLong.toInt()
		val seg = ensureUploadBytes(byteLenLong)
		MemorySegment.copy(pixels, 0, seg, P2L_BYTE, 0L, byteLen)
		return native.gpuUploadTexture(h(), seg, width, height, format, mipmaps, filtering)
	}

	fun updateTexture(
		textureId: Int,
		x: Int,
		y: Int,
		width: Int,
		height: Int,
		pixels: ByteArray,
		format: Int,
	): Boolean {
		if (textureId == 0 || width <= 0 || height <= 0) return false
		val byteLenLong = width.toLong() * height.toLong() * 4L
		if (byteLenLong > Int.MAX_VALUE || pixels.size < byteLenLong.toInt()) return false
		val seg = ensureUploadBytes(byteLenLong)
		MemorySegment.copy(pixels, 0, seg, P2L_BYTE, 0L, byteLenLong.toInt())
		return native.gpuUpdateTexture(h(), textureId, x, y, width, height, seg, format)
	}

	fun syncMesh(meshId: Int, positions: FloatArray?, uvs: FloatArray?, indices: IntArray?): Boolean {
		if (meshId == 0) return false
		if (positions == null && uvs == null && indices == null) return true
		val posBytes = (positions?.size?.toLong() ?: 0L) * 4L
		val uvBytes = (uvs?.size?.toLong() ?: 0L) * 4L
		val idxBytes = (indices?.size?.toLong() ?: 0L) * 4L
		val totalBytes = (posBytes + uvBytes + idxBytes).coerceAtLeast(4L)
		val scratch = ensureUploadBytes(totalBytes)
		val posSeg = if (positions != null && posBytes > 0L) {
			scratch.asSlice(0L, posBytes).also {
				MemorySegment.copy(positions, 0, it, P2L_FLOAT, 0L, positions.size)
			}
		} else if (positions != null) scratch.asSlice(0L, 0L) else MemorySegment.NULL
		val uvSeg = if (uvs != null && uvBytes > 0L) {
			scratch.asSlice(posBytes, uvBytes).also {
				MemorySegment.copy(uvs, 0, it, P2L_FLOAT, 0L, uvs.size)
			}
		} else if (uvs != null) scratch.asSlice(0L, 0L) else MemorySegment.NULL
		val idxSeg = if (indices != null && idxBytes > 0L) {
			scratch.asSlice(posBytes + uvBytes, idxBytes).also {
				MemorySegment.copy(indices, 0, it, P2L_INT, 0L, indices.size)
			}
		} else if (indices != null) scratch.asSlice(0L, 0L) else MemorySegment.NULL
		return native.gpuSyncMesh(
			h(),
			meshId,
			posSeg,
			positions?.size ?: 0,
			uvSeg,
			uvs?.size ?: 0,
			idxSeg,
			indices?.size ?: 0,
		)
	}

	fun drawRig(
		targetPtr: MemorySegment,
		rigPtr: MemorySegment,
		pageTextures: IntArray,
		width: Int,
		height: Int,
		scale: Float,
		offsetX: Float,
		offsetY: Float,
	): Boolean {
		val pageSeg = if (pageTextures.isEmpty()) {
			MemorySegment.NULL
		} else {
			if (pageIdsCap < pageTextures.size) {
				val nextCap = maxOf(pageTextures.size, 16)
				pageIdsSeg = scratchArena.allocate(P2L_INT, nextCap.toLong())
				pageIdsCap = nextCap
			}
			MemorySegment.copy(pageTextures, 0, pageIdsSeg, P2L_INT, 0L, pageTextures.size)
			pageIdsSeg
		}
		return native.gpuDrawRig(h(), targetPtr, rigPtr, pageSeg, pageTextures.size, width, height, scale, offsetX, offsetY)
	}

	fun drawCanvasScene(
		targetPtr: MemorySegment,
		width: Int,
		height: Int,
		sx: Float,
		tx: Float,
		sy: Float,
		ty: Float,
		encoder: P2lRuntime.GpuSceneEncoder,
	): Boolean {
		val trSeg = fixedScratch.asSlice(24L, 16L)
		trSeg.set(P2L_FLOAT, 0L, sx)
		trSeg.set(P2L_FLOAT, 4L, tx)
		trSeg.set(P2L_FLOAT, 8L, sy)
		trSeg.set(P2L_FLOAT, 12L, ty)
		val words = encoder.wordCount.toLong()
		val cmdSeg = if (words == 0L) MemorySegment.NULL else encoder.bufferSegment()
		return native.gpuDrawCanvasScene(h(), targetPtr, width, height, trSeg, cmdSeg, words)
	}

	fun ensureTarget(tgtPtr: MemorySegment, width: Int, height: Int, samples: Int, scale: Int): P2lRuntime.GpuTargetInfo? {
		val devPtr = handle ?: return null
		val outTex = fixedScratch.asSlice(0L, 8L)
		val outW = fixedScratch.asSlice(8L, 4L)
		val outH = fixedScratch.asSlice(12L, 4L)
		val outFmt = fixedScratch.asSlice(16L, 4L)
		if (!native.gpuTargetEnsure(devPtr, tgtPtr, width, height, samples, scale, outTex, outW, outH, outFmt)) {
			return null
		}
		return P2lRuntime.GpuTargetInfo(
			nativeTexture = outTex.get(P2L_LONG, 0L),
			capacityWidth = outW.get(P2L_INT, 0L),
			capacityHeight = outH.get(P2L_INT, 0L),
			nativeFormat = outFmt.get(P2L_INT, 0L),
		)
	}

	fun readTargetPixelsInto(tgtPtr: MemorySegment, width: Int, height: Int, out: ByteArray): Boolean {
		val devPtr = handle ?: return false
		if (width <= 0 || height <= 0) return false
		val byteLenLong = width.toLong() * height.toLong() * 4L
		if (byteLenLong > Int.MAX_VALUE || out.size < byteLenLong.toInt()) return false
		val byteLen = byteLenLong.toInt()
		val buf = ensureUploadBytes(byteLenLong)
		if (!native.gpuTargetReadPixels(devPtr, tgtPtr, width, height, buf)) return false
		MemorySegment.copy(buf, P2L_BYTE, 0L, out, 0, byteLen)
		return true
	}

	fun close() {
		val ptr = handle ?: return
		handle = null
		try { native.gpuDestroy(ptr) } catch (_: Exception) {}
		try { uploadArena.close() } catch (_: Exception) {}
		try { scratchArena.close() } catch (_: Exception) {}
	}
}

internal class P2lGpuSceneBuffer(initialWords: Int) {
	private var arena: Arena = Arena.ofShared()
	private var capacityWords: Int = initialWords.coerceAtLeast(256)
	var segment: MemorySegment = arena.allocate(P2L_INT, capacityWords.toLong())
		private set
	var wordCount: Int = 0

	fun reset() {
		wordCount = 0
	}

	private fun ensureExtra(words: Int) {
		val needed = wordCount + words
		if (needed <= capacityWords) return
		var nextCap = capacityWords
		while (nextCap < needed) nextCap = nextCap shl 1
		val nextArena = Arena.ofShared()
		val nextSeg = nextArena.allocate(P2L_INT, nextCap.toLong())
		if (wordCount > 0) {
			MemorySegment.copy(segment, 0L, nextSeg, 0L, wordCount.toLong() * 4L)
		}
		val oldArena = arena
		arena = nextArena
		segment = nextSeg
		capacityWords = nextCap
		oldArena.close()
	}

	private fun putInt(v: Int) {
		segment.set(P2L_INT, wordCount.toLong() * 4L, v)
		wordCount++
	}

	private fun putFloat(v: Float) {
		segment.set(P2L_FLOAT, wordCount.toLong() * 4L, v)
		wordCount++
	}

	private fun putFloats(values: FloatArray, count: Int) {
		if (count <= 0) return
		MemorySegment.copy(values, 0, segment, P2L_FLOAT, wordCount.toLong() * 4L, count)
		wordCount += count
	}

	fun drawLeaf(
		meshId: Int,
		textureId: Int,
		blendMode: Int,
		alphaMode: Int,
		flags: Int,
		opacity: Float,
		multR: Float, multG: Float, multB: Float,
		scrR: Float, scrG: Float, scrB: Float,
		tintR: Float, tintG: Float, tintB: Float, tintA: Float,
		maskMeshIds: IntArray?,
		maskTextureIds: IntArray?,
		maskCount: Int,
	) {
		val hasTint = (flags and P2lRuntime.GPU_LEAF_HAS_TINT) != 0
		val mCount = if (maskMeshIds != null && maskTextureIds != null) maskCount.coerceAtLeast(0) else 0
		ensureExtra(14 + (if (hasTint) 4 else 0) + mCount * 2)
		putInt(P2lRuntime.GPU_CMD_DRAW_LEAF)
		putInt(meshId)
		putInt(textureId)
		putInt(blendMode)
		putInt(alphaMode)
		putInt(flags)
		putFloat(opacity)
		putFloat(multR); putFloat(multG); putFloat(multB)
		putFloat(scrR); putFloat(scrG); putFloat(scrB)
		if (hasTint) {
			putFloat(tintR); putFloat(tintG); putFloat(tintB); putFloat(tintA)
		}
		putInt(mCount)
		if (mCount > 0 && maskMeshIds != null && maskTextureIds != null) {
			for (i in 0 until mCount) {
				putInt(maskMeshIds[i])
				putInt(maskTextureIds[i])
			}
		}
	}

	fun beginGroup(
		blendMode: Int,
		alphaMode: Int,
		flags: Int,
		opacity: Float,
		multR: Float, multG: Float, multB: Float,
		scrR: Float, scrG: Float, scrB: Float,
		maskMeshIds: IntArray?,
		maskTextureIds: IntArray?,
		maskCount: Int,
	) {
		val mCount = if (maskMeshIds != null && maskTextureIds != null) maskCount.coerceAtLeast(0) else 0
		ensureExtra(12 + mCount * 2)
		putInt(P2lRuntime.GPU_CMD_BEGIN_GROUP)
		putInt(blendMode)
		putInt(alphaMode)
		putInt(flags)
		putFloat(opacity)
		putFloat(multR); putFloat(multG); putFloat(multB)
		putFloat(scrR); putFloat(scrG); putFloat(scrB)
		putInt(mCount)
		if (mCount > 0 && maskMeshIds != null && maskTextureIds != null) {
			for (i in 0 until mCount) {
				putInt(maskMeshIds[i])
				putInt(maskTextureIds[i])
			}
		}
	}

	fun endGroup() {
		ensureExtra(1)
		putInt(P2lRuntime.GPU_CMD_END_GROUP)
	}

	fun textureQuad(
		textureId: Int,
		nearest: Boolean,
		alpha: Float,
		c0x: Float, c0y: Float,
		c1x: Float, c1y: Float,
		c2x: Float, c2y: Float,
		c3x: Float, c3y: Float,
		u0: Float, v0: Float,
		u1: Float, v1: Float,
		clipRects: FloatArray?,
	) {
		val clipCount = (clipRects?.size ?: 0) / 4
		val clipFloats = clipCount * 4
		ensureExtra(21 + clipFloats)
		putInt(P2lRuntime.GPU_CMD_TEXTURE_QUAD)
		putInt(textureId)
		putInt(if (nearest) P2lRuntime.GPU_QUAD_NEAREST_MAG else 0)
		putFloat(alpha)
		putFloat(c0x); putFloat(c0y)
		putFloat(c1x); putFloat(c1y)
		putFloat(c2x); putFloat(c2y)
		putFloat(c3x); putFloat(c3y)
		putFloat(u0); putFloat(v0)
		putFloat(u1); putFloat(v0)
		putFloat(u0); putFloat(v1)
		putFloat(u1); putFloat(v1)
		putInt(clipCount)
		if (clipCount > 0 && clipRects != null) {
			putFloats(clipRects, clipFloats)
		}
	}

	fun close() {
		wordCount = 0
		try { arena.close() } catch (_: Exception) {}
	}
}
