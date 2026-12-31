package io.github.psd2live.render

import java.io.File
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.util.concurrent.ConcurrentHashMap

/**
 * FFM bindings for PSD2Live's standalone desktop-host native library (`native/desktop-host`,
 * `psd2live_desktop_host.{dll,dylib,so}`), providing Skiko Metal/D3D12 interop probes, D3D12
 * tearing swapchain upgrades, and zero-copy GPU/software editor vector overlay rendering
 * (`LineBatch`, `PointBatch`, `PolylineBatch`, `FillBatch`).
 *
 * Security: [locate] never searches the current working directory (`.`). It resolves only
 * explicit system properties, the `PSD2LIVE_DESKTOP_HOST_LIB` environment override, the packaged
 * app resources directory, the configured native runtime directory, or absolute `java.library.path`
 * entries.
 */
internal class DesktopHostNative private constructor(private val native: Bindings) {
	private interface Bindings {
		fun skikoProbeMetal(metalDeviceObj: Long, outDevice: MemorySegment, outQueue: MemorySegment): Boolean
		fun skikoProbeD3d12(directXDevicePtr: Long, expectedHwnd: Long, outDevice: MemorySegment, outQueue: MemorySegment): Boolean
		fun skikoEnableD3d12Tearing(directXDevicePtr: Long, expectedHwnd: Long): Boolean
		fun overlayCreateD3d12(d3d12Device: Long, d3d12Queue: Long, error: MemorySegment, errorCapacity: Long): MemorySegment
		fun overlayCreateMetal(mtlDevice: Long, mtlQueue: Long, error: MemorySegment, errorCapacity: Long): MemorySegment
		fun overlayCreateOpenGlCurrent(error: MemorySegment, errorCapacity: Long): MemorySegment
		fun overlayDestroy(overlay: MemorySegment)
		fun overlayDraw(
			overlay: MemorySegment,
			nativeTargetHandle: Long,
			targetCapacityW: Int,
			targetCapacityH: Int,
			nativeFormat: Int,
			logicalW: Int,
			logicalH: Int,
			pixelTransform4: MemorySegment,
			commands: MemorySegment,
			commandWords: Long,
		): Boolean
		fun overlayNotifyD3d12State(overlay: MemorySegment, nativeTargetHandle: Long, resourceState: Int)
		fun overlayDrawSoftware(
			rgbaPremul: MemorySegment,
			width: Int,
			height: Int,
			pixelTransform4: MemorySegment,
			commands: MemorySegment,
			commandWords: Long,
		): Boolean
	}

	private object PrimaryBindings : Bindings {
		private val lookup: SymbolLookup = checkNotNull(pendingPrimaryLookup) { "Primary DesktopHostNative lookup not initialized" }
		private val linker = Linker.nativeLinker()

		private fun downcall(name: String, descriptor: FunctionDescriptor): MethodHandle {
			val symbol = lookup.find(name).orElseThrow { UnsatisfiedLinkError("Missing desktop-host native symbol: $name") }
			return linker.downcallHandle(symbol, descriptor)
		}

		private fun optional(name: String, descriptor: FunctionDescriptor): MethodHandle? {
			val symbol = lookup.find(name).orElse(null) ?: return null
			return linker.downcallHandle(symbol, descriptor)
		}

		private val probeMetal = downcall("psd2live_skiko_probe_metal", FunctionDescriptor.of(BYTE, LONG, ADDRESS, ADDRESS))
		private val probeD3d12 = downcall("psd2live_skiko_probe_d3d12", FunctionDescriptor.of(BYTE, LONG, LONG, ADDRESS, ADDRESS))
		private val enableD3d12Tearing = downcall("psd2live_skiko_enable_d3d12_tearing", FunctionDescriptor.of(BYTE, LONG, LONG))
		private val createD3d12 = downcall("psd2live_overlay_create_d3d12", FunctionDescriptor.of(ADDRESS, LONG, LONG, ADDRESS, LONG))
		private val createMetal = downcall("psd2live_overlay_create_metal", FunctionDescriptor.of(ADDRESS, LONG, LONG, ADDRESS, LONG))
		private val createOpenGl = downcall("psd2live_overlay_create_opengl_current", FunctionDescriptor.of(ADDRESS, ADDRESS, LONG))
		private val destroyOverlay = downcall("psd2live_overlay_destroy", FunctionDescriptor.ofVoid(ADDRESS))
		private val drawOverlay = downcall(
			"psd2live_overlay_draw",
			FunctionDescriptor.of(BYTE, ADDRESS, LONG, INT, INT, INT, INT, INT, ADDRESS, ADDRESS, LONG),
		)
		private val notifyD3d12State = optional(
			"psd2live_overlay_notify_d3d12_state",
			FunctionDescriptor.ofVoid(ADDRESS, LONG, INT),
		)
		private val drawSoftware = downcall(
			"psd2live_overlay_draw_software",
			FunctionDescriptor.of(BYTE, ADDRESS, INT, INT, ADDRESS, ADDRESS, LONG),
		)

