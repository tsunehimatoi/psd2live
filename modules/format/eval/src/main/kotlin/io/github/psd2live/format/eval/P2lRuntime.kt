/** Public JDK FFM facade for the native PSD2Live runtime (`p2l_runtime`), GPU backend, and scene encoder. */
package io.github.psd2live.format.eval

import io.github.psd2live.format.model.RigIR
import java.io.File
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.IntBuffer
import java.nio.file.Path

/**
 * The PSD2Live runtime (runtime/, a native library) loaded through the JDK Foreign Function & Memory API.
 * [locate] finds it from the `psd2live.runtime.library` system property, the `PSD2LIVE_RUNTIME` environment
 * variable (a file or a directory), the `psd2live.runtime.dir` system property, a packaged app's resources
 * directory, or the library path.
 */
public class P2lRuntime private constructor(private val native: P2lNativeBindings) {
	/** The library's build version, `major.minor.patch`. */
	public val version: String get() = native.version()

	/** The ABI the library implements, `major shl 16 or minor`. */
	public val abiVersion: Int get() = native.abiVersion()

	/** Whether the loaded runtime exposes native per-mesh host opacity overrides (`p2l_set_mesh_opacity`, ABI 1.10+). */
	public val meshOpacitySupported: Boolean get() = native.supportsMeshOpacity()

	/** Whether the loaded runtime exposes native per-mesh host draw-order overrides (`p2l_set_mesh_draw_order`, ABI 1.10+). */
	public val meshDrawOrderSupported: Boolean get() = native.supportsMeshDrawOrder()

	/** Whether this `p2l_runtime` binary was compiled with the optional Cubism `.moc3` host layer (`false` by default). */
	public val cubismHostEnabled: Boolean get() = native.cubismHostEnabled()

	/** Active `Live2DCubismCore` `csmGetVersion()` word (`major shl 24 or minor shl 16 or patch`), or `0` when none is loaded. */
	public val cubismCoreVersion: Int get() = native.cubismCoreVersion()

	/** Configures or reloads a user-installed `Live2DCubismCore` shared library or extracted SDK folder; `null` auto-discovers. */
	public fun setCubismCore(libraryPath: String? = null): Int = p2lSetCubismCore(native, libraryPath)

	/** Loads a compiled `.p2lrt`, `.moc3`, or `.zip` rig; throws [IllegalArgumentException] on failure. */
	public fun load(bytes: ByteArray): Rig = Rig(p2lLoadRigBytes(native, bytes))

	public fun load(ir: RigIR): Rig = load(p2lEncodeIr(ir))

	/** Loads a `.p2lrt`, `.model3.json`, `.moc3`, `.zip` file or model directory from disk. */
	public fun loadFile(path: Path): Rig = Rig(p2lLoadRigFile(native, path))

	/** Reads a model once; instances share its immutable data and fitted skinning, with independent poses and simulation. */
	public fun loadModel(bytes: ByteArray): Model = Model(p2lLoadModelBytes(native, bytes))

	/** Reads a `.p2lrt`, `.model3.json`, `.moc3`, `.zip` file or model directory into a shared [Model]. */
	public fun loadModelFile(path: Path): Model = Model(p2lLoadModelFile(native, path))

	public inner class Model internal constructor(private var handle: MemorySegment?) : AutoCloseable {
		@Synchronized public fun createRig(): Rig = Arena.ofConfined().use { arena ->
			val error = arena.allocate(512L)
			val rig = native.rigCreate(checkNotNull(handle) { "The model is closed" }, error, 512L)
			if (rig == MemorySegment.NULL) {
				throw IllegalArgumentException(error.getString(0, Charsets.UTF_8))
			}
			Rig(rig)
		}

		@Synchronized override fun close() {
			handle?.let(native::modelFree)
			handle = null
		}
	}

