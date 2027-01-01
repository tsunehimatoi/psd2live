/** Internal per-thread scratch buffers and native query/render helpers backing `P2lRuntime.Rig`. */
package io.github.psd2live.format.eval

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment

internal class P2lThreadScratch {
	private val fixedArena: Arena = Arena.ofAuto()
	val multiply: MemorySegment = fixedArena.allocate(P2L_FLOAT, 3L)
	val screen: MemorySegment = fixedArena.allocate(P2L_FLOAT, 3L)
	val opacity: MemorySegment = fixedArena.allocate(P2L_FLOAT)
	var ints: MemorySegment = MemorySegment.NULL
	var intsCapacity: Int = 0

	fun ensureInts(minSize: Int): MemorySegment {
		if (intsCapacity < minSize) {
			val next = maxOf(minSize, 256)
			ints = Arena.ofAuto().allocate(P2L_INT, next.toLong())
			intsCapacity = next
		}
		return ints
	}
}

internal val p2lThreadScratch: ThreadLocal<P2lThreadScratch> = ThreadLocal.withInitial(::P2lThreadScratch)

internal fun p2lReadSimColliders(native: P2lNativeBindings, rig: MemorySegment, maxCount: Int): FloatArray =
	Arena.ofConfined().use { arena ->
		val buf = arena.allocate(P2L_FLOAT, maxCount.toLong() * 6L)
		val n = native.simColliders(rig, buf, maxCount).coerceIn(0, maxCount)
		if (n == 0) FloatArray(0) else buf.asSlice(0L, n.toLong() * 24L).toArray(P2L_FLOAT)
	}

internal fun p2lHitTestEx(
	native: P2lNativeBindings,
	rig: MemorySegment,
	meshIds: List<String>,
	x: Float,
	y: Float,
	flags: Int,
): P2lRuntime.HitResult = Arena.ofConfined().use { arena ->
	val area = arena.allocate(P2L_INT)
	val mesh = arena.allocate(P2L_INT)
	val u = arena.allocate(P2L_FLOAT)
	val v = arena.allocate(P2L_FLOAT)
	val occ = arena.allocate(P2L_BYTE)
	val ok = native.hitTestEx(rig, x, y, flags, area, mesh, u, v, occ)
	val areaIdx = area.get(P2L_INT, 0L)
	val meshIdx = mesh.get(P2L_INT, 0L)
	val occFlag = occ.get(P2L_BYTE, 0L).toInt() != 0
	P2lRuntime.HitResult(
		hit = ok,
		hitAreaIndex = areaIdx,
		hitAreaId = if (areaIdx >= 0) native.hitAreaId(rig, areaIdx) else null,
		hitAreaName = if (areaIdx >= 0) native.hitAreaName(rig, areaIdx) else null,
		meshIndex = meshIdx,
		meshId = if (meshIdx in meshIds.indices) meshIds[meshIdx] else null,
		u = u.get(P2L_FLOAT, 0L),
		v = v.get(P2L_FLOAT, 0L),
		occluded = occFlag,
		touchPolicy = if (meshIdx >= 0) native.meshTouchPolicy(rig, meshIdx) else P2lRuntime.TOUCH_PASSTHROUGH,
	)
}

internal fun p2lMeshBounds(native: P2lNativeBindings, rig: MemorySegment, index: Int): FloatArray? =
	Arena.ofConfined().use { arena ->
		val x0 = arena.allocate(P2L_FLOAT)
		val y0 = arena.allocate(P2L_FLOAT)
		val x1 = arena.allocate(P2L_FLOAT)
		val y1 = arena.allocate(P2L_FLOAT)
		if (!native.meshBounds(rig, index, x0, y0, x1, y1)) return null
		floatArrayOf(x0.get(P2L_FLOAT, 0L), y0.get(P2L_FLOAT, 0L), x1.get(P2L_FLOAT, 0L), y1.get(P2L_FLOAT, 0L))
	}

internal fun p2lOccupiedRects(native: P2lNativeBindings, rig: MemorySegment, maxRects: Int): FloatArray =
	Arena.ofConfined().use { arena ->
		val cap = maxRects.coerceIn(1, 64)
		val buf = arena.allocate(P2L_FLOAT, cap.toLong() * 4L)
		val n = native.occupiedRects(rig, buf, cap, cap).coerceIn(0, cap)
		if (n == 0) FloatArray(0) else buf.asSlice(0L, n.toLong() * 16L).toArray(P2L_FLOAT)
	}

internal fun p2lStateMachineStates(native: P2lNativeBindings, rig: MemorySegment): Map<String, String> {
	val count = native.stateMachineCount(rig)
	if (count <= 0) return emptyMap()
	val out = LinkedHashMap<String, String>(count)
	for (i in 0 until count) {
		val smId = native.stateMachineId(rig, i) ?: continue
		val stIdx = native.stateMachineState(rig, i)
		val stId = if (stIdx >= 0) native.stateMachineStateId(rig, i, stIdx) ?: "#$stIdx" else ""
		out[smId] = stId
	}
	return out
}