		override fun skikoProbeMetal(metalDeviceObj: Long, outDevice: MemorySegment, outQueue: MemorySegment): Boolean =
			(probeMetal.invokeExact(metalDeviceObj, outDevice, outQueue) as Byte).toInt() != 0

		override fun skikoProbeD3d12(directXDevicePtr: Long, expectedHwnd: Long, outDevice: MemorySegment, outQueue: MemorySegment): Boolean =
			(probeD3d12.invokeExact(directXDevicePtr, expectedHwnd, outDevice, outQueue) as Byte).toInt() != 0

		override fun skikoEnableD3d12Tearing(directXDevicePtr: Long, expectedHwnd: Long): Boolean =
			(enableD3d12Tearing.invokeExact(directXDevicePtr, expectedHwnd) as Byte).toInt() != 0

		override fun overlayCreateD3d12(d3d12Device: Long, d3d12Queue: Long, error: MemorySegment, errorCapacity: Long): MemorySegment =
			createD3d12.invokeExact(d3d12Device, d3d12Queue, error, errorCapacity) as MemorySegment

		override fun overlayCreateMetal(mtlDevice: Long, mtlQueue: Long, error: MemorySegment, errorCapacity: Long): MemorySegment =
			createMetal.invokeExact(mtlDevice, mtlQueue, error, errorCapacity) as MemorySegment

		override fun overlayCreateOpenGlCurrent(error: MemorySegment, errorCapacity: Long): MemorySegment =
			createOpenGl.invokeExact(error, errorCapacity) as MemorySegment

		override fun overlayDestroy(overlay: MemorySegment) {
			destroyOverlay.invokeExact(overlay)
		}

		override fun overlayDraw(
			overlay: MemorySegment,
			nativeTargetHandle: Long,
			targetCapacityW: Int,
			targetCapacityH: Int,
			nativeFormat: Int,
			logicalW: Int,
			logicalH: Int,
			pixelTransform4: MemorySegment,
			commands: MemorySegment,
			commandWords: Long,
		): Boolean = (drawOverlay.invokeExact(
			overlay,
			nativeTargetHandle,
			targetCapacityW,
			targetCapacityH,
			nativeFormat,
			logicalW,
			logicalH,
			pixelTransform4,
			commands,
			commandWords,
		) as Byte).toInt() != 0

		override fun overlayNotifyD3d12State(overlay: MemorySegment, nativeTargetHandle: Long, resourceState: Int) {
			notifyD3d12State?.invokeExact(overlay, nativeTargetHandle, resourceState)
		}

		override fun overlayDrawSoftware(
			rgbaPremul: MemorySegment,
			width: Int,
			height: Int,
			pixelTransform4: MemorySegment,
			commands: MemorySegment,
			commandWords: Long,
		): Boolean = (drawSoftware.invokeExact(
			rgbaPremul,
			width,
			height,
			pixelTransform4,
			commands,
			commandWords,
		) as Byte).toInt() != 0
	}

	private class InstanceBindings(private val lookup: SymbolLookup) : Bindings {
		private val linker = Linker.nativeLinker()

		private fun downcall(name: String, descriptor: FunctionDescriptor): MethodHandle {
			val symbol = lookup.find(name).orElseThrow { UnsatisfiedLinkError("Missing desktop-host native symbol: $name") }
			return linker.downcallHandle(symbol, descriptor)
		}

		private fun optional(name: String, descriptor: FunctionDescriptor): MethodHandle? {
			val symbol = lookup.find(name).orElse(null) ?: return null
			return linker.downcallHandle(symbol, descriptor)
		}