	/** One loaded rig (`.p2lrt` or Cubism `.moc3` / `.model3.json`). Not thread-safe; [close] frees it. */
	public inner class Rig internal constructor(private var handle: MemorySegment?) : AutoCloseable {
		private fun h(): MemorySegment = checkNotNull(handle) { "The rig is closed" }
		internal fun nativeHandle(): MemorySegment = h()

		public val parameterIds: List<String> = List(native.parameterCount(h())) { native.parameterId(h(), it)!! }
		public val meshIds: List<String> = List(native.meshCount(h())) { native.meshId(h(), it)!! }
		public val clipIds: List<String> = List(native.clipCount(h())) { native.clipId(h(), it)!! }
		public val clipGroups: List<String> = List(clipIds.size) { native.clipGroup(h(), it).orEmpty() }
		public val expressionIds: List<String> = List(native.expressionCount(h())) { native.expressionId(h(), it).orEmpty() }
		public val partIds: List<String> = List(native.partCount(h())) { native.partId(h(), it)!! }
		private val parameterIndex = parameterIds.withIndex().associate { it.value to it.index }
		private val parameterValuesSegment: MemorySegment =
			if (parameterIds.isEmpty()) MemorySegment.NULL
			else native.parameterValues(h()).reinterpret(parameterIds.size.toLong() * 4L)
		private val meshVertexCounts: IntArray = IntArray(meshIds.size) { native.meshVertexCount(h(), it) }
		private val vertexBufferAddresses: LongArray = LongArray(meshIds.size)
		private val vertexBuffers: Array<ByteBuffer?> = arrayOfNulls(meshIds.size)
		private val cachedAdvancedAvailable: Int = native.advancedAvailable(h())

		/** [MODEL_P2LRT] (1) or [MODEL_CUBISM] (2). */
		public val modelKind: Int get() = native.modelKind(h())

		/** Cubism `.moc3` format version (1..6) for a Cubism model, or `0` for `.p2lrt`. */
		public val mocVersion: Int get() = native.mocVersion(h())

		/** Whether clips, behaviors, poses, physics and simulations are currently at rest. */
		public val settled: Boolean get() = native.settled(h())

		/** The values the next update reads and writes, one per parameter. */
		public var values: FloatArray
			get() {
				h()
				return if (parameterIds.isEmpty()) FloatArray(0) else parameterValuesSegment.toArray(P2L_FLOAT)
			}
			set(value) {
				h()
				require(value.size == parameterIds.size) { "One value per parameter" }
				if (value.isNotEmpty()) MemorySegment.copy(value, 0, parameterValuesSegment, P2L_FLOAT, 0, value.size)
			}

		/** Sets the named parameters, leaving the others as they are. */
		public fun set(parameters: Map<String, Float>) {
			if (parameterIds.isEmpty() || parameters.isEmpty()) return
			val v = values
			for ((id, value) in parameters) parameterIndex[id]?.let { v[it] = value }
			values = v
		}

		public fun setParameterOverride(index: Int, value: Float, weight: Float = 1f): Boolean =
			native.setParameterOverride(h(), index, value, weight)

		public fun clearParameterOverrides(): Unit = native.clearParameterOverrides(h())

		/** Clears host override groups selected by [mask] (`OVERRIDE_*` bitmask; defaults to [OVERRIDE_ALL]). */
		public fun clearOverrides(mask: Int = OVERRIDE_ALL): Unit = native.clearOverrides(h(), mask)

		/** Resets all rig parameters back to their compiled default values. */
		public fun resetParameters(): Unit = native.resetParameters(h())

		/** Returns the index of clip [id], or `-1` when absent. */
		public fun clipIndex(id: String): Int = Arena.ofConfined().use { arena ->
			native.clipIndex(h(), arena.allocateFrom(id))
		}

		/** Returns the index of mesh [id], or `-1` when absent. */
		public fun meshIndex(id: String): Int = Arena.ofConfined().use { arena ->
			native.meshIndex(h(), arena.allocateFrom(id))
		}

		/** Returns the index of part [id], or `-1` when absent. */
		public fun partIndex(id: String): Int = Arena.ofConfined().use { arena ->
			native.partIndex(h(), arena.allocateFrom(id))
		}

		/** Returns the index of bone [id], or `-1` when absent. */
		public fun boneIndex(id: String): Int = Arena.ofConfined().use { arena ->
			native.boneIndex(h(), arena.allocateFrom(id))
		}

		/** Returns the index of expression [id], or `-1` when absent. */
		public fun expressionIndex(id: String): Int = Arena.ofConfined().use { arena ->
			native.expressionIndex(h(), arena.allocateFrom(id))
		}

		/** Returns the index of hit area [id], or `-1` when absent. */
		public fun hitAreaIndex(id: String): Int = Arena.ofConfined().use { arena ->
			native.hitAreaIndex(h(), arena.allocateFrom(id))
		}

		/** Returns the index of surface [id], or `-1` when absent. */
		public fun surfaceIndex(id: String): Int = Arena.ofConfined().use { arena ->
			native.surfaceIndex(h(), arena.allocateFrom(id))
		}

		/** Active fade weight (`0f..1f`) of expression [index], `0f` when inactive, or `Float.NaN` when out of range. */
		public fun expressionWeight(index: Int): Float = native.expressionWeight(h(), index)

		/** Host priority set for expression [index], or `0` until set or when out of range. */
		public fun expressionPriority(index: Int): Int = native.expressionPriority(h(), index)

		/** Why a call panicked inside the runtime, after which the rig answers nothing; null while it works. */
		public val failure: String? get() = native.rigFailure(h())

		/** Deforms the rig at [values]; throws [IllegalStateException] when the runtime fails on it. */
		public fun evaluate() {
			native.evaluate(h())
			checkWorking()
		}

		/** Advances clips, behaviors and physics by [dt] seconds, then evaluates; throws as [evaluate] does. */
		public fun update(dt: Float) {
			native.update(h(), dt)
			checkWorking()
		}

		/** Runs only the specified [stages] (`STAGE_*` bitmask) by [dt] seconds, then evaluates. */
		public fun updateStages(dt: Float, stages: Int) {
			native.updateStages(h(), dt, stages)
			checkWorking()
		}

		/** Advances only live simulation over the host's complete pose; motion and physics are already composed by the host. */
		public fun updateSimulation(dt: Float) {
			updateStages(dt, STAGE_SIM)
		}

		private fun checkWorking() {
			failure?.let { throw IllegalStateException("The PSD2Live runtime failed: $it") }
		}

		public fun resetPhysics(): Unit = native.physicsReset(h())
		public fun stabilizePhysics(): Unit = native.physicsStabilize(h())
		public fun physicsWind(x: Float, y: Float): Unit = native.physicsWind(h(), x, y)
		public fun simWind(x: Float, y: Float): Unit = native.simWind(h(), x, y)
		public fun injectExternalForce(accelX: Float, accelY: Float, impulseX: Float = 0f, impulseY: Float = 0f): Unit =
			native.injectExternalForce(h(), accelX, accelY, impulseX, impulseY)

		public fun simGrabBegin(x: Float, y: Float, radius: Float, compliance: Float = 0.00018f, maxForce: Float = 12000f): Int =
			native.simGrabBegin(h(), x, y, radius, compliance, maxForce)
		public fun simGrabMove(grabId: Int, x: Float, y: Float): Boolean = native.simGrabMove(h(), grabId, x, y)
		public fun simGrabEnd(grabId: Int): Boolean = native.simGrabEnd(h(), grabId)
		public fun simGrabTension(grabId: Int): Float = native.simGrabTension(h(), grabId)

		public fun simColliders(maxCount: Int = 64): FloatArray = p2lReadSimColliders(native, h(), maxCount)

		public fun renderTexture(page: Int, rgba: ByteArray, width: Int, height: Int): Boolean = Arena.ofConfined().use { arena ->
			val buf = arena.allocateFrom(P2L_BYTE, *rgba)
			native.renderTexture(h(), page, buf, width, height)
		}

		public fun hitTestEx(x: Float, y: Float, flags: Int = HIT_ALPHA_MASK or HIT_OCCLUDERS): HitResult =
			p2lHitTestEx(native, h(), meshIds, x, y, flags)

		public fun meshBounds(index: Int): FloatArray? = p2lMeshBounds(native, h(), index)

		public fun occupiedRects(maxRects: Int = 12): FloatArray = p2lOccupiedRects(native, h(), maxRects)

		public val graphInputNames: List<String> get() {
			val count = native.graphInputCount(h())
			return List(count) { i -> native.graphInputName(h(), i) ?: "in$i" }
		}

		public fun graphInputIndex(name: String): Int = Arena.ofConfined().use { arena ->
			native.graphInputIndex(h(), arena.allocateFrom(name))
		}

		public fun graphSetInput(index: Int, value: Float): Boolean = native.graphSetInput(h(), index, value)
		public fun graphInput(index: Int): Float = native.graphInput(h(), index)

		public fun stateMachineStates(): Map<String, String> = p2lStateMachineStates(native, h())

		public val surfaceCount: Int get() = native.surfaceCount(h())
		public fun surfaceId(index: Int): String? = native.surfaceId(h(), index)
		public fun surfaceMesh(index: Int): Int = native.surfaceMesh(h(), index)

		public fun surfaceScreenToUv(index: Int, x: Float, y: Float, flags: Int = HIT_ALPHA_MASK or HIT_OCCLUDERS): Pair<Float, Float>? =
			p2lSurfaceScreenToUv(native, h(), index, x, y, flags)

		public fun frameTelemetry(): Telemetry = p2lFrameTelemetry(native, h())

		public fun lookAt(x: Float, y: Float): Unit = native.lookAt(h(), x, y)
		public fun lipSync(level: Float): Unit = native.lipSync(h(), level)
		public fun setExpression(index: Int): Unit = native.expression(h(), index)

		/** Starts a clip by index (`-1` stops). */
		public fun playIndex(index: Int): Unit = native.play(h(), index)

		/** Starts a clip by id (falling back to the first clip of group [clip]), or stops with null. */
		public fun play(clip: String?) {
			val index = clip?.let { id ->
				val exact = clipIds.indexOf(id)
				val resolved = if (exact >= 0) exact else groupClip(id, 0)
				require(resolved >= 0) { "Unknown clip: $id" }
				resolved
			} ?: -1
			native.play(h(), index)
		}

		public fun playLayer(layer: Int, index: Int, priority: Int): Boolean =
			native.playLayer(h(), layer, index, priority)

		public val clipFinished: Boolean get() = native.clipFinished(h())

		public fun groupClipCount(group: String): Int = Arena.ofConfined().use { arena ->
			native.groupClipCount(h(), arena.allocateFrom(group))
		}

		public fun groupClip(group: String, entry: Int): Int = Arena.ofConfined().use { arena ->
			native.groupClip(h(), arena.allocateFrom(group), entry)
		}

		/** Mesh [index]'s change flags (`MESH_VISIBLE`, `MESH_VERTICES_CHANGED`, ...) since the previous evaluation. */
		public fun meshChanges(index: Int): Int = native.meshChanges(h(), index)

		/** Whether mesh [index] is out of effect at the last evaluation, so that it neither draws nor masks. */
		public fun isInactive(index: Int): Boolean = meshChanges(index) and MESH_INACTIVE != 0

		/** Mesh [index]'s vertices from the last evaluation, canvas pixels with y down. */
		public fun vertices(index: Int): FloatArray {
			val count = meshVertexCounts[index]
			if (count == 0) return FloatArray(0)
			val ptr = native.meshVertices(h(), index)
			if (ptr == MemorySegment.NULL) return FloatArray(0)
			return ptr.reinterpret(count.toLong() * 8L).toArray(P2L_FLOAT)
		}

		/**
		 * Native address of mesh [index]'s vertex buffer (`count * 8` bytes, native float pairs), or `0L` when empty.
		 * Avoids `ByteBuffer` wrapping on hot GPU upload paths.
		 */
		public fun verticesAddress(index: Int): Long {
			if (meshVertexCounts[index] == 0) return 0L
			return native.meshVertices(h(), index).address()
		}

		/**
		 * Mesh [index]'s vertices from the last evaluation as a view of the runtime's own memory (canvas pixels,
		 * y down, native byte order), valid until the next evaluation; null for a mesh without vertices.
		 */
		public fun verticesBuffer(index: Int): ByteBuffer? {
			val count = meshVertexCounts[index]
			if (count == 0) return null
			val ptr = native.meshVertices(h(), index)
			val address = ptr.address()
			if (address == 0L) return null
			val cached = vertexBuffers[index]
			if (cached != null && vertexBufferAddresses[index] == address) {
				cached.clear()
				return cached
			}
			val buf = ptr.reinterpret(count.toLong() * 8L).asByteBuffer().order(ByteOrder.nativeOrder())
			vertexBufferAddresses[index] = address
			vertexBuffers[index] = buf
			return buf
		}

		public fun opacity(index: Int): Float = native.meshOpacity(h(), index)
		/** Host-supplied opacity multiplier for mesh [index] (`1f` unless overridden, `NaN` out of range). */
		public fun meshHostOpacity(index: Int): Float = native.meshHostOpacity(h(), index)
		/** Sets a host opacity multiplier (`0f..1f`) on mesh [index] without deactivating it as a clip mask. */
		public fun setMeshOpacity(index: Int, opacity: Float): Boolean = native.setMeshOpacity(h(), index, opacity)
		/** Host-supplied draw-order override for mesh [index] (`NaN` when not overridden or out of range). */
		public fun meshHostDrawOrder(index: Int): Float = native.meshHostDrawOrder(h(), index)
		/** Sets a host draw-order override on mesh [index]; pass `Float.NaN` to clear. */
		public fun setMeshDrawOrder(index: Int, drawOrder: Float): Boolean = native.setMeshDrawOrder(h(), index, drawOrder)
		/** Writes mesh [index]'s host multiply and screen RGB colors into [multiply] and [screen]; returns `false` when unset or out of range. */
		public fun meshHostColors(index: Int, multiply: FloatArray, screen: FloatArray): Boolean {
			require(multiply.size >= 3 && screen.size >= 3) { "Color buffers need at least 3 floats each" }
			val scratch = p2lThreadScratch.get()
			if (!native.meshHostColors(h(), index, scratch.multiply, scratch.screen)) return false
			multiply[0] = scratch.multiply.get(P2L_FLOAT, 0L)
			multiply[1] = scratch.multiply.get(P2L_FLOAT, 4L)
			multiply[2] = scratch.multiply.get(P2L_FLOAT, 8L)
			screen[0] = scratch.screen.get(P2L_FLOAT, 0L)
			screen[1] = scratch.screen.get(P2L_FLOAT, 4L)
			screen[2] = scratch.screen.get(P2L_FLOAT, 8L)
			return true
		}
		/** Writes part [index]'s host multiply and screen RGB colors into [multiply] and [screen]; returns `false` when unset or out of range. */
		public fun partHostColors(index: Int, multiply: FloatArray, screen: FloatArray): Boolean {
			require(multiply.size >= 3 && screen.size >= 3) { "Color buffers need at least 3 floats each" }
			val scratch = p2lThreadScratch.get()
			if (!native.partHostColors(h(), index, scratch.multiply, scratch.screen)) return false
			multiply[0] = scratch.multiply.get(P2L_FLOAT, 0L)
			multiply[1] = scratch.multiply.get(P2L_FLOAT, 4L)
			multiply[2] = scratch.multiply.get(P2L_FLOAT, 8L)
			screen[0] = scratch.screen.get(P2L_FLOAT, 0L)
			screen[1] = scratch.screen.get(P2L_FLOAT, 4L)
			screen[2] = scratch.screen.get(P2L_FLOAT, 8L)
			return true
		}
		public fun drawOrder(index: Int): Float = native.meshDrawOrder(h(), index)
		public fun partDrawOrder(index: Int): Float = native.partDrawOrder(h(), index)

		/** Mesh indices back to front. */
		public fun renderOrder(): IntArray = p2lReadRenderOrder(native, h())

		/**
		 * [renderOrder] with isolated groups kept: a mesh index, [beginGroup] of a part opening its isolated group,
		 * [END_GROUP] closing it (`p2l_render_commands`).
		 */
		public fun renderCommands(): IntArray = p2lReadRenderCommands(native, h())

		/** Writes [renderCommands] into [out] when it fits and returns the total command count needed. */
		public fun renderCommandsInto(out: IntArray): Int = p2lReadRenderCommandsInto(native, h(), out)

		/** The canvas size in pixels. */
		public val canvas: Pair<Float, Float> = Arena.ofConfined().use { arena ->
			val w = arena.allocate(P2L_FLOAT)
			val hh = arena.allocate(P2L_FLOAT)
			native.canvas(h(), w, hh)
			w.get(P2L_FLOAT, 0) to hh.get(P2L_FLOAT, 0)
		}

		/** Each parameter's default, in [parameterIds] order. */
		public val defaults: FloatArray = Arena.ofConfined().use { arena ->
			val d = arena.allocate(P2L_FLOAT)
			FloatArray(parameterIds.size) { i ->
				native.parameterRange(h(), i, MemorySegment.NULL, MemorySegment.NULL, d)
				d.get(P2L_FLOAT, 0)
			}
		}

		/** The values the last evaluation used, after clips, behaviors, physics and simulation. */
		public val current: FloatArray
			get() {
				if (parameterIds.isEmpty()) return FloatArray(0)
				val ptr = native.parameterCurrent(h())
				if (ptr == MemorySegment.NULL) return values
				return ptr.reinterpret(parameterIds.size.toLong() * 4L).toArray(P2L_FLOAT)
			}

		/** Copies [current] into [out] without allocating; returns the number of values copied. */
		public fun copyCurrentInto(out: FloatArray): Int {
			val count = minOf(out.size, parameterIds.size)
			if (count == 0) return 0
			val ptr = native.parameterCurrent(h())
			val seg = if (ptr == MemorySegment.NULL) parameterValuesSegment else ptr.reinterpret(count.toLong() * 4L)
			MemorySegment.copy(seg, P2L_FLOAT, 0L, out, 0, count)
			return count
		}

		/** Switches the runtime's own behaviors (1 blink, 2 breathing, 4 gaze, 8 lip sync); blinking and breathing start on. */
		public fun behaviors(flags: Int): Unit = native.behaviors(h(), flags)

		/** The advanced features the file offers (1 skin, 2 exact links, 4 simulation, 8 collision). */
		public val advancedAvailable: Int get() = cachedAdvancedAvailable

		/** Turns advanced [features] on, the rest off; returns those now on. */
		public fun setAdvanced(features: Int): Int {
			val enabled = native.setAdvanced(h(), features)
			checkWorking()
			return enabled
		}

		public fun resetSimulation(): Unit = native.simReset(h())

		/** Mesh [index]'s static drawing data: texture coordinates (v down), triangles and how it draws. */
		public fun mesh(index: Int): Mesh = p2lReadMesh(native, h(), index)

		/** Mesh [index]'s multiply and screen colors from the last evaluation, RGB each, into [multiply] and [screen]. */
		public fun colors(index: Int, multiply: FloatArray, screen: FloatArray): Unit =
			p2lReadColors(native, h(), index, multiply, screen)

		/** Part [index]'s static grouping: how it groups its meshes and how its isolated group composites. */
		public fun part(index: Int): Part = p2lReadPart(native, h(), index)

		/**
		 * Part [index]'s isolated group at the last evaluation: its multiply and screen colors, RGB each, into
		 * [multiply] and [screen]; returns its opacity, NaN when there is no such part.
		 */
		public fun partComposite(index: Int, multiply: FloatArray, screen: FloatArray): Float =
			p2lReadPartComposite(native, h(), index, multiply, screen)

		public val textureCount: Int get() = native.textureCount(h())

		/** Embedded PNG bytes for texture [index], or null when external / KTX2 / absent. */
		public fun texturePng(index: Int): ByteArray? = p2lReadTexturePng(native, h(), index)

		/** Software-renders the last evaluation into [rgba] (`width * height * 4` bytes, rows top first). */
		public fun render(
			rgba: ByteArray,
			width: Int,
			height: Int,
			transform: FloatArray? = null,
			straight: Boolean = true,
			keep: Boolean = false,
		): Boolean = p2lRenderSoftware(native, h(), rgba, width, height, transform, straight, keep)

		/** Supplies straight-alpha RGBA8 pixels (`width * height * 4`) to texture [page] for [render]; `null` clears them. */
		public fun setRenderTexture(page: Int, rgba: ByteArray?, width: Int, height: Int): Boolean =
			Arena.ofConfined().use { arena ->
				val seg = if (rgba == null) MemorySegment.NULL else arena.allocateFrom(P2L_BYTE, *rgba)
				native.renderTexture(h(), page, seg, width, height)
			}

		override fun close() {
			handle?.let(native::rigFree)
			handle = null
		}
	}