internal fun p2lSurfaceScreenToUv(
	native: P2lNativeBindings,
	rig: MemorySegment,
	index: Int,
	x: Float,
	y: Float,
	flags: Int,
): Pair<Float, Float>? = Arena.ofConfined().use { arena ->
	val u = arena.allocate(P2L_FLOAT)
	val v = arena.allocate(P2L_FLOAT)
	if (!native.surfaceScreenToUv(rig, index, x, y, flags, u, v)) return null
	u.get(P2L_FLOAT, 0L) to v.get(P2L_FLOAT, 0L)
}

internal fun p2lFrameTelemetry(native: P2lNativeBindings, rig: MemorySegment): P2lRuntime.Telemetry =
	Arena.ofConfined().use { arena ->
		val settled = arena.allocate(P2L_BYTE)
		val wakeup = arena.allocate(P2L_INT)
		val x0 = arena.allocate(P2L_FLOAT)
		val y0 = arena.allocate(P2L_FLOAT)
		val x1 = arena.allocate(P2L_FLOAT)
		val y1 = arena.allocate(P2L_FLOAT)
		if (!native.frameTelemetry(rig, settled, wakeup, x0, y0, x1, y1)) return P2lRuntime.Telemetry(true, -1L)
		P2lRuntime.Telemetry(
			settled = settled.get(P2L_BYTE, 0L).toInt() != 0,
			nextWakeupMs = wakeup.get(P2L_INT, 0L).toLong() and 0xFFFFFFFFL,
		)
	}

internal fun p2lReadRenderOrder(native: P2lNativeBindings, rig: MemorySegment): IntArray {
	val n = native.renderOrder(rig, MemorySegment.NULL, 0)
	if (n <= 0) return IntArray(0)
	val scratch = p2lThreadScratch.get().ensureInts(n)
	native.renderOrder(rig, scratch, n)
	return IntArray(n).also { MemorySegment.copy(scratch, P2L_INT, 0, it, 0, n) }
}

internal fun p2lReadRenderCommands(native: P2lNativeBindings, rig: MemorySegment): IntArray {
	val n = native.renderCommands(rig, MemorySegment.NULL, 0)
	if (n <= 0) return IntArray(0)
	val scratch = p2lThreadScratch.get().ensureInts(n)
	native.renderCommands(rig, scratch, n)
	return IntArray(n).also { MemorySegment.copy(scratch, P2L_INT, 0, it, 0, n) }
}

internal fun p2lReadRenderCommandsInto(native: P2lNativeBindings, rig: MemorySegment, out: IntArray): Int {
	if (out.isEmpty()) return native.renderCommands(rig, MemorySegment.NULL, 0)
	val scratch = p2lThreadScratch.get().ensureInts(out.size)
	val count = native.renderCommands(rig, scratch, out.size)
	val toCopy = minOf(count, out.size)
	if (toCopy > 0) MemorySegment.copy(scratch, P2L_INT, 0, out, 0, toCopy)
	return count
}

internal fun p2lReadMesh(native: P2lNativeBindings, rig: MemorySegment, index: Int): P2lRuntime.Mesh =
	Arena.ofConfined().use { arena ->
		val vertices = native.meshVertexCount(rig, index)
		val countSeg = arena.allocate(P2L_INT)
		val indicesPtr = native.meshIndices(rig, index, countSeg)
		val indexCount = countSeg.get(P2L_INT, 0)
		val indices = if (indicesPtr == MemorySegment.NULL || indexCount <= 0) IntArray(0)
		else indicesPtr.reinterpret(indexCount.toLong() * 4L).toArray(P2L_INT)
		val cullingSeg = arena.allocate(P2L_BYTE)
		val blend = native.meshBlend(rig, index, cullingSeg)
		val invertedSeg = arena.allocate(P2L_BYTE)
		val maskCount = native.meshMasks(rig, index, MemorySegment.NULL, 0, MemorySegment.NULL)
		val masks = if (maskCount > 0) {
			val out = arena.allocate(P2L_INT, maskCount.toLong())
			native.meshMasks(rig, index, out, maskCount, invertedSeg)
			out.toArray(P2L_INT)
		} else {
			native.meshMasks(rig, index, MemorySegment.NULL, 0, invertedSeg)
			IntArray(0)
		}
		val uvs = if (vertices == 0) FloatArray(0) else {
			val uvsPtr = native.meshUvs(rig, index)
			if (uvsPtr == MemorySegment.NULL) FloatArray(0)
			else uvsPtr.reinterpret(vertices.toLong() * 8L).toArray(P2L_FLOAT)
		}
		P2lRuntime.Mesh(
			uvs = uvs,
			indices = indices,
			texture = native.meshTexture(rig, index),
			blend = blend,
			culling = cullingSeg.get(P2L_BYTE, 0).toInt() != 0,
			masks = masks,
			invertMask = invertedSeg.get(P2L_BYTE, 0).toInt() != 0,
			alphaBlend = native.meshAlphaBlend(rig, index),
		)
	}