		private val probeMetal = downcall("psd2live_skiko_probe_metal", FunctionDescriptor.of(BYTE, LONG, ADDRESS, ADDRESS))
		private val probeD3d12 = downcall("psd2live_skiko_probe_d3d12", FunctionDescriptor.of(BYTE, LONG, LONG, ADDRESS, ADDRESS))
		private val enableD3d12Tearing = downcall("psd2live_skiko_enable_d3d12_tearing", FunctionDescriptor.of(BYTE, LONG, LONG))
		private val createD3d12 = downcall("psd2live_overlay_create_d3d12", FunctionDescriptor.of(ADDRESS, LONG, LONG, ADDRESS, LONG))
		private val createMetal = downcall("psd2live_overlay_create_metal", FunctionDescriptor.of(ADDRESS, LONG, LONG, ADDRESS, LONG))
		private val createOpenGl = downcall("psd2live_overlay_create_opengl_current", FunctionDescriptor.of(ADDRESS, ADDRESS, LONG))
		private val destroyOverlay = downcall("psd2live_overlay_destroy", FunctionDescriptor.ofVoid(ADDRESS))
		private val drawOverlay = downcall(
			"psd2live_overlay_draw",
			FunctionDescriptor.of(BYTE, ADDRESS, LONG, INT, INT, INT, INT, INT, ADDRESS, ADDRESS, LONG),
		)
		private val notifyD3d12State = optional(
			"psd2live_overlay_notify_d3d12_state",
			FunctionDescriptor.ofVoid(ADDRESS, LONG, INT),
		)
		private val drawSoftware = downcall(
			"psd2live_overlay_draw_software",
			FunctionDescriptor.of(BYTE, ADDRESS, INT, INT, ADDRESS, ADDRESS, LONG),
		)

		override fun skikoProbeMetal(metalDeviceObj: Long, outDevice: MemorySegment, outQueue: MemorySegment): Boolean =
			(probeMetal.invokeExact(metalDeviceObj, outDevice, outQueue) as Byte).toInt() != 0

		override fun skikoProbeD3d12(directXDevicePtr: Long, expectedHwnd: Long, outDevice: MemorySegment, outQueue: MemorySegment): Boolean =
			(probeD3d12.invokeExact(directXDevicePtr, expectedHwnd, outDevice, outQueue) as Byte).toInt() != 0

		override fun skikoEnableD3d12Tearing(directXDevicePtr: Long, expectedHwnd: Long): Boolean =
			(enableD3d12Tearing.invokeExact(directXDevicePtr, expectedHwnd) as Byte).toInt() != 0

		override fun overlayCreateD3d12(d3d12Device: Long, d3d12Queue: Long, error: MemorySegment, errorCapacity: Long): MemorySegment =
			createD3d12.invokeExact(d3d12Device, d3d12Queue, error, errorCapacity) as MemorySegment

		override fun overlayCreateMetal(mtlDevice: Long, mtlQueue: Long, error: MemorySegment, errorCapacity: Long): MemorySegment =
			createMetal.invokeExact(mtlDevice, mtlQueue, error, errorCapacity) as MemorySegment

		override fun overlayCreateOpenGlCurrent(error: MemorySegment, errorCapacity: Long): MemorySegment =
			createOpenGl.invokeExact(error, errorCapacity) as MemorySegment

		override fun overlayDestroy(overlay: MemorySegment) {
			destroyOverlay.invokeExact(overlay)
		}

		override fun overlayDraw(
			overlay: MemorySegment,
			nativeTargetHandle: Long,
			targetCapacityW: Int,
			targetCapacityH: Int,
			nativeFormat: Int,
			logicalW: Int,
			logicalH: Int,
			pixelTransform4: MemorySegment,
			commands: MemorySegment,
			commandWords: Long,
		): Boolean = (drawOverlay.invokeExact(
			overlay,
			nativeTargetHandle,
			targetCapacityW,
			targetCapacityH,
			nativeFormat,
			logicalW,
			logicalH,
			pixelTransform4,
			commands,
			commandWords,
		) as Byte).toInt() != 0

		override fun overlayNotifyD3d12State(overlay: MemorySegment, nativeTargetHandle: Long, resourceState: Int) {
			notifyD3d12State?.invokeExact(overlay, nativeTargetHandle, resourceState)
		}

		override fun overlayDrawSoftware(
			rgbaPremul: MemorySegment,
			width: Int,
			height: Int,
			pixelTransform4: MemorySegment,
			commands: MemorySegment,
			commandWords: Long,
		): Boolean = (drawSoftware.invokeExact(
			rgbaPremul,
			width,
			height,
			pixelTransform4,
			commands,
			commandWords,
		) as Byte).toInt() != 0
	}