	/**
	 * How a mesh draws: [blend] is 0 normal, 1 add, 2 multiply as Cubism draws them, 3 to 17 the extended modes
	 * (`p2l_mesh_blend`), [alphaBlend] 0 over, 1 atop, 2 out, 3 conjoint over, 4 disjoint over
	 * (`p2l_mesh_alpha_blend`); [masks] are the meshes that clip it, outside them when [invertMask].
	 */
	public class Mesh(
		public val uvs: FloatArray, public val indices: IntArray, public val texture: Int, public val blend: Int,
		public val culling: Boolean, public val masks: IntArray, public val invertMask: Boolean,
		public val alphaBlend: Int = 0,
	)

	/**
	 * How a part groups its meshes ([group]: [GROUP_PASS_THROUGH], [GROUP_SORTED] or [GROUP_ISOLATED]) and how its
	 * isolated group composites: blend modes as a mesh's, and the meshes masking it (the masking parts' included),
	 * outside them when [invertMask] (`p2l_part_group`, `p2l_part_masks`).
	 */
	public class Part(
		public val group: Int, public val blend: Int, public val alphaBlend: Int, public val invertMask: Boolean,
		public val masks: IntArray,
	)

	public data class HitResult(
		val hit: Boolean,
		val hitAreaIndex: Int,
		val hitAreaId: String?,
		val hitAreaName: String?,
		val meshIndex: Int,
		val meshId: String?,
		val u: Float,
		val v: Float,
		val occluded: Boolean,
		val touchPolicy: Int,
	)