internal fun p2lReadColors(
	native: P2lNativeBindings,
	rig: MemorySegment,
	index: Int,
	multiply: FloatArray,
	screen: FloatArray,
) {
	val scratch = p2lThreadScratch.get()
	native.meshColors(rig, index, scratch.multiply, scratch.screen)
	multiply[0] = scratch.multiply.get(P2L_FLOAT, 0L)
	multiply[1] = scratch.multiply.get(P2L_FLOAT, 4L)
	multiply[2] = scratch.multiply.get(P2L_FLOAT, 8L)
	screen[0] = scratch.screen.get(P2L_FLOAT, 0L)
	screen[1] = scratch.screen.get(P2L_FLOAT, 4L)
	screen[2] = scratch.screen.get(P2L_FLOAT, 8L)
}

internal fun p2lReadPart(native: P2lNativeBindings, rig: MemorySegment, index: Int): P2lRuntime.Part =
	Arena.ofConfined().use { arena ->
		val blendSeg = arena.allocate(P2L_INT)
		val alphaBlendSeg = arena.allocate(P2L_INT)
		val invertSeg = arena.allocate(P2L_BYTE)
		val group = native.partGroup(rig, index, blendSeg, alphaBlendSeg, invertSeg)
		val maskCount = native.partMasks(rig, index, MemorySegment.NULL, 0)
		val masks = if (maskCount > 0) {
			val out = arena.allocate(P2L_INT, maskCount.toLong())
			native.partMasks(rig, index, out, maskCount)
			out.toArray(P2L_INT)
		} else IntArray(0)
		P2lRuntime.Part(
			group = group,
			blend = blendSeg.get(P2L_INT, 0),
			alphaBlend = alphaBlendSeg.get(P2L_INT, 0),
			invertMask = invertSeg.get(P2L_BYTE, 0).toInt() != 0,
			masks = masks,
		)
	}

internal fun p2lReadPartComposite(
	native: P2lNativeBindings,
	rig: MemorySegment,
	index: Int,
	multiply: FloatArray,
	screen: FloatArray,
): Float {
	val scratch = p2lThreadScratch.get()
	val ok = native.partComposite(rig, index, scratch.opacity, scratch.multiply, scratch.screen).toInt() != 0
	if (!ok) return Float.NaN
	multiply[0] = scratch.multiply.get(P2L_FLOAT, 0L)
	multiply[1] = scratch.multiply.get(P2L_FLOAT, 4L)
	multiply[2] = scratch.multiply.get(P2L_FLOAT, 8L)
	screen[0] = scratch.screen.get(P2L_FLOAT, 0L)
	screen[1] = scratch.screen.get(P2L_FLOAT, 4L)
	screen[2] = scratch.screen.get(P2L_FLOAT, 8L)
	return scratch.opacity.get(P2L_FLOAT, 0L)
}

internal fun p2lReadTexturePng(native: P2lNativeBindings, rig: MemorySegment, index: Int): ByteArray? =
	Arena.ofConfined().use { arena ->
		val lenSeg = arena.allocate(P2L_LONG)
		val ptr = native.texturePng(rig, index, lenSeg, MemorySegment.NULL, MemorySegment.NULL)
		val len = lenSeg.get(P2L_LONG, 0L)
		if (ptr == MemorySegment.NULL || len <= 0L || len > Int.MAX_VALUE.toLong()) null
		else ptr.reinterpret(len).toArray(P2L_BYTE)
	}

internal fun p2lRenderSoftware(
	native: P2lNativeBindings,
	rig: MemorySegment,
	rgba: ByteArray,
	width: Int,
	height: Int,
	transform: FloatArray?,
	straight: Boolean,
	keep: Boolean,
): Boolean {
	require(rgba.size >= width * height * 4) { "RGBA buffer too small" }
	return Arena.ofConfined().use { arena ->
		val buf = arena.allocate(rgba.size.toLong())
		if (keep) MemorySegment.copy(rgba, 0, buf, P2L_BYTE, 0L, rgba.size)
		val xf = if (transform != null && transform.size >= 6) arena.allocateFrom(P2L_FLOAT, *transform) else MemorySegment.NULL
		val flags = (if (straight) P2lRuntime.RENDER_STRAIGHT else 0) or (if (keep) P2lRuntime.RENDER_KEEP else 0)
		val ok = native.render(rig, buf, width, height, xf, flags)
		if (ok) MemorySegment.copy(buf, P2L_BYTE, 0L, rgba, 0, rgba.size)
		ok
	}
}