	/** Safely probes Skiko's macOS `MetalDevice` ObjC object for `(id<MTLDevice>, id<MTLCommandQueue>)`. */
	fun probeSkikoMetal(metalDeviceObj: Long): Pair<Long, Long>? {
		if (metalDeviceObj == 0L) return null
		return Arena.ofConfined().use { arena ->
			val dev = arena.allocate(LONG)
			val queue = arena.allocate(LONG)
			if (native.skikoProbeMetal(metalDeviceObj, dev, queue)) {
				val d = dev.get(LONG, 0L)
				val q = queue.get(LONG, 0L)
				if (d != 0L && q != 0L) d to q else null
			} else null
		}
	}

	/** Safely probes Skiko's Windows `DirectXDevice` struct for `(ID3D12Device*, ID3D12CommandQueue*)`. */
	fun probeSkikoD3d12(directXDevicePtr: Long, expectedHwnd: Long = 0L): Pair<Long, Long>? {
		if (directXDevicePtr == 0L) return null
		return Arena.ofConfined().use { arena ->
			val dev = arena.allocate(LONG)
			val queue = arena.allocate(LONG)
			if (native.skikoProbeD3d12(directXDevicePtr, expectedHwnd, dev, queue)) {
				val d = dev.get(LONG, 0L)
				val q = queue.get(LONG, 0L)
				if (d != 0L && q != 0L) d to q else null
			} else null
		}
	}

	/** Upgrades Skiko's Windows D3D12 HWND swapchain to `DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING` + `DXGI_SCALING_NONE`. */
	fun enableSkikoD3d12Tearing(directXDevicePtr: Long, expectedHwnd: Long = 0L): Boolean =
		directXDevicePtr != 0L && native.skikoEnableD3d12Tearing(directXDevicePtr, expectedHwnd)

	fun createD3d12Overlay(d3d12Device: Long, d3d12CommandQueue: Long): OverlayRenderer = Arena.ofConfined().use { arena ->
		val error = arena.allocate(512L)
		val handle = native.overlayCreateD3d12(d3d12Device, d3d12CommandQueue, error, 512L)
		if (handle == MemorySegment.NULL) {
			val msg = error.getString(0, Charsets.UTF_8).ifBlank { "Direct3D 12 desktop overlay backend unavailable" }
			throw IllegalStateException(msg)
		}
		OverlayRenderer(handle)
	}

	fun createMetalOverlay(mtlDevice: Long, mtlCommandQueue: Long): OverlayRenderer = Arena.ofConfined().use { arena ->
		val error = arena.allocate(512L)
		val handle = native.overlayCreateMetal(mtlDevice, mtlCommandQueue, error, 512L)
		if (handle == MemorySegment.NULL) {
			val msg = error.getString(0, Charsets.UTF_8).ifBlank { "Metal desktop overlay backend unavailable" }
			throw IllegalStateException(msg)
		}
		OverlayRenderer(handle)
	}

	fun createOpenGlOverlay(): OverlayRenderer = Arena.ofConfined().use { arena ->
		val error = arena.allocate(512L)
		val handle = native.overlayCreateOpenGlCurrent(error, 512L)
		if (handle == MemorySegment.NULL) {
			val msg = error.getString(0, Charsets.UTF_8).ifBlank { "OpenGL desktop overlay backend unavailable" }
			throw IllegalStateException(msg)
		}
		OverlayRenderer(handle)
	}

	/** Draws encoded editor vector overlays directly in-place onto a tightly packed premultiplied RGBA8 buffer address. */
	fun drawSoftwareToAddress(
		rgbaPremulAddress: Long,
		width: Int,
		height: Int,
		sx: Float,
		tx: Float,
		sy: Float,
		ty: Float,
		encoder: DesktopOverlayEncoder,
	): Boolean {
		val words = encoder.wordCount.toLong()
		if (words == 0L) return true
		if (rgbaPremulAddress == 0L || width <= 0 || height <= 0) return false
		val byteLen = width.toLong() * height.toLong() * 4L
		val trSeg = threadTransformScratch.get()
		trSeg.set(FLOAT, 0L, sx)
		trSeg.set(FLOAT, 4L, tx)
		trSeg.set(FLOAT, 8L, sy)
		trSeg.set(FLOAT, 12L, ty)
		val rgbaSeg = MemorySegment.ofAddress(rgbaPremulAddress).reinterpret(byteLen)
		return native.overlayDrawSoftware(rgbaSeg, width, height, trSeg, encoder.bufferSegment(), words)
	}