	public data class Telemetry(val settled: Boolean, val nextWakeupMs: Long)

	/** Whether this loaded `p2l_runtime` supports ABI 1.7+ native GPU rendering (`p2l_gpu_*`). */
	public val gpuSupported: Boolean get() = (abiVersion and 0xffff) >= 7 && native.gpuSupported()

	public fun createMetalGpu(mtlDevice: Long, mtlCommandQueue: Long): GpuDevice =
		GpuDevice(p2lCreateGpuHandle("Metal GPU backend unavailable") { err, cap -> native.gpuCreateMetal(mtlDevice, mtlCommandQueue, err, cap) })

	public fun createD3d12Gpu(d3d12Device: Long, d3d12CommandQueue: Long): GpuDevice =
		GpuDevice(p2lCreateGpuHandle("Direct3D 12 GPU backend unavailable") { err, cap -> native.gpuCreateD3d12(d3d12Device, d3d12CommandQueue, err, cap) })

	/** Creates an OpenGL 3.3 Core (or OpenGL ES 3.0 when [isGles]) GPU backend bound to the calling thread's active GL context. */
	public fun createOpenGlGpu(isGles: Boolean = false): GpuDevice =
		GpuDevice(p2lCreateGpuHandle("OpenGL GPU backend unavailable") { err, cap -> native.gpuCreateOpenGlCurrent(isGles, err, cap) })

	public fun createSoftwareGpu(): GpuDevice {
		val handle = native.gpuCreateSoftware()
		if (handle == MemorySegment.NULL) throw IllegalStateException("ABI 1.7 software GPU backend unavailable")
		return GpuDevice(handle)
	}

	public data class GpuTargetInfo(
		public val nativeTexture: Long,
		public val capacityWidth: Int,
		public val capacityHeight: Int,
		public val nativeFormat: Int,
	)

	/**
	 * Native GPU render context sharing the host window's Metal / Direct3D 12 device & command queue
	 * (or running the cross-platform reference software backend). Confined to the window's render thread.
	 */
	public inner class GpuDevice internal constructor(handle: MemorySegment?) : AutoCloseable {
		private val state = P2lGpuDeviceState(native, handle)

		public val isClosed: Boolean get() = state.handle == null
		public val backend: Int get() = native.gpuBackend(state.h())
		public val adapterName: String get() = native.gpuAdapterName(state.h()).orEmpty()

		public fun uploadTexture(
			argbOrBgraInts: IntArray,
			width: Int,
			height: Int,
			format: Int = GPU_PIXEL_BGRA8_PREMUL,
			mipmaps: Boolean = true,
			filtering: Int = GPU_FILTER_TRILINEAR,
		): Int = state.uploadTextureInts(argbOrBgraInts, width, height, format, mipmaps, filtering)

		/**
		 * Uploads an int-packed pixel texture by letting [write] populate this device's reusable off-heap staging
		 * buffer directly, avoiding intermediate 64 MB JVM heap `IntArray` allocations on 4K atlas uploads.
		 */
		public fun uploadTextureFromIntWriter(
			width: Int,
			height: Int,
			format: Int = GPU_PIXEL_BGRA8_PREMUL,
			mipmaps: Boolean = true,
			filtering: Int = GPU_FILTER_TRILINEAR,
			write: (IntBuffer) -> Unit,
		): Int = state.uploadTextureFromIntWriter(width, height, format, mipmaps, filtering, write)

		public fun uploadTexture(
			pixels: ByteArray?,
			width: Int,
			height: Int,
			format: Int = GPU_PIXEL_RGBA8_PREMUL,
			mipmaps: Boolean = true,
			filtering: Int = GPU_FILTER_TRILINEAR,
		): Int = state.uploadTextureBytes(pixels, width, height, format, mipmaps, filtering)

		public fun updateTexture(
			textureId: Int,
			x: Int,
			y: Int,
			width: Int,
			height: Int,
			pixels: ByteArray,
			format: Int = GPU_PIXEL_RGBA8_PREMUL,
		): Boolean = state.updateTexture(textureId, x, y, width, height, pixels, format)

		public fun setTextureFiltering(textureId: Int, filtering: Int): Boolean =
			if (textureId == 0) false else native.gpuSetTextureFiltering(state.h(), textureId, filtering)

		public fun freeTexture(textureId: Int) {
			val ptr = state.handle ?: return
			if (textureId != 0) native.gpuFreeTexture(ptr, textureId)
		}

		public fun syncMesh(
			meshId: Int,
			positions: FloatArray?,
			uvs: FloatArray?,
			indices: IntArray?,
		): Boolean = state.syncMesh(meshId, positions, uvs, indices)

		public fun freeMesh(meshId: Int) {
			val ptr = state.handle ?: return
			if (meshId != 0) native.gpuFreeMesh(ptr, meshId)
		}

		public fun createTarget(): GpuTarget {
			val target = native.gpuTargetCreate(state.h())
			if (target == MemorySegment.NULL) throw IllegalStateException("Failed to create P2lGpuTarget")
			return GpuTarget(target)
		}

		public fun drawRig(
			target: GpuTarget,
			rig: Rig,
			pageTextures: IntArray,
			width: Int,
			height: Int,
			scale: Float,
			offsetX: Float,
			offsetY: Float,
		): Boolean = state.drawRig(target.targetHandle(), rig.nativeHandle(), pageTextures, width, height, scale, offsetX, offsetY)

		public fun drawCanvasScene(
			target: GpuTarget,
			width: Int,
			height: Int,
			sx: Float,
			tx: Float,
			sy: Float,
			ty: Float,
			encoder: GpuSceneEncoder,
		): Boolean = state.drawCanvasScene(target.targetHandle(), width, height, sx, tx, sy, ty, encoder)

		public inner class GpuTarget internal constructor(private var targetPtr: MemorySegment?) : AutoCloseable {
			internal fun targetHandle(): MemorySegment = checkNotNull(targetPtr) { "GpuTarget is closed" }

			public val isClosed: Boolean get() = targetPtr == null

			public fun ensure(width: Int, height: Int, samples: Int = 0, scale: Int = 1): GpuTargetInfo? {
				val tgtPtr = targetPtr ?: return null
				return state.ensureTarget(tgtPtr, width, height, samples, scale)
			}

			/** Returns the OpenGL resolve FBO handle backing this target (0 on non-OpenGL backends or before [ensure]). */
			public fun glFramebuffer(): Int {
				val tgtPtr = targetPtr ?: return 0
				return native.gpuTargetGlFramebuffer(tgtPtr)
			}

			/** Updates the external resource state left on this target's resolve texture by the host graphics engine (e.g. Skia D3D12 `COPY_SOURCE`). */
			public fun notifyNativeState(nativeState: Int) {
				val devPtr = state.handle ?: return
				val tgtPtr = targetPtr ?: return
				native.gpuTargetNotifyState(devPtr, tgtPtr, nativeState)
			}

			/** Reads back top-left [width] × [height] premultiplied RGBA8 pixels directly into [destAddress] (`width * height * 4` bytes). */
			public fun readPixelsToAddress(width: Int, height: Int, destAddress: Long): Boolean {
				val devPtr = state.handle ?: return false
				val tgtPtr = targetPtr ?: return false
				if (destAddress == 0L || width <= 0 || height <= 0) return false
				val byteLen = width.toLong() * height.toLong() * 4L
				val destSeg = MemorySegment.ofAddress(destAddress).reinterpret(byteLen)
				return native.gpuTargetReadPixels(devPtr, tgtPtr, width, height, destSeg)
			}

			public fun readPixelsInto(width: Int, height: Int, out: ByteArray): Boolean {
				val tgtPtr = targetPtr ?: return false
				return state.readTargetPixelsInto(tgtPtr, width, height, out)
			}

			public fun readPixels(width: Int, height: Int): ByteArray? {
				if (width <= 0 || height <= 0) return null
				val byteLenLong = width.toLong() * height.toLong() * 4L
				if (byteLenLong > Int.MAX_VALUE) return null
				val out = ByteArray(byteLenLong.toInt())
				return if (readPixelsInto(width, height, out)) out else null
			}

			override fun close() {
				val tgt = targetPtr ?: return
				targetPtr = null
				val dev = state.handle
				if (dev != null) native.gpuTargetDestroy(dev, tgt)
			}
		}

		override fun close(): Unit = state.close()
	}