	/** Draws encoded editor vector overlays in-place onto a tightly packed premultiplied RGBA8 [ByteArray]. */
	fun drawSoftware(
		rgbaPremul: ByteArray,
		width: Int,
		height: Int,
		sx: Float,
		tx: Float,
		sy: Float,
		ty: Float,
		encoder: DesktopOverlayEncoder,
	): Boolean {
		val words = encoder.wordCount.toLong()
		if (words == 0L) return true
		val byteLenLong = width.toLong() * height.toLong() * 4L
		if (width <= 0 || height <= 0 || byteLenLong > Int.MAX_VALUE || rgbaPremul.size < byteLenLong.toInt()) return false
		val byteLen = byteLenLong.toInt()
		return Arena.ofConfined().use { arena ->
			val rgbaSeg = arena.allocate(byteLenLong)
			MemorySegment.copy(rgbaPremul, 0, rgbaSeg, BYTE, 0L, byteLen)
			val trSeg = arena.allocate(FLOAT, 4L)
			trSeg.set(FLOAT, 0L, sx)
			trSeg.set(FLOAT, 4L, tx)
			trSeg.set(FLOAT, 8L, sy)
			trSeg.set(FLOAT, 12L, ty)
			val ok = native.overlayDrawSoftware(rgbaSeg, width, height, trSeg, encoder.bufferSegment(), words)
			if (ok) {
				MemorySegment.copy(rgbaSeg, BYTE, 0L, rgbaPremul, 0, byteLen)
			}
			ok
		}
	}

	/**
	 * Per-window native GPU vector overlay renderer sharing the window's Direct3D 12 / Metal device & queue
	 * or active OpenGL 3.3 Core context. Confined to the window's render thread.
	 */
	inner class OverlayRenderer internal constructor(private var handle: MemorySegment?) : AutoCloseable {
		private val scratchArena: Arena = Arena.ofShared()
		private val transformSeg: MemorySegment = scratchArena.allocate(FLOAT, 4L)

		private fun h(): MemorySegment = checkNotNull(handle) { "OverlayRenderer is closed" }

		val isClosed: Boolean get() = handle == null

		/**
		 * Draws encoded vector overlays directly onto `p2l_runtime`'s existing render target (`LoadOp = Load`).
		 *
		 * [nativeTargetHandle] is:
		 * - Direct3D 12: `ID3D12Resource*` (`GpuTargetInfo.nativeTexture`)
		 * - Metal: `id<MTLTexture>` (`GpuTargetInfo.nativeTexture`)
		 * - OpenGL 3.3 Core: `GLuint` FBO ID (`GpuTarget.glFramebuffer()`)
		 */
		fun draw(
			nativeTargetHandle: Long,
			targetCapacityW: Int,
			targetCapacityH: Int,
			nativeFormat: Int,
			logicalW: Int,
			logicalH: Int,
			sx: Float,
			tx: Float,
			sy: Float,
			ty: Float,
			encoder: DesktopOverlayEncoder,
		): Boolean {
			val words = encoder.wordCount.toLong()
			if (words == 0L) return true
			transformSeg.set(FLOAT, 0L, sx)
			transformSeg.set(FLOAT, 4L, tx)
			transformSeg.set(FLOAT, 8L, sy)
			transformSeg.set(FLOAT, 12L, ty)
			return native.overlayDraw(
				h(),
				nativeTargetHandle,
				targetCapacityW,
				targetCapacityH,
				nativeFormat,
				logicalW,
				logicalH,
				transformSeg,
				encoder.bufferSegment(),
				words,
			)
		}

		/**
		 * Mirrors the external D3D12 resource state left on [nativeTargetHandle] by Skia (`0x800` = `COPY_SOURCE`)
		 * or resets it to `COMMON` (`0`) when a target is rebuilt or disposed. No-op on Metal and OpenGL.
		 */
		fun notifyD3d12State(nativeTargetHandle: Long, resourceState: Int) {
			val ptr = handle ?: return
			if (nativeTargetHandle != 0L) {
				native.overlayNotifyD3d12State(ptr, nativeTargetHandle, resourceState)
			}
		}

		override fun close() {
			val ptr = handle ?: return
			handle = null
			runCatching { native.overlayDestroy(ptr) }
			runCatching { scratchArena.close() }
		}
	}

	companion object {
		private val ADDRESS = ValueLayout.ADDRESS
		private val BYTE = ValueLayout.JAVA_BYTE
		private val INT = ValueLayout.JAVA_INT
		private val LONG = ValueLayout.JAVA_LONG
		private val FLOAT = ValueLayout.JAVA_FLOAT

		private val threadTransformScratch: ThreadLocal<MemorySegment> = ThreadLocal.withInitial {
			Arena.ofAuto().allocate(FLOAT, 4L)
		}

		private val libName = System.mapLibraryName("psd2live_desktop_host")

		internal val REQUIRED_SYMBOLS: List<String> = listOf(
			"psd2live_skiko_probe_metal",
			"psd2live_skiko_probe_d3d12",
			"psd2live_skiko_enable_d3d12_tearing",
			"psd2live_overlay_create_d3d12",
			"psd2live_overlay_create_metal",
			"psd2live_overlay_create_opengl_current",
			"psd2live_overlay_destroy",
			"psd2live_overlay_draw",
			"psd2live_overlay_draw_software",
		)

		internal fun validateLookup(lookup: SymbolLookup): Boolean {
			for (symbol in REQUIRED_SYMBOLS) {
				if (lookup.find(symbol).isEmpty) return false
			}
			return true
		}

		/** Resolves the desktop-host native library from trusted locations only (never CWD). */
		fun locate(): File? {
			System.getProperty("psd2live.desktopHost.library")?.takeIf { it.isNotBlank() }?.let {
				return File(it).takeIf(File::isFile)
			}
			System.getenv("PSD2LIVE_DESKTOP_HOST_LIB")?.takeIf { it.isNotBlank() }?.let { File(it) }?.let { f ->
				return if (f.isDirectory) File(f, libName).takeIf(File::isFile) else f.takeIf(File::isFile)
			}
			System.getProperty("psd2live.desktopHost.dir")?.takeIf { it.isNotBlank() }?.let { File(it, libName) }
				?.takeIf(File::isFile)?.let { return it }
			System.getProperty("compose.application.resources.dir")?.takeIf { it.isNotBlank() }?.let { File(it, libName) }
				?.takeIf(File::isFile)?.let { return it }
			System.getProperty("psd2live.runtime.dir")?.takeIf { it.isNotBlank() }?.let { File(it, libName) }
				?.takeIf(File::isFile)?.let { return it }
			return System.getProperty("java.library.path").orEmpty().split(File.pathSeparator)
				.map(::File).filter(File::isAbsolute)
				.map { File(it, libName) }.firstOrNull(File::isFile)
		}

		private val loadLock = Any()
		@Volatile private var pendingPrimaryLookup: SymbolLookup? = null
		private var primaryPath: String? = null
		private var primaryInitFailed: Boolean = false
		private val extraLibraries = ConcurrentHashMap<String, Bindings>()

		fun load(library: File? = locate()): DesktopHostNative? {
			library ?: return null
			val canonical = try {
				library.canonicalPath
			} catch (_: java.io.IOException) {
				return null
			}
			val bindings: Bindings = try {
				synchronized(loadLock) {
					if (primaryPath == null && !primaryInitFailed) {
						val lookup = SymbolLookup.libraryLookup(library.toPath(), Arena.global())
						if (!validateLookup(lookup)) return null
						pendingPrimaryLookup = lookup
						try {
							val primary = PrimaryBindings
							primaryPath = canonical
							primary
						} catch (e: Throwable) {
							primaryInitFailed = true
							throw e
						} finally {
							pendingPrimaryLookup = null
						}
					} else if (primaryPath == canonical) {
						PrimaryBindings
					} else {
						extraLibraries[canonical] ?: run {
							val lookup = SymbolLookup.libraryLookup(library.toPath(), Arena.global())
							if (!validateLookup(lookup)) return null
							InstanceBindings(lookup).also { extraLibraries[canonical] = it }
						}
					}
				}
			} catch (_: UnsatisfiedLinkError) {
				return null
			} catch (_: LinkageError) {
				return null
			} catch (_: IllegalArgumentException) {
				return null
			}
			return DesktopHostNative(bindings)
		}
	}
}