	/**
	 * Reusable zero-GC off-heap binary command encoder for `p2l_gpu_draw_canvas_scene` (ABI 1.7).
	 * Every encoded word is 4-byte aligned in native byte order; array payloads copy via bulk [MemorySegment.copy].
	 */
	public class GpuSceneEncoder(initialWords: Int = 4096) : AutoCloseable {
		private val buf = P2lGpuSceneBuffer(initialWords)
		public val wordCount: Int get() = buf.wordCount

		internal fun bufferSegment(): MemorySegment = buf.segment

		public fun reset(): Unit = buf.reset()

		public fun drawLeaf(
			meshId: Int,
			textureId: Int,
			blendMode: Int,
			alphaMode: Int,
			flags: Int,
			opacity: Float,
			multR: Float,
			multG: Float,
			multB: Float,
			scrR: Float,
			scrG: Float,
			scrB: Float,
			tintR: Float = 0f,
			tintG: Float = 0f,
			tintB: Float = 0f,
			tintA: Float = 0f,
			maskMeshIds: IntArray? = null,
			maskTextureIds: IntArray? = null,
			maskCount: Int = 0,
		): Unit = buf.drawLeaf(
			meshId, textureId, blendMode, alphaMode, flags, opacity,
			multR, multG, multB, scrR, scrG, scrB, tintR, tintG, tintB, tintA,
			maskMeshIds, maskTextureIds, maskCount,
		)

		public fun beginGroup(
			blendMode: Int,
			alphaMode: Int,
			flags: Int,
			opacity: Float,
			multR: Float,
			multG: Float,
			multB: Float,
			scrR: Float,
			scrG: Float,
			scrB: Float,
			maskMeshIds: IntArray? = null,
			maskTextureIds: IntArray? = null,
			maskCount: Int = 0,
		): Unit = buf.beginGroup(
			blendMode, alphaMode, flags, opacity,
			multR, multG, multB, scrR, scrG, scrB,
			maskMeshIds, maskTextureIds, maskCount,
		)

		public fun endGroup(): Unit = buf.endGroup()

		public fun textureQuad(
			textureId: Int,
			nearest: Boolean,
			alpha: Float,
			c0x: Float, c0y: Float,
			c1x: Float, c1y: Float,
			c2x: Float, c2y: Float,
			c3x: Float, c3y: Float,
			u0: Float, v0: Float,
			u1: Float, v1: Float,
			clipRects: FloatArray? = null,
		): Unit = buf.textureQuad(
			textureId, nearest, alpha,
			c0x, c0y, c1x, c1y, c2x, c2y, c3x, c3y,
			u0, v0, u1, v1, clipRects,
		)

		override fun close(): Unit = buf.close()
	}

	public companion object {
		public const val MODEL_NONE: Int = 0
		public const val MODEL_P2LRT: Int = 1
		public const val MODEL_CUBISM: Int = 2

		public const val STAGE_CLIPS: Int = 1
		public const val STAGE_EXPRESSIONS: Int = 2
		public const val STAGE_BEHAVIORS: Int = 4
		public const val STAGE_POSES: Int = 8
		public const val STAGE_PHYSICS: Int = 16
		public const val STAGE_SIM: Int = 32
		public const val STAGE_GRAPH: Int = 64
		public const val STAGE_ALL: Int = 127

		public const val HIT_ALPHA_MASK: Int = 1
		public const val HIT_OCCLUDERS: Int = 2

		public const val TOUCH_PASSTHROUGH: Int = 0
		public const val TOUCH_INTERACTIVE: Int = 1
		public const val TOUCH_OCCLUDER: Int = 2

		public const val OVERRIDE_PARAMETERS: Int = 1
		public const val OVERRIDE_OPACITY: Int = 2
		public const val OVERRIDE_COLORS: Int = 4
		public const val OVERRIDE_DRAW_ORDER: Int = 8
		public const val OVERRIDE_TOUCH: Int = 16
		public const val OVERRIDE_ALL: Int = 31

		public const val BLINK: Int = 1
		public const val BREATH: Int = 2
		public const val LOOK: Int = 4
		public const val LIP_SYNC: Int = 8

		public const val MESH_VISIBLE: Int = 1
		public const val MESH_VISIBILITY_CHANGED: Int = 2
		public const val MESH_OPACITY_CHANGED: Int = 4
		public const val MESH_DRAW_ORDER_CHANGED: Int = 8
		public const val MESH_RENDER_ORDER_CHANGED: Int = 16
		public const val MESH_VERTICES_CHANGED: Int = 32
		public const val MESH_COLORS_CHANGED: Int = 64
		public const val MESH_INACTIVE: Int = 128

		public const val RENDER_STRAIGHT: Int = 1
		public const val RENDER_KEEP: Int = 2

		public const val GROUP_PASS_THROUGH: Int = 0
		public const val GROUP_SORTED: Int = 1
		public const val GROUP_ISOLATED: Int = 2

		public const val GPU_BACKEND_NONE: Int = 0
		public const val GPU_BACKEND_SOFTWARE: Int = 1
		public const val GPU_BACKEND_METAL: Int = 2
		public const val GPU_BACKEND_D3D12: Int = 3
		public const val GPU_BACKEND_OPENGL: Int = 4

		public const val GPU_PIXEL_BGRA8_PREMUL: Int = 0
		public const val GPU_PIXEL_RGBA8_PREMUL: Int = 1
		public const val GPU_PIXEL_RGBA8_STRAIGHT: Int = 2
		public const val GPU_PIXEL_BGRA8_STRAIGHT: Int = 3

		public const val GPU_FILTER_NEAREST: Int = 0
		public const val GPU_FILTER_BILINEAR: Int = 1
		public const val GPU_FILTER_TRILINEAR: Int = 2
		public const val GPU_FILTER_ANISO_4X: Int = 4
		public const val GPU_FILTER_ANISO_8X: Int = 8
		public const val GPU_FILTER_ANISO_16X: Int = 16

		public const val GPU_CMD_DRAW_LEAF: Int = 1
		public const val GPU_CMD_BEGIN_GROUP: Int = 2
		public const val GPU_CMD_END_GROUP: Int = 3
		public const val GPU_CMD_TEXTURE_QUAD: Int = 8

		public const val GPU_LEAF_INVERT_MASK: Int = 1
		public const val GPU_LEAF_CULL_BACKFACES: Int = 2
		public const val GPU_LEAF_NEAREST_MAG: Int = 4
		public const val GPU_LEAF_HAS_TINT: Int = 8

		public const val GPU_GROUP_INVERT_MASK: Int = 1
		public const val GPU_QUAD_NEAREST_MAG: Int = 1

		/** The render command closing an isolated group ([Rig.renderCommands]). */
		public const val END_GROUP: Int = -1

		/** The render command opening the isolated group of [part]. */
		public fun beginGroup(part: Int): Int = -2 - part

		/** The part whose group [command] opens, or -1 for a mesh or a group's end. */
		public fun groupPart(command: Int): Int = if (command <= -2) -2 - command else -1

		/** The native library file, or null when none is configured or found. */
		public fun locate(): File? = p2lLocateLibrary()

		/** The ABI these bindings need: the same major version and at least this minor one. */
		public const val ABI_MAJOR: Int = 1
		public const val ABI_MINOR: Int = 1

		internal val REQUIRED_SYMBOLS: List<String> get() = P2L_REQUIRED_SYMBOLS

		internal fun isCompatibleAbi(abi: Int): Boolean = isP2lCompatibleAbi(abi)

		internal fun validateLookup(lookup: SymbolLookup, readAbi: (MemorySegment) -> Int = ::readP2lAbiVersion): Boolean =
			validateP2lLookup(lookup, readAbi)

		/**
		 * The runtime from [library] (or [locate]d), or null when there is none or its ABI does not match the
		 * bindings' (a library without `p2l_abi_version` predates ABI 1.0).
		 */
		public fun load(library: File? = locate()): P2lRuntime? = p2lLoadBindings(library)?.let(::P2lRuntime)
	}
}
