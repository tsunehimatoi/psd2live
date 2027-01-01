/** FFM bridge and session lifecycle for the official Cubism 5-r.5 desktop runtime preview. */
package io.github.psd2live.core

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.util.SourceCheckout
import io.github.psd2live.util.runBestEffort
import io.github.psd2live.util.runQuietly
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** The native preview bridge (`native/live2d_renderer`); a test can stand in for it. */
interface CubismNativeApi {
	/** Initializes the framework on the context current on the calling thread; only with [CubismNativeBinding.drawCurrent]. */
	fun Live2D_Init(): Int
	fun Live2D_InitOffscreen(): Int
	fun Live2D_Shutdown()
	fun Live2D_CreateModel(modelFilePath: String): MemorySegment?
	/** Only on libraries with [CubismNativeBinding.memoryModels]; [bundle] is [encodeCubismPreviewBundle]'s. */
	fun Live2D_CreateModelFromMemory(bundle: ByteArray, size: Long): MemorySegment?
	/** Only on libraries with [CubismNativeBinding.textureReplace]; width and height 0 pass PNG bytes. */
	fun Live2D_ReplaceTexture(handle: MemorySegment, index: Int, data: ByteArray, size: Long, width: Int, height: Int): Int
	fun Live2D_DestroyModel(handle: MemorySegment)
	fun Live2D_Update(handle: MemorySegment, deltaTime: Float)
	/** Draws into the framebuffer bound on the current context; only with [CubismNativeBinding.drawCurrent]. */
	fun Live2D_Draw(handle: MemorySegment, width: Int, height: Int, scale: Float, offsetX: Float, offsetY: Float)
	fun Live2D_SetDragging(handle: MemorySegment, x: Float, y: Float)
	fun Live2D_StartMotion(handle: MemorySegment, group: String, index: Int, priority: Int): Int
	fun Live2D_SetParameterValue(handle: MemorySegment, parameterId: String, value: Float)
	fun Live2D_GetParameterValue(handle: MemorySegment, parameterId: String): Float
	fun Live2D_RefreshModel(handle: MemorySegment)
	fun Live2D_GetParameterCount(handle: MemorySegment): Int
	fun Live2D_CopyParameterValues(handle: MemorySegment, output: MemorySegment, capacity: Int): Int
	fun Live2D_GetLastError(): MemorySegment?
}

@Volatile private var pendingCubismLookup: SymbolLookup? = null

val REQUIRED_CUBISM_SYMBOLS: List<String> = listOf(
	"Live2D_InitOffscreen",
	"Live2D_Shutdown",
	"Live2D_CreateModel",
	"Live2D_DestroyModel",
	"Live2D_Update",
	"Live2D_SetDragging",
	"Live2D_StartMotion",
	"Live2D_SetParameterValue",
	"Live2D_GetParameterValue",
	"Live2D_RefreshModel",
	"Live2D_GetParameterCount",
	"Live2D_CopyParameterValues",
	"Live2D_GetLastError",
)

fun validateCubismLookup(lookup: SymbolLookup) {
	for (symbol in REQUIRED_CUBISM_SYMBOLS) {
		if (lookup.find(symbol).isEmpty) {
			throw UnsatisfiedLinkError("Missing Cubism symbol: $symbol")
		}
	}
}

/** Static-final MethodHandle FFM implementation of [CubismNativeApi] so C2 constant-folds all downcalls. */
private object FfmCubismNativeApi : CubismNativeApi {
	private val lookup: SymbolLookup = checkNotNull(pendingCubismLookup) { "Cubism SymbolLookup not initialized" }
	private val linker = Linker.nativeLinker()
	private val cachedStrings = java.util.concurrent.ConcurrentHashMap<String, MemorySegment>()

	private fun cString(value: String): MemorySegment =
		cachedStrings.computeIfAbsent(value) { Arena.global().allocateFrom(it) }

	private fun required(name: String, descriptor: FunctionDescriptor, vararg options: Linker.Option): MethodHandle =
		linker.downcallHandle(lookup.find(name).orElseThrow { UnsatisfiedLinkError("Missing Cubism symbol: $name") }, descriptor, *options)

	private fun optional(name: String, descriptor: FunctionDescriptor, vararg options: Linker.Option): MethodHandle? =
		lookup.find(name).map { linker.downcallHandle(it, descriptor, *options) }.orElse(null)

	private val initHandle = optional("Live2D_Init", FunctionDescriptor.of(ValueLayout.JAVA_INT))
	private val initOffscreenHandle = required("Live2D_InitOffscreen", FunctionDescriptor.of(ValueLayout.JAVA_INT))
	private val shutdownHandle = required("Live2D_Shutdown", FunctionDescriptor.ofVoid())
	private val createModelHandle = required("Live2D_CreateModel", FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS))
	private val createModelFromMemoryHandle = optional("Live2D_CreateModelFromMemory", FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG))
	private val replaceTextureHandle = optional("Live2D_ReplaceTexture", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT))
	private val destroyModelHandle = required("Live2D_DestroyModel", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS))
	private val updateHandle = required("Live2D_Update", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_FLOAT))
	private val drawHandle = optional("Live2D_Draw", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT))
	private val setDraggingHandle = required("Live2D_SetDragging", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT))
	private val startMotionHandle = required("Live2D_StartMotion", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT))
	private val setParameterValueHandle = required("Live2D_SetParameterValue", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_FLOAT), Linker.Option.critical(false))
	private val getParameterValueHandle = required("Live2D_GetParameterValue", FunctionDescriptor.of(ValueLayout.JAVA_FLOAT, ValueLayout.ADDRESS, ValueLayout.ADDRESS), Linker.Option.critical(false))
	private val refreshModelHandle = required("Live2D_RefreshModel", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS))
	private val getParameterCountHandle = required("Live2D_GetParameterCount", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS), Linker.Option.critical(false))
	private val copyParameterValuesHandle = required("Live2D_CopyParameterValues", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT), Linker.Option.critical(false))
	private val getLastErrorHandle = required("Live2D_GetLastError", FunctionDescriptor.of(ValueLayout.ADDRESS), Linker.Option.critical(false))

	override fun Live2D_Init(): Int = (initHandle ?: throw UnsatisfiedLinkError("Live2D_Init")).invokeExact() as Int
	override fun Live2D_InitOffscreen(): Int = initOffscreenHandle.invokeExact() as Int
	override fun Live2D_Shutdown() { shutdownHandle.invokeExact() }

	override fun Live2D_CreateModel(modelFilePath: String): MemorySegment? = Arena.ofConfined().use { arena ->
		(createModelHandle.invokeExact(arena.allocateFrom(modelFilePath)) as MemorySegment).takeUnless { it == MemorySegment.NULL }
	}

	override fun Live2D_CreateModelFromMemory(bundle: ByteArray, size: Long): MemorySegment? = Arena.ofConfined().use { arena ->
		val handle = createModelFromMemoryHandle ?: throw UnsatisfiedLinkError("Live2D_CreateModelFromMemory")
		val data = arena.allocateFrom(ValueLayout.JAVA_BYTE, *bundle)
		(handle.invokeExact(data, size) as MemorySegment).takeUnless { it == MemorySegment.NULL }
	}

	override fun Live2D_ReplaceTexture(handle: MemorySegment, index: Int, data: ByteArray, size: Long, width: Int, height: Int): Int =
		Arena.ofConfined().use { arena ->
			val fn = replaceTextureHandle ?: throw UnsatisfiedLinkError("Live2D_ReplaceTexture")
			val buf = arena.allocateFrom(ValueLayout.JAVA_BYTE, *data)
			fn.invokeExact(handle, index, buf, size, width, height) as Int
		}

	override fun Live2D_DestroyModel(handle: MemorySegment) { destroyModelHandle.invokeExact(handle) }
	override fun Live2D_Update(handle: MemorySegment, deltaTime: Float) { updateHandle.invokeExact(handle, deltaTime) }

	override fun Live2D_Draw(handle: MemorySegment, width: Int, height: Int, scale: Float, offsetX: Float, offsetY: Float) {
		val fn = drawHandle ?: throw UnsatisfiedLinkError("Live2D_Draw")
		fn.invokeExact(handle, width, height, scale, offsetX, offsetY)
	}

	override fun Live2D_SetDragging(handle: MemorySegment, x: Float, y: Float) { setDraggingHandle.invokeExact(handle, x, y) }

	override fun Live2D_StartMotion(handle: MemorySegment, group: String, index: Int, priority: Int): Int =
		startMotionHandle.invokeExact(handle, cString(group), index, priority) as Int

	override fun Live2D_SetParameterValue(handle: MemorySegment, parameterId: String, value: Float) {
		setParameterValueHandle.invokeExact(handle, cString(parameterId), value)
	}

	override fun Live2D_GetParameterValue(handle: MemorySegment, parameterId: String): Float =
		getParameterValueHandle.invokeExact(handle, cString(parameterId)) as Float

	override fun Live2D_RefreshModel(handle: MemorySegment) { refreshModelHandle.invokeExact(handle) }
	override fun Live2D_GetParameterCount(handle: MemorySegment): Int = getParameterCountHandle.invokeExact(handle) as Int
	override fun Live2D_CopyParameterValues(handle: MemorySegment, output: MemorySegment, capacity: Int): Int =
		copyParameterValuesHandle.invokeExact(handle, output, capacity) as Int

	override fun Live2D_GetLastError(): MemorySegment? =
		(getLastErrorHandle.invokeExact() as MemorySegment).takeUnless { it == MemorySegment.NULL }
}

/** A loaded bridge and the optional entry points it exports (`size_t` is 64-bit on the supported x86-64 targets). */
class CubismNativeBinding(
	val api: CubismNativeApi,
	val memoryModels: Boolean,
	val textureReplace: Boolean,
	/** `Live2D_Init` and `Live2D_Draw`: the library can draw on a context the caller owns. */
	val drawCurrent: Boolean = false,
	/**
	 * `Live2D_UsesCallerContext`: after `Live2D_Init` in-memory models use the caller's context too. Older bridges
	 * create them on their private hidden context, so with the caller's context they load models from files.
	 */
	val callerContextModels: Boolean = false,
) {
	// The bridge's framework is process-global, even when its API is reached through different sessions.
	private val runtimeInUse = AtomicBoolean(false)

	fun claimRuntime() {
		check(runtimeInUse.compareAndSet(false, true)) {
			"Cubism runtime already has an owner or could not shut down safely. Restart PSD2Live if the context was lost."
		}
	}

	fun releaseRuntime() {
		runtimeInUse.set(false)
	}
}

data class CubismPointerTrackingBinding(
	val parameterId: String,
	val xScale: Float = 0f,
	val yScale: Float = 0f,
)

val CUBISM_POINTER_TRACKING_BINDINGS = listOf(
	CubismPointerTrackingBinding("ParamAngleX", xScale = 30f),
	CubismPointerTrackingBinding("ParamAngleY", yScale = 30f),
	CubismPointerTrackingBinding("ParamBodyAngleX", xScale = 10f),
	CubismPointerTrackingBinding("ParamEyeBallX", xScale = 1f),
	CubismPointerTrackingBinding("ParamEyeBallY", yScale = 1f),
)

/** Cubism maps a non-zero native Y target into ParamAngleZ through its XY cross term. */
const val CUBISM_NATIVE_POINTER_Y = 0f

/**
 * Runs the Cubism 5-r.5 runtime. The Java SDK release is Android-only, so Windows uses the matching 5-r.5
 * desktop Core/Framework ABI behind this JVM adapter.
 *
 * Every native call runs as a task of [gpu]: in the app on the main window's render thread with its Skia OpenGL
 * context current ([io.github.psd2live.render.PrimaryGpuExecutor]). The framework initializes on that context
 * (`Live2D_Init`) and each frame draws straight into the view's texture in it (`Live2D_Draw`), which the canvas
 * draws in the same frame; no pixel leaves the GPU. Tests run the tasks on a thread of their own.
 */
class CubismSdkPreviewSession constructor(
	private val onFrame: (PreviewFrame) -> Unit,
	private val onStatus: (String?) -> Unit,
	/** Where observation sampling stages its temporary model files; the system temp directory by default. */
	private val stagingRoot: java.nio.file.Path?,
	private val nativeLoader: () -> CubismNativeBinding,
	private val gpu: PreviewGpuExecutor = PreviewRenderHost.threadGpuExecutor("cubism-sdk-preview"),
	private val asyncPrepare: Boolean = false,
) : AutoCloseable {
	constructor(
		onFrame: (PreviewFrame) -> Unit,
		onStatus: (String?) -> Unit,
		stagingRoot: java.nio.file.Path? = null,
	) : this(onFrame, onStatus, stagingRoot, CubismNativeRuntime::load, PreviewRenderHost.primaryGpuExecutor(), asyncPrepare = true)

	companion object {
		/** A session drawing nothing, on a thread of its own without a window: samples motions for a host with no canvas. */
		fun windowless(name: String = "cubism-sdk-windowless"): CubismSdkPreviewSession =
			CubismSdkPreviewSession({}, {}, null, CubismNativeRuntime::load, PreviewRenderHost.threadGpuExecutor(name))

		/** Whether this build carries a Cubism Core for this platform; loading it is how to know. */
		fun coreAvailable(): Boolean = runCatching { CubismNativeRuntime.load() }.isSuccess

		fun deployedRendererFile(platformDir: String, relative: String): Path? =
			SourceCheckout.root?.resolve("src/main/resources/cubism/$platformDir/$relative")?.takeIf { Files.isRegularFile(it) }
	}

	private data class QueuedRender(
		val generation: Long,
		val request: PreviewRenderRequest,
	)

	private data class QueuedDelivery(
		val generation: Long,
		val frame: PreviewFrame,
	)

	private data class PendingLoad(
		val generation: Long,
		val bundle: CubismRuntimeBundle,
		val parameters: List<ParameterId>,
		val presentation: io.github.psd2live.util.PresentationToken?,
		val atlasPages: List<java.awt.image.BufferedImage> = emptyList(),
	)

	/**
	 * CPU-prepared reload data built off the EDT (fingerprint and stubbed bundle). Decoded RGBA texture pages are
	 * filled in later, only for the pages the reload plan actually needs.
	 */
	private class PreparedLoad(
		val load: PendingLoad,
		val fingerprint: CubismBundleFingerprint,
		val writtenParameterIds: Map<ParameterId, String>,
		val manifestText: String?,
		val stubbedBundleBytes: ByteArray?,
	) {
		/** Decoded straight-alpha pages by page index; published by the prepare executor, read by the native thread. */
		@Volatile var rgbaTextures: List<PreparedRgbaTexture?> = emptyList()
		/** Pages whose decode was attempted (a null entry in [rgbaTextures] means that page failed to decode). */
		@Volatile var decodedPages: Set<Int> = emptySet()
		/** True while the prepare executor is decoding pages this load asked for. */
		@Volatile var texturesPending: Boolean = false
	}

	/** Chunked GPU texture upload state, advanced on the native GL thread (1 page per turn in async mode). */
	private class PendingTextureUpload(
		val generation: Long,
		val targets: List<MemorySegment>,
		val unownedHandles: MutableList<MemorySegment>,
		val pages: List<Int>,
		val textures: List<PreparedRgbaTexture?>,
		val onComplete: () -> Unit,
	) {
		var nextIndex: Int = 0
	}

	/** Where live models come from: the encoded bundle in memory, or a materialized manifest on old libraries. */
	private sealed interface ModelSource {
		class InMemory(val bytes: ByteArray, val stubbed: Boolean = false) : ModelSource
		class OnDisk(val manifest: Path) : ModelSource
	}

	private val prepareExecutor = if (asyncPrepare) {
		java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "cubism-preview-prepare").apply { isDaemon = true } }
	} else null
	private val pendingPrepare = AtomicReference<PendingLoad?>(null)
	private val prepareScheduled = AtomicBoolean(false)
	private var lastPreparedFingerprint: CubismBundleFingerprint? = null
	private val renderWorkerScheduled = AtomicBoolean(false)
	private val latestRender = CanvasLatestQueue<QueuedRender>()
	private val deliveryScheduled = AtomicBoolean(false)
	private val latestDelivery = CanvasLatestQueue<QueuedDelivery>()
	/** Reload requests coalesce: the native thread only ever applies the newest bundle. */
	private val pendingLoad = AtomicReference<PreparedLoad?>(null)
	private val loadScheduled = AtomicBoolean(false)
	private var pendingUpload: PendingTextureUpload? = null
	private var loadedBundle: CubismRuntimeBundle? = null
	private var loadedAtlasPages: List<java.awt.image.BufferedImage> = emptyList()
	@Volatile private var generation = 0L
	@Volatile private var loadedGeneration = -1L
	private var loadedPresentation: io.github.psd2live.util.PresentationToken? = null
	private val closing = AtomicBoolean(false)
	private val closed get() = closing.get()
	private val cleanupDone = CompletableDeferred<Unit>()
	private val motionSamples = java.util.concurrent.ConcurrentHashMap.newKeySet<java.util.concurrent.CompletableFuture<*>>()
	@Volatile private var contextFailure: IllegalStateException? = null
	@Volatile private var binding: CubismNativeBinding? = null
	/** The context's resources while a task runs; null in tests. */
	private var resources: PreviewGpuResources? = null
	/** Native renderer objects belong to the context that initialized the binding. */
	private var bindingResources: PreviewGpuResources? = null
	/** How the session renders, for the log; null until the library is loaded. */
	@Volatile var renderPath: String? = null
		private set
	private var model: MemorySegment? = null
	private var parameterIds: List<ParameterId> = emptyList()
	private var writtenParameterIds: Map<ParameterId, String> = emptyMap()
	private var parameterArena: Arena? = null
	private var parameterMemory: MemorySegment? = null
	private var parameterMemoryCapacity = 0
	private class NativeCanvas(var handle: MemorySegment) {
        var lastRenderedFrameTimeNanos = 0L
        var previousFrameWasAnimated = false
        var lastPoseRequest: PreviewRenderRequest? = null
        var lastOutputParameters: Map<ParameterId, Float>? = null
        /** The last request this view rendered, rendered again after a live update so the view shows it at once. */
        var lastRequest: PreviewRenderRequest? = null
    }
    // All handles stay on the same native GL thread, but own their animation/physics state.
    private val nativeCanvases = mutableMapOf<String, NativeCanvas>()
    private val renderedViews = mutableSetOf<String>()
    private var modelSource: ModelSource? = null
    private var loadedFingerprint: CubismBundleFingerprint? = null
    /** How the newest load reached the native models, for tests and diagnostics. */
    @Volatile var lastAppliedReload: CubismPreviewReload? = null
        private set
    private var hasIdleMotion = false
    private var motionSlots: Map<String, Pair<String, Int>> = emptyMap()

    private fun canvasHandle(native: CubismNativeApi, viewId: String): NativeCanvas {
        nativeCanvases[viewId]?.let { return it }
        // The model created while loading serves the first view.
        val loaded = model
        val handle = loaded ?: createModelForAdditionalView(native)
        model = null
        val canvas = NativeCanvas(handle)
        nativeCanvases[viewId] = canvas
        if (loaded == null && hasIdleMotion) native.Live2D_StartMotion(handle, "Idle", 0, 1)
        return canvas
    }

    private fun createModelForAdditionalView(native: CubismNativeApi): MemorySegment {
        val source = requireNotNull(modelSource)
        if (source is ModelSource.InMemory && source.stubbed) {
            val handle = createModel(native, source, "Could not create canvas preview")
            try {
                val pages = loadedAtlasPages
                val bundle = loadedBundle
                val fingerprint = loadedFingerprint
                if (pages.isNotEmpty() && fingerprint != null && pages.size == fingerprint.texturePaths.size) {
                    for (i in pages.indices) {
                        val tex = decodeRgbaTexture(pages[i])
                        if (native.Live2D_ReplaceTexture(handle, i, tex.rgba, tex.rgba.size.toLong(), tex.width, tex.height) == 0) {
                            error(nativeError(native, "OpenGL rejected texture page $i"))
                        }
                    }
                    return handle
                } else if (bundle != null && fingerprint != null) {
                    val bytes = bundle.assets.associate { it.path to it.bytes }
                    for (i in fingerprint.texturePaths.indices) {
                        val png = bytes[fingerprint.texturePaths[i]] ?: continue
                        if (native.Live2D_ReplaceTexture(handle, i, png, png.size.toLong(), 0, 0) == 0) {
                            error(nativeError(native, "OpenGL rejected texture page $i"))
                        }
                    }
                    return handle
                }
            } catch (failure: Throwable) {
                runQuietly { native.Live2D_DestroyModel(handle) }
                throw failure
            }
        }
        return createModel(native, source, "Could not create canvas preview")
    }

    private fun createModel(native: CubismNativeApi, source: ModelSource, failure: String): MemorySegment = when (source) {
        is ModelSource.InMemory -> native.Live2D_CreateModelFromMemory(source.bytes, source.bytes.size.toLong())
        is ModelSource.OnDisk -> native.Live2D_CreateModel(source.manifest.toString())
    }?.takeUnless { it == MemorySegment.NULL } ?: error(nativeError(native, failure))

	/**
	 * Follows [bundle] on the native thread. Requests coalesce to the newest one. With the in-memory entry
	 * points the live models stay: texture-only changes upload just the changed pages, other changes rebuild
	 * each model from memory and restore its pose. Older libraries reload through a materialized directory.
	 */
	fun load(
		bundle: CubismRuntimeBundle,
		parameters: List<ParameterId>,
		presentation: io.github.psd2live.util.PresentationToken? = null,
		atlasPages: List<java.awt.image.BufferedImage> = emptyList(),
	) {
		if (closed) return
		contextFailure?.let { postStatus(it.message); return }
		val target = PendingLoad(++generation, bundle, parameters, presentation, atlasPages)
		loadedGeneration = -1L
		pendingPrepare.set(target)
		if (closed || contextFailure != null) pendingPrepare.compareAndSet(target, null)
		else if (prepareExecutor != null) schedulePrepare()
		else scheduleLoad()
	}

	private fun schedulePrepare() {
		val executor = prepareExecutor ?: return
		if (closed || !prepareScheduled.compareAndSet(false, true)) return
		try {
			executor.execute(::drainPrepares)
		} catch (_: java.util.concurrent.RejectedExecutionException) {
			prepareScheduled.set(false)
		}
	}

	private fun drainPrepares() {
		try {
			while (!closed) {
				val next = pendingPrepare.getAndSet(null) ?: break
				if (next.generation != generation) continue
				val prepared = try {
					prepareLoad(next, lastPreparedFingerprint)
				} catch (failure: Throwable) {
					if (!closed && next.generation == generation) {
						postStatus("prepare Cubism preview: ${failure.message ?: failure.javaClass.simpleName}")
					}
					continue
				}
				lastPreparedFingerprint = prepared.fingerprint
				if (closed || next.generation != generation) continue
				pendingLoad.set(prepared)
				if (!closed && contextFailure == null) scheduleLoad()
			}
		} finally {
			prepareScheduled.set(false)
			if (!closed && pendingPrepare.get() != null) schedulePrepare()
		}
	}

	/**
	 * Performs CPU-heavy load preparation (SHA-256 fingerprinting, MOC3 parameter mapping, stubbed bundle encoding,
	 * and in non-async mode straight-RGBA texture extraction/decoding) so the EDT only runs lightweight GL calls.
	 * In async mode the texture pages are decoded later, only for the pages the computed reload plan needs.
	 */
	private fun prepareLoad(next: PendingLoad, previousFingerprint: CubismBundleFingerprint?): PreparedLoad {
		val fingerprint = CubismBundleFingerprint.of(next.bundle, previousFingerprint)
		val writtenParameterIds = cubismWrittenParameterIds(next.bundle, next.parameters)
		val manifestText = next.bundle.assets.firstOrNull { it.path == next.bundle.manifestPath }?.bytes?.decodeToString()
		val texturePaths = fingerprint.texturePaths
		val stubbedBundleBytes = if (texturePaths.isEmpty()) null
			else encodeCubismPreviewBundle(next.bundle, stubTextures = texturePaths.toSet())
		val prepared = PreparedLoad(next, fingerprint, writtenParameterIds, manifestText, stubbedBundleBytes)
		if (!asyncPrepare && texturePaths.isNotEmpty()) {
			// Non-async preparation has no background executor to decode later, so decode every page now.
			val pages = texturePaths.indices.toList()
			val decoded = pages.map { page -> page to decodeTexturePage(prepared, page) }
			val textures = ArrayList<PreparedRgbaTexture?>(texturePaths.size)
			for (i in texturePaths.indices) textures += null
			for ((page, texture) in decoded) textures[page] = texture
			prepared.rgbaTextures = textures
			prepared.decodedPages = texturePaths.indices.toSet()
		}
		return prepared
	}

	/** Decodes [page] from the atlas page images, or from the bundle's PNG asset when no images were supplied. */
	private fun decodeTexturePage(prepared: PreparedLoad, page: Int): PreparedRgbaTexture? {
		val paths = prepared.fingerprint.texturePaths
		if (page !in paths.indices) return null
		val load = prepared.load
		if (load.atlasPages.size == paths.size) return decodeRgbaTexture(load.atlasPages[page])
		val path = paths[page]
		val bytes = load.bundle.assets.firstOrNull { it.path == path }?.bytes ?: return null
		return decodeRgbaTexture(bytes)
	}

	/** Decodes only [pages] on the prepare executor and schedules the deferred [applyLoad] again when done. */
	private fun requestTextureDecode(prepared: PreparedLoad, pages: Collection<Int>) {
		val executor = prepareExecutor ?: return
		val missing = pages.distinct().filter { it !in prepared.decodedPages && it in prepared.fingerprint.texturePaths.indices }
		if (missing.isEmpty() || prepared.texturesPending) return
		prepared.texturesPending = true
		try {
			executor.execute {
				try {
					var decoded: List<Pair<Int, PreparedRgbaTexture?>> = emptyList()
					var attempted = false
					try {
						if (!closed && prepared.load.generation == generation) {
							decoded = if (missing.size > 1) {
								missing.parallelStream().map { page -> page to decodeTexturePage(prepared, page) }.toList()
							} else {
								missing.map { page -> page to decodeTexturePage(prepared, page) }
							}
							attempted = true
						}
					} catch (_: Throwable) {
						attempted = true
					}
					if (attempted) {
						val textures = ArrayList<PreparedRgbaTexture?>(prepared.fingerprint.texturePaths.size)
						for (i in prepared.fingerprint.texturePaths.indices) textures += prepared.rgbaTextures.getOrNull(i)
						for ((page, texture) in decoded) if (page in textures.indices) textures[page] = texture
						prepared.rgbaTextures = textures
						prepared.decodedPages = prepared.decodedPages + missing
					}
				} finally {
					prepared.texturesPending = false
					if (!closed && prepared.load.generation == generation) scheduleLoad()
				}
			}
		} catch (_: java.util.concurrent.RejectedExecutionException) {
			prepared.texturesPending = false
			if (!closed && prepared.load.generation == generation) {
				// Mark the pages as attempted so applyLoad falls back to the PNG path instead of retrying forever.
				val textures = ArrayList<PreparedRgbaTexture?>(prepared.fingerprint.texturePaths.size)
				for (i in prepared.fingerprint.texturePaths.indices) textures += prepared.rgbaTextures.getOrNull(i)
				prepared.rgbaTextures = textures
				prepared.decodedPages = prepared.decodedPages + missing
				scheduleLoad()
			}
		}
	}

	private fun scheduleLoad() {
		if (closed || !loadScheduled.compareAndSet(false, true)) return
		if (!onNativeThread({ loadScheduled.set(false) }, ::drainLoads)) loadScheduled.set(false)
	}

	private fun abortPendingUpload(native: CubismNativeApi?) {
		val upload = pendingUpload ?: return
		pendingUpload = null
		if (native != null && upload.unownedHandles.isNotEmpty()) {
			val handles = ArrayList(upload.unownedHandles)
			upload.unownedHandles.clear()
			destroyModels(native, handles)
		}
	}

	private fun drainLoads() {
		var yieldBeforeNextChunk = false
		try {
			if (closed) return
			if (prepareExecutor != null) {
				val next = pendingLoad.getAndSet(null)
				if (next != null) {
					if (next.load.generation == generation && !next.texturesPending) {
						val applied = applyLoad(next)
						if (!applied) {
							// The load waits for its texture pages to decode; keep it unless a newer one replaced it.
							if (next.load.generation == generation) pendingLoad.compareAndSet(null, next)
						} else if (pendingUpload != null) {
							// If applyLoad queued chunked texture uploads, yield the EDT before uploading page 0.
							yieldBeforeNextChunk = true
							return
						}
					} else if (next.load.generation == generation) {
						// A decode is still in flight; its completion schedules the next turn.
						pendingLoad.compareAndSet(null, next)
					}
				}
			} else {
				while (!closed) {
					val raw = pendingPrepare.getAndSet(null) ?: break
					if (raw.generation == generation) {
						val prepared = try {
							prepareLoad(raw, loadedFingerprint)
						} catch (failure: Throwable) {
							binding?.api?.let { native -> runBestEffort("CubismSdkPreviewSession.disposeModels") { disposeModels(native) } }
							postStatus("compare runtime bundle: ${failure.message ?: failure.javaClass.simpleName}")
							continue
						}
						applyLoad(prepared)
					}
				}
			}
			val upload = pendingUpload
			if (!closed && upload != null) {
				val current = binding
				if (upload.generation != generation || current == null) {
					abortPendingUpload(current?.api)
				} else {
					stepTextureUpload(current.api, upload)
					if (pendingUpload != null && asyncPrepare) yieldBeforeNextChunk = true
				}
			}
		} finally {
			loadScheduled.set(false)
			if (!closed) {
				val hasPrepared = if (prepareExecutor != null) {
					val pending = pendingLoad.get()
					pending != null && pending.load.generation == generation && !pending.texturesPending
				} else pendingPrepare.get() != null
				if (hasPrepared) {
					scheduleLoad()
				} else if (pendingUpload != null) {
					if (yieldBeforeNextChunk) io.github.psd2live.util.UiThreadDispatch.post { if (!closed) scheduleLoad() }
					else scheduleLoad()
				}
			}
		}
	}

	private fun stepTextureUpload(native: CubismNativeApi, upload: PendingTextureUpload) {
		try {
			val maxPagesThisTurn = if (asyncPrepare) 1 else Int.MAX_VALUE
			var uploaded = 0
			while (upload.nextIndex < upload.pages.size && uploaded < maxPagesThisTurn) {
				if (closed || upload.generation != generation) {
					abortPendingUpload(native)
					return
				}
				val page = upload.pages[upload.nextIndex]
				val tex = upload.textures.getOrNull(page)
					?: error("Missing decoded RGBA texture for page $page")
				for (handle in upload.targets) {
					if (native.Live2D_ReplaceTexture(handle, page, tex.rgba, tex.rgba.size.toLong(), tex.width, tex.height) == 0) {
						error(nativeError(native, "OpenGL rejected texture page $page"))
					}
				}
				upload.nextIndex++
				uploaded++
			}
			if (upload.nextIndex >= upload.pages.size) {
				if (!closed && upload.generation == generation) {
					pendingUpload = null
					upload.unownedHandles.clear()
					upload.onComplete()
				} else {
					// A newer load (or close) superseded this upload during the last chunk. The created
					// models in unownedHandles were never committed, so destroy them instead of leaking them.
					abortPendingUpload(native)
				}
			}
		} catch (failure: Throwable) {
			abortPendingUpload(native)
			postStatus("upload Cubism texture: ${failure.message ?: failure.javaClass.simpleName}")
		}
	}

	private fun finishLoad(prepared: PreparedLoad, applied: CubismPreviewReload, requeue: Boolean) {
		val next = prepared.load
		loadedFingerprint = prepared.fingerprint
		loadedBundle = next.bundle
		loadedAtlasPages = next.atlasPages
		lastAppliedReload = applied
		parameterIds = next.parameters
		writtenParameterIds = prepared.writtenParameterIds
		loadedPresentation = next.presentation
		loadedGeneration = next.generation
		if (requeue) requeueLastRequests()
		postStatus(if (next.generation == generation) "ready" else null)
		scheduleRenderWorker()
	}

	private fun applyLoad(prepared: PreparedLoad): Boolean {
		val next = prepared.load
		var stage = "load native library"
		try {
			val current = binding ?: initializeBinding { stage = it }
			val native = current.api
			abortPendingUpload(native)
			// Older bridges use their hidden context for in-memory models, even in a window.
			val memoryModels = current.memoryModels && (!gpu.providesContext || current.callerContextModels)
			stage = "compare runtime bundle"
			val fingerprint = prepared.fingerprint
			val live = model != null || nativeCanvases.isNotEmpty()
			val plan = planCubismPreviewReload(
				loadedFingerprint.takeIf { live && modelSource is ModelSource.InMemory },
				fingerprint, memoryModels, current.textureReplace,
			)
			// Decode only the pages this plan will actually upload: none for Unchanged, the changed pages
			// for a texture-only reload, and every page when the models are rebuilt from the stub bundle.
			val streamCapable = memoryModels && current.textureReplace && prepared.stubbedBundleBytes != null
			val neededPages: List<Int> = when {
				!streamCapable -> emptyList()
				plan is CubismPreviewReload.Textures -> plan.pages
				plan == CubismPreviewReload.Recreate || plan == CubismPreviewReload.Full ->
					fingerprint.texturePaths.indices.toList()
				else -> emptyList()
			}
			if (neededPages.any { it !in prepared.decodedPages }) {
				if (asyncPrepare) {
					requestTextureDecode(prepared, neededPages)
					return false
				}
			}
			val canStreamRgba = streamCapable && neededPages.isNotEmpty() &&
				neededPages.all { prepared.rgbaTextures.getOrNull(it) != null }
			val nextParameterIds = prepared.writtenParameterIds
			val manifestText = prepared.manifestText
			when (plan) {
				CubismPreviewReload.Unchanged -> finishLoad(prepared, plan, requeue = true)
				is CubismPreviewReload.Textures -> {
					stage = "replace texture pages"
					if (canStreamRgba) {
						val handles = listOfNotNull(model) + nativeCanvases.values.map { it.handle }
						modelSource = ModelSource.InMemory(prepared.stubbedBundleBytes, stubbed = true)
						pendingUpload = PendingTextureUpload(
							generation = next.generation,
							targets = handles,
							unownedHandles = mutableListOf(),
							pages = plan.pages,
							textures = prepared.rgbaTextures,
							onComplete = { finishLoad(prepared, plan, requeue = true) },
						)
						if (!asyncPrepare) {
							pendingUpload?.let { stepTextureUpload(native, it) }
						}
					} else if (replaceTextures(native, next.bundle, fingerprint, plan.pages)) {
						finishLoad(prepared, plan, requeue = true)
					} else {
						stage = "rebuild Cubism model in place"
						recreateInPlace(native, prepared, canStreamRgba = false)
					}
				}
				CubismPreviewReload.Recreate -> {
					stage = "rebuild Cubism model in place"
					recreateInPlace(native, prepared, canStreamRgba)
				}
				CubismPreviewReload.Full -> {
					postStatus(null)
					stage = "dispose previous Cubism model"
					disposeModels(native)
					stage = if (memoryModels) "encode runtime bundle" else "materialize exported runtime family"
					val source = if (canStreamRgba) ModelSource.InMemory(prepared.stubbedBundleBytes, stubbed = true)
						else if (memoryModels) ModelSource.InMemory(encodeCubismPreviewBundle(next.bundle))
						else ModelSource.OnDisk(materialize(next.bundle))
					modelSource = source
					stage = "create Cubism model"
					val loaded = createModel(native, source, "Cubism Core rejected the exported MOC3 model")
					model = loaded
					adoptManifest(manifestText)
					if (hasIdleMotion) {
						stage = "start generated idle motion"
						native.Live2D_StartMotion(loaded, "Idle", 0, 1)
					}
					if (canStreamRgba) {
						pendingUpload = PendingTextureUpload(
							generation = next.generation,
							targets = listOf(loaded),
							unownedHandles = mutableListOf(),
							pages = fingerprint.texturePaths.indices.toList(),
							textures = prepared.rgbaTextures,
							onComplete = { finishLoad(prepared, CubismPreviewReload.Full, requeue = false) },
						)
						if (!asyncPrepare) {
							pendingUpload?.let { stepTextureUpload(native, it) }
						}
					} else {
						finishLoad(prepared, CubismPreviewReload.Full, requeue = false)
					}
				}
			}
			return true
		} catch (failure: Throwable) {
			binding?.api?.let { native -> runBestEffort("CubismSdkPreviewSession.disposeModels") { disposeModels(native) } }
			postStatus("$stage: ${failure.message ?: failure.javaClass.simpleName}")
			return true
		}
	}

	private fun adoptManifest(manifestText: String?) {
		hasIdleMotion = manifestText?.contains("\"Idle\"") == true
		motionSlots = manifestText?.let(::cubismMotionSlots).orEmpty()
	}

	/** Uploads the changed pages into every live model; false when the library refused one of them. */
	private fun replaceTextures(native: CubismNativeApi, bundle: CubismRuntimeBundle, fingerprint: CubismBundleFingerprint, pages: List<Int>): Boolean {
		val handles = listOfNotNull(model) + nativeCanvases.values.map { it.handle }
		val bytes = bundle.assets.associate { it.path to it.bytes }
		for (page in pages) {
			val png = bytes[fingerprint.texturePaths[page]] ?: return false
			for (handle in handles) {
				if (native.Live2D_ReplaceTexture(handle, page, png, png.size.toLong(), 0, 0) == 0) return false
			}
		}
		// Views opened later are created from this bundle, so they see the new pages too.
		modelSource = ModelSource.InMemory(encodeCubismPreviewBundle(bundle))
		return true
	}

	/**
	 * Rebuilds every live model from the new bundle without dropping its view: each keeps its clock and is
	 * set to the pose its old model showed, so the preview does not jump before the next request arrives.
	 */
	private fun recreateInPlace(native: CubismNativeApi, prepared: PreparedLoad, canStreamRgba: Boolean) {
		val next = prepared.load
		val source = if (canStreamRgba) ModelSource.InMemory(requireNotNull(prepared.stubbedBundleBytes), stubbed = true)
		else ModelSource.InMemory(encodeCubismPreviewBundle(next.bundle))
		val known = next.parameters.toSet()
		val created = ArrayList<MemorySegment>()
		try {
			val failure = "Cubism Core rejected the exported MOC3 model"
			val replacements = nativeCanvases.mapValues { createModel(native, source, failure).also(created::add) }
			val idle = if (model != null || nativeCanvases.isEmpty()) createModel(native, source, failure).also(created::add) else null
			val commitSwap = {
				val poses = nativeCanvases.mapValues { (_, canvas) -> copyParameterValues(native, canvas.handle) }
				val previous = modelHandles()
				model = idle
				for ((viewId, canvas) in nativeCanvases) {
					replacements[viewId]?.let { replacement ->
						canvas.handle = replacement
						canvas.lastPoseRequest = null
						canvas.lastOutputParameters = null
					}
				}
				// Destroy any replacement whose view was removed while textures were streaming.
				val orphaned = replacements.filterKeys { it !in nativeCanvases }.values.toList()
				modelSource = source
				destroyModels(native, previous + orphaned)
				adoptManifest(prepared.manifestText)
				idle?.let { if (hasIdleMotion) native.Live2D_StartMotion(it, "Idle", 0, 1) }
				for ((viewId, canvas) in nativeCanvases) {
					val handle = canvas.handle
					if (hasIdleMotion) native.Live2D_StartMotion(handle, "Idle", 0, 1)
					val pose = poses[viewId].orEmpty()
					for ((id, value) in pose) if (id in known) native.Live2D_SetParameterValue(handle, prepared.writtenParameterIds[id] ?: id.raw, value)
					if (pose.isNotEmpty()) native.Live2D_RefreshModel(handle)
				}
				finishLoad(prepared, CubismPreviewReload.Recreate, requeue = true)
			}
			if (canStreamRgba) {
				val targets = ArrayList(created)
				pendingUpload = PendingTextureUpload(
					generation = next.generation,
					targets = targets,
					unownedHandles = targets,
					pages = prepared.fingerprint.texturePaths.indices.toList(),
					textures = prepared.rgbaTextures,
					onComplete = commitSwap,
				)
				// Ownership transferred to pendingUpload.
				created.clear()
				if (!asyncPrepare) {
					pendingUpload?.let { stepTextureUpload(native, it) }
				}
			} else {
				created.clear()
				commitSwap()
			}
		} finally {
			destroyModels(native, created)
		}
	}

	/** After a live update the views render their last request again with the new model. */
	private fun requeueLastRequests() {
		for ((viewId, canvas) in nativeCanvases) {
			val last = canvas.lastRequest ?: continue
			// A native clock advances on its own frames; rendering one again would step it twice.
			if (!last.nativeClock) latestRender.putIfAbsent(viewId, QueuedRender(generation, last))
		}
	}

	private fun modelHandles() = nativeCanvases.values.map { it.handle } + listOfNotNull(model)

	private fun destroyModels(native: CubismNativeApi, handles: List<MemorySegment>) {
		finishAll(handles.map { handle -> { native.Live2D_DestroyModel(handle) } })
	}

	private fun disposeModels(native: CubismNativeApi) {
		abortPendingUpload(native)
		val handles = modelHandles()
		nativeCanvases.clear()
		model = null
		modelSource = null
		loadedFingerprint = null
		loadedBundle = null
		loadedAtlasPages = emptyList()
		destroyModels(native, handles)
	}

	/** Waits until queued native work, including work it queues in turn, has run; for tests. */
	fun awaitIdle() {
		repeat(4) {
			val done = java.util.concurrent.CompletableFuture<Unit>()
			if (!onNativeThread({ done.complete(Unit) }) { done.complete(Unit) }) return
			done.get(10, TimeUnit.SECONDS)
		}
	}

	/**
	 * Starts the motion named [name] on [viewId]'s model. A name is a motion file's, so a loop preset
	 * exported into the idle group is found there; a name no file carries is tried as a group.
	 */
	fun startMotion(name: String, priority: Int = 3, viewId: String = "") {
		if (closed) return
		onNativeThread {
			if (closed || loadedGeneration != generation) return@onNativeThread
			val native = binding?.api ?: return@onNativeThread
			val canvas = canvasHandle(native, viewId)
			canvas.lastPoseRequest = null
			canvas.lastOutputParameters = null
			val handle = canvas.handle
			val (group, index) = motionSlots[name.lowercase()] ?: (name to 0)
			native.Live2D_StartMotion(handle, group, index, priority)
		}
	}

    /** Evaluate a disposable exported model on this session's native thread; the live model is untouched. */
    fun sampleMotion(bundle: CubismRuntimeBundle, parameters: List<ParameterId>, group: String,
                     frames: Int, fps: Int, progress: (Float) -> Unit = {}, cancelled: () -> Boolean = { false }): java.util.concurrent.CompletableFuture<List<Map<ParameterId, Float>>> {
        require(frames in 1..1201 && fps in 15..120)
        val result = java.util.concurrent.CompletableFuture<List<Map<ParameterId, Float>>>()
        motionSamples += result
        result.whenComplete { _, _ -> motionSamples.remove(result) }
        if (closed) { result.completeExceptionally(IllegalStateException("Cubism session closed")); return result }
        contextFailure?.let { result.completeExceptionally(it); return result }
        val queued = onNativeThread({ result.completeExceptionally(it) }) {
            try {
                fun checkpoint() {
                    if (closed || result.isCancelled || cancelled()) throw java.util.concurrent.CancellationException("Motion sampling cancelled")
                }
                checkpoint(); progress(0f)
                val native = (binding ?: initializeBinding {}).api
                checkpoint()
                val directory = stagingRoot?.let { Files.createTempDirectory(it, "psd2live-motion-sample-") }
                    ?: Files.createTempDirectory("psd2live-motion-sample-")
                val samples = ArrayList<Map<ParameterId, Float>>(frames)
                try {
                    val manifest = materialize(bundle, directory, cleanupOnExit = false)
                    checkpoint()
                    val handle = native.Live2D_CreateModel(manifest.toString())
                        ?: error(nativeError(native, "Cubism rejected the observation model"))
                    try {
                        checkpoint()
                        require(native.Live2D_StartMotion(handle, group, 0, 3) != 0) { "Observation motion could not start" }
                        repeat(frames) { index ->
                            checkpoint()
                            native.Live2D_Update(handle, if (index == 0) 0f else 1f / fps)
                            samples += parameters.associateWith { native.Live2D_GetParameterValue(handle, it.raw) }
                            progress((index + 1).toFloat() / frames)
                        }
                        checkpoint()
                    } finally { native.Live2D_DestroyModel(handle) }
                } finally {
                    Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
                }
                checkpoint(); result.complete(samples)
            } catch (failure: Throwable) { result.completeExceptionally(failure) }
        }
        if (!queued) result.completeExceptionally(IllegalStateException("Cubism session closed"))
        return result
    }

    /**
     * Coroutine cancellation cancels the queued future and stops the native loop at its next frame. A runtime that
     * never answers fails with why: a timeout is a cancellation to coroutines, which would end the job as if the
     * caller had cancelled it.
     */
    suspend fun sampleMotionAwait(bundle: CubismRuntimeBundle, parameters: List<ParameterId>, group: String,
                                 frames: Int, fps: Int, progress: (Float) -> Unit, cancelled: () -> Boolean): List<Map<ParameterId, Float>> =
        withTimeoutOrNull(SAMPLE_TIMEOUT_MILLIS) {
            suspendCancellableCoroutine { continuation ->
                val future = sampleMotion(bundle, parameters, group, frames, fps, progress, cancelled)
                continuation.invokeOnCancellation { future.cancel(false) }
                future.whenComplete { samples, failure ->
                    if (failure == null) continuation.resume(samples) else continuation.resumeWithException(failure)
                }
            }
        } ?: throw IllegalStateException("The Cubism runtime did not answer within ${SAMPLE_TIMEOUT_MILLIS / 1000} s. It runs on the " +
            "canvas's OpenGL thread, which a display without GPU rendering may never start; motion_sample with view_render_model " +
            "gives the same poses from the editor's evaluator.")

	private fun materialize(bundle: CubismRuntimeBundle, directory: Path = Files.createTempDirectory("psd2live-preview-model-"), cleanupOnExit: Boolean = true): Path {
		for (asset in bundle.assets) {
			val target = directory.resolve(asset.path.replace('/', java.io.File.separatorChar)).normalize()
			require(target.startsWith(directory)) { "Invalid Cubism model asset path: ${asset.path}" }
			Files.createDirectories(target.parent)
			Files.write(target, asset.bytes)
			if (cleanupOnExit) target.toFile().deleteOnExit()
		}
		if (cleanupOnExit) directory.toFile().deleteOnExit()
		return directory.resolve(bundle.manifestPath.replace('/', java.io.File.separatorChar)).toAbsolutePath().normalize()
	}

    fun removeView(viewId: String) {
        latestRender.remove(viewId)
        latestDelivery.remove(viewId)
        if (!closed) onNativeThread {
            try {
                nativeCanvases.remove(viewId)?.let { binding?.api?.Live2D_DestroyModel(it.handle) }
            } finally {
                if (renderedViews.remove(viewId)) resources?.release(viewId)
            }
        }
    }

	fun render(request: PreviewRenderRequest) {
		if (closed || contextFailure != null || request.width <= 0 || request.height <= 0) return
		latestRender.put(request.viewId, QueuedRender(generation, request))
		scheduleRenderWorker()
	}

	private fun scheduleRenderWorker() {
		if (closed || loadedGeneration != generation || !renderWorkerScheduled.compareAndSet(false, true)) return
		if (!onNativeThread({ renderWorkerScheduled.set(false) }, ::drainRenderRequests)) renderWorkerScheduled.set(false)
	}

	private fun drainRenderRequests() {
		try {
			while (!closed) {
				val queued = latestRender.poll() ?: break
				// A request queued before a reload still describes its view; it renders with the new model.
				if (loadedGeneration != generation) {
					latestRender.putIfAbsent(queued.request.viewId, queued)
					break
				}
				renderFrame(queued)
		}
		} finally {
			renderWorkerScheduled.set(false)
			if (!closed && !latestRender.isEmpty() && loadedGeneration == generation) scheduleRenderWorker()
		}
	}

	private fun renderFrame(queued: QueuedRender) {
		val request = queued.request
		try {
			val frameGeneration = generation
			if (closed || loadedGeneration != frameGeneration) return
			val native = binding?.api ?: return
			val canvas = canvasHandle(native, request.viewId)
			canvas.lastRequest = request
            val handle = canvas.handle
            val reusePose = canvas.lastPoseRequest?.let { previous ->
                previous.animationEnabled == request.animationEnabled &&
					previous.nativeClock == request.nativeClock &&
					(!request.nativeClock || previous.frameTimeNanos == request.frameTimeNanos) &&
                    previous.pointerX == request.pointerX && previous.pointerY == request.pointerY &&
                    previous.parameterOverrides == request.parameterOverrides &&
                    previous.pointerTrackingEnabled == request.pointerTrackingEnabled &&
                    previous.lockedParameters == request.lockedParameters &&
                    previous.parameterDefinitions == request.parameterDefinitions
            } == true
			var needsRefresh: Boolean
            if (reusePose) {
                needsRefresh = false
            } else if (request.nativeClock) {
				// X runs through Cubism's look updater before physics so hair receives the head
				// movement. Y is deliberately zero here because Cubism also maps it to AngleZ.
				native.Live2D_SetDragging(handle, request.pointerX, CUBISM_NATIVE_POINTER_Y)
				native.Live2D_Update(handle, animationDeltaTime(canvas, request))
				// Apply vertical head/eye tracking after the scheduler without touching AngleZ.
				applyAnimatedVerticalTracking(native, handle, request.pointerY)
				// Locked inspector values remain authoritative over motion/physics outputs.
				applyParameterValues(native, handle, request.parameterOverrides)
				needsRefresh = request.pointerY != 0f || request.parameterOverrides.isNotEmpty()
			} else {
				// Do not call Update(0): Cubism may still restore the paused motion's old values.
				canvas.previousFrameWasAnimated = false
				canvas.lastRenderedFrameTimeNanos = request.frameTimeNanos
				// A slider changes one value in a full pose map. The native model retains the other
				// values, so avoid a JNA call and Cubism ID lookup for every unchanged parameter.
				val previous = canvas.lastPoseRequest?.takeUnless { it.nativeClock }?.parameterOverrides
				for ((id, value) in request.parameterOverrides) {
					if (previous == null || previous[id] != value) {
						native.Live2D_SetParameterValue(handle, writtenParameterIds[id] ?: id.raw, value)
					}
				}
				// Paused previews cannot advance Cubism's smoothed drag manager. Apply the static
				// look offsets directly so mouse tracking remains useful while inspecting a pose.
				val tracked = pointerPreviewPose(request.parameterOverrides, request.pointerX, request.pointerY,
					request.parameterDefinitions, request.pointerTrackingEnabled, request.lockedParameters)
				for (tracking in CUBISM_POINTER_TRACKING_BINDINGS) {
					val id = ParameterId(tracking.parameterId)
					tracked[id]?.let { native.Live2D_SetParameterValue(handle, id.raw, it) }
				}
				needsRefresh = true
			}
			// Native motion/physics and look updates can add after the SDK's setters clamp.
			// Bound the final pose before geometry evaluation, using this model's edited ranges.
			var outputParameters: Map<ParameterId, Float>? = if (reusePose) canvas.lastOutputParameters else null
			if (!reusePose && request.parameterDefinitions.isNotEmpty()) {
				val pose = copyParameterValues(native, handle)
				val bounded = boundedPreviewPose(pose, request.parameterDefinitions)
				if (bounded !== pose) {
					for ((id, value) in bounded) if (value != pose[id]) native.Live2D_SetParameterValue(handle, writtenParameterIds[id] ?: id.raw, value)
					needsRefresh = true
				}
				outputParameters = bounded
			}
			if (needsRefresh) native.Live2D_RefreshModel(handle)
			if (!reusePose) {
				if (outputParameters == null) outputParameters = copyParameterValues(native, handle)
				canvas.lastPoseRequest = request
				canvas.lastOutputParameters = outputParameters
			}
			val finalOutputParameters = outputParameters ?: copyParameterValues(native, handle).also {
				canvas.lastOutputParameters = it
			}

			val target = resources
			val presentation = loadedPresentation?.frame(request.viewId, if (io.github.psd2live.util.PresentationMeasurements.onCompleted != null)
                io.github.psd2live.util.PresentationCamera(request.width, request.height, request.scale, request.offsetX, request.offsetY) else null)
			// Cubism's renderer feeds vertices from client memory, which a core profile does not have.
			check(target == null || target.compatibilityOpenGl) {
				if (target?.coreProfile == true) "Cubism needs a compatibility OpenGL context; the window's is a core profile"
				else "Official Cubism SDK renderer requires an OpenGL window (use p2lrt Cubism Host on Direct3D 12 / Metal, or switch Windows Graphics API to OpenGL)"
			}
			if (target != null) {
				// Cubism draws GL's way up; the target turns it upright into the texture the canvas draws.
				renderedViews += request.viewId
				check(target.render(request.viewId, request.width, request.height, bottomUp = true, presentation = presentation) { _, _, _ ->
					native.Live2D_Draw(handle, request.width, request.height, request.scale, request.offsetX, request.offsetY)
				}) { "Cubism frame rendering failed" }
			} else {
				native.Live2D_Draw(handle, request.width, request.height, request.scale, request.offsetX, request.offsetY)
			}
			val frame = PreviewFrame(
				width = request.width,
				height = request.height,
				parameters = finalOutputParameters,
				animationEnabled = request.animationEnabled,
                viewId = request.viewId,
                cameraScale = request.scale,
                cameraOffsetX = request.offsetX,
                cameraOffsetY = request.offsetY,
                presentation = presentation,
			)
			if (!closed && frameGeneration == generation) postFrame(frameGeneration, frame)
		} catch (failure: Throwable) {
			postStatus(failure.message ?: failure.javaClass.simpleName)
		}
	}

	private fun animationDeltaTime(canvas: NativeCanvas, request: PreviewRenderRequest): Float {
		val requested = request.deltaTime.coerceIn(0f, 0.1f)
		val sinceLast = request.frameTimeNanos - canvas.lastRenderedFrameTimeNanos
		// Frame stamps come from two clocks: the pump's vsync time, and System.nanoTime while paused. A stamp
		// behind the last one must not pin the clock at zero: a motion that never reaches its end keeps its
		// priority, and Cubism then turns every later motion away.
		val elapsed = if (canvas.previousFrameWasAnimated && canvas.lastRenderedFrameTimeNanos > 0L && sinceLast > 0L) {
			(sinceLast / 1_000_000_000f).coerceAtMost(0.1f)
		} else {
			requested
		}
		canvas.lastRenderedFrameTimeNanos = request.frameTimeNanos
		canvas.previousFrameWasAnimated = true
		return elapsed
	}

	private fun applyParameterValues(native: CubismNativeApi, handle: MemorySegment, values: Map<ParameterId, Float>) {
		for ((id, value) in values) native.Live2D_SetParameterValue(handle, writtenParameterIds[id] ?: id.raw, value)
	}

	private fun applyAnimatedVerticalTracking(native: CubismNativeApi, handle: MemorySegment, y: Float) {
		if (y == 0f) return
		for (binding in CUBISM_POINTER_TRACKING_BINDINGS) {
			val amount = y * binding.yScale
			if (amount == 0f) continue
			val current = native.Live2D_GetParameterValue(handle, binding.parameterId)
			native.Live2D_SetParameterValue(handle, binding.parameterId, current + amount)
		}
	}

	private var parameterOutputBuffer = FloatArray(0)

	private fun copyParameterValues(native: CubismNativeApi, handle: MemorySegment): Map<ParameterId, Float> {
		val count = native.Live2D_GetParameterCount(handle).coerceAtLeast(0)
		if (count == 0) return emptyMap()
		val outputMemory = ensureParameterMemory(count)
		val copied = native.Live2D_CopyParameterValues(handle, outputMemory, count).coerceIn(0, count)
		if (parameterOutputBuffer.size < copied) parameterOutputBuffer = FloatArray(copied)
		val output = parameterOutputBuffer
		if (copied > 0) MemorySegment.copy(outputMemory, ValueLayout.JAVA_FLOAT, 0L, output, 0, copied)
		val limit = minOf(copied, parameterIds.size)
		return buildMap(limit) {
			for (index in 0 until limit) put(parameterIds[index], output[index])
		}
	}

	private fun ensureParameterMemory(requiredFloats: Int): MemorySegment {
		val existing = parameterMemory
		if (existing != null && parameterMemoryCapacity >= requiredFloats) return existing
		closeParameterMemory()
		val arena = Arena.ofAuto()
		return arena.allocate(ValueLayout.JAVA_FLOAT, requiredFloats.toLong()).also {
			parameterArena = arena
			parameterMemory = it
			parameterMemoryCapacity = requiredFloats
		}
	}

	/**
	 * Loads the library and initializes it on the context the tasks run with, or on its own hidden one when they
	 * have none (tests).
	 */
	private fun initializeBinding(stage: (String) -> Unit): CubismNativeBinding {
		val activeResources = resources
		check(activeResources == null || activeResources.compatibilityOpenGl) {
			if (activeResources?.coreProfile == true) "Cubism needs a compatibility OpenGL context; the window's is a core profile"
			else "Official Cubism SDK renderer requires an OpenGL window (use p2lrt Cubism Host on Direct3D 12 / Metal, or switch Windows Graphics API to OpenGL)"
		}
		stage("load native library")
		val loaded = nativeLoader()
		val native = loaded.api
		require(!gpu.providesContext || loaded.drawCurrent) {
			"This Cubism bridge cannot draw on the window's context; rebuild native/live2d_renderer"
		}
		// With no verified teardown after an initialization error, leave the lease claimed.
		loaded.claimRuntime()
		if (gpu.providesContext) {
			stage("initialize Cubism runtime")
			require(native.Live2D_Init() != 0) { nativeError(native, "Cubism runtime initialization failed") }
			renderPath = if (loaded.callerContextModels) "texture" else "texture · models from files (rebuild native/live2d_renderer for in-memory reloads)"
		} else {
			stage("initialize offscreen Cubism runtime")
			require(native.Live2D_InitOffscreen() != 0) { nativeError(native, "Cubism runtime initialization failed") }
			renderPath = "offscreen"
		}
		bindingResources = resources
		binding = loaded
		return loaded
	}

	private fun postFrame(frameGeneration: Long, frame: PreviewFrame) {
		latestDelivery.put(frame.viewId, QueuedDelivery(frameGeneration, frame))
		if (deliveryScheduled.compareAndSet(false, true)) io.github.psd2live.util.UiThreadDispatch.post(::deliverLatestFrame)
	}

	private fun deliverLatestFrame() {
		try {
			val delivery = latestDelivery.poll()
			if (!closed && delivery != null && delivery.generation == generation) onFrame(delivery.frame)
		} finally {
			deliveryScheduled.set(false)
			if (!closed && !latestDelivery.isEmpty() && deliveryScheduled.compareAndSet(false, true)) {
				io.github.psd2live.util.UiThreadDispatch.post(::deliverLatestFrame)
			}
		}
	}

	private fun nativeError(native: CubismNativeApi, fallback: String): String {
		val ptr = native.Live2D_GetLastError()
		if (ptr == null || ptr == MemorySegment.NULL) return fallback
		return ptr.reinterpret(Long.MAX_VALUE).getString(0, Charsets.UTF_8).ifBlank { fallback }
	}

	private fun postStatus(status: String?) {
		if (!closed) io.github.psd2live.util.UiThreadDispatch.post { if (!closed) onStatus(status) }
	}

	/** Called by normal desktop quit while the primary window can still drain a render turn. */
	suspend fun closeBeforeWindowDisposal() {
		val hasOwner = binding != null || loadScheduled.get()
		close()
		if (hasOwner && withTimeoutOrNull(CLOSE_WINDOW_GRACE_MILLIS) { cleanupDone.await() } == null)
			System.err.println("Cubism preview owner did not run a final OpenGL turn")
	}

	override fun close() {
		if (!closing.compareAndSet(false, true)) return
		motionSamples.forEach { it.completeExceptionally(IllegalStateException("Cubism session closed")) }
		generation++
		latestRender.clear()
		latestDelivery.clear()
		pendingPrepare.set(null)
		pendingLoad.set(null)
		prepareExecutor?.shutdownNow()
		if (!onNativeThread({ cleanupDone.complete(Unit) }) {
			try {
				closeOnNativeThread()
			} catch (failure: Throwable) {
				System.err.println("Cubism preview cleanup failed: $failure")
			} finally {
				cleanupDone.complete(Unit)
			}
		}) cleanupDone.complete(Unit)
		gpu.close()
	}

	private fun closeOnNativeThread() {
		val active = binding ?: return
		val owner = resources
		val views = renderedViews.toList()
		renderedViews.clear()
		binding = null
		bindingResources = null
		try {
			finishAll(listOf(
				{ disposeModels(active.api) },
				{ if (owner != null) finishAll(views.map { viewId -> { owner.release(viewId) } }) },
				{ active.api.Live2D_Shutdown() },
			))
			active.releaseRuntime()
		} finally {
			closeParameterMemory()
		}
	}

	/** Queues [task] as a GPU task; false once the executor is closed. */
	private fun onNativeThread(onUnavailable: (IllegalStateException) -> Unit = {}, task: () -> Unit): Boolean =
		gpu.execute { context ->
			if (binding != null && bindingResources !== context) abandonLostContext()
			val failure = contextFailure ?: if (gpu.providesContext && context == null)
				IllegalStateException("Cubism needs the main window OpenGL context") else null
			if (failure != null) {
				onUnavailable(failure)
				return@execute
			}
			resources = context
			try { task() } finally { resources = null }
		}

	/** The cached bridge still owns the lost context's native state. Its lease stays claimed until exit. */
	private fun abandonLostContext() {
		val failure = IllegalStateException("Cubism lost its OpenGL context. Restart PSD2Live to use Cubism preview again.")
		contextFailure = failure
		binding = null
		bindingResources = null
		renderPath = null
		model = null
		pendingUpload = null
		nativeCanvases.clear()
		renderedViews.clear()
		modelSource = null
		loadedFingerprint = null
		loadedBundle = null
		loadedAtlasPages = emptyList()
		loadedPresentation = null
		loadedGeneration = -1L
		pendingPrepare.set(null)
		pendingLoad.set(null)
		latestRender.clear()
		latestDelivery.clear()
		parameterIds = emptyList()
		writtenParameterIds = emptyMap()
		closeParameterMemory()
		hasIdleMotion = false
		motionSlots = emptyMap()
		postStatus(failure.message)
	}

	private fun closeParameterMemory() {
		parameterArena = null
		parameterMemory = null
		parameterMemoryCapacity = 0
	}

	private object CubismNativeRuntime {
		private fun isWindows(): Boolean =
			System.getProperty("os.name").contains("windows", ignoreCase = true)

		private fun isLinux(): Boolean =
			System.getProperty("os.name").contains("linux", ignoreCase = true)

		private fun isArm64(): Boolean = System.getProperty("os.arch").orEmpty().lowercase().let { it == "aarch64" || it == "arm64" }

		private fun isAmd64(): Boolean = System.getProperty("os.arch").orEmpty().lowercase().let { it == "amd64" || it == "x86_64" }

		/** The Cubism Core ships for Windows x86-64 and Linux x86-64, and for Linux arm64 as an experimental library. */
		private fun getPlatformDir(): String = when {
			isWindows() && isAmd64() -> "windows-x86_64"
			isLinux() && isAmd64() -> "linux-x86_64"
			isLinux() && isArm64() -> "linux-arm64"
			else -> throw UnsupportedOperationException(
				"Cubism SDK preview requires Windows x86-64 or Linux x86-64 / arm64. " +
					"Platform: ${System.getProperty("os.name")} ${System.getProperty("os.arch")}"
			)
		}

		private fun getLibraryName(): String = when {
			isWindows() -> "live2d_renderer.dll"
			isLinux() -> "liblive2d_renderer.so"
			else -> throw UnsupportedOperationException("Unsupported platform")
		}

		private fun runtimeFiles(): List<String> = listOf(
			getLibraryName(),
			"FrameworkShaders/FragShaderSrc.frag",
			"FrameworkShaders/FragShaderSrcAlphaBlend.frag",
			"FrameworkShaders/FragShaderSrcBlend.frag",
			"FrameworkShaders/FragShaderSrcColorBlend.frag",
			"FrameworkShaders/FragShaderSrcCopy.frag",
			"FrameworkShaders/FragShaderSrcMask.frag",
			"FrameworkShaders/FragShaderSrcMaskBlend.frag",
			"FrameworkShaders/FragShaderSrcMaskInverted.frag",
			"FrameworkShaders/FragShaderSrcMaskInvertedBlend.frag",
			"FrameworkShaders/FragShaderSrcMaskInvertedPremultipliedAlpha.frag",
			"FrameworkShaders/FragShaderSrcMaskInvertedPremultipliedAlphaBlend.frag",
			"FrameworkShaders/FragShaderSrcMaskPremultipliedAlpha.frag",
			"FrameworkShaders/FragShaderSrcMaskPremultipliedAlphaBlend.frag",
			"FrameworkShaders/FragShaderSrcPremultipliedAlpha.frag",
			"FrameworkShaders/FragShaderSrcPremultipliedAlphaBlend.frag",
			"FrameworkShaders/FragShaderSrcSetupMask.frag",
			"FrameworkShaders/VertShaderSrc.vert",
			"FrameworkShaders/VertShaderSrcBlend.vert",
			"FrameworkShaders/VertShaderSrcCopy.vert",
			"FrameworkShaders/VertShaderSrcMasked.vert",
			"FrameworkShaders/VertShaderSrcMaskedBlend.vert",
			"FrameworkShaders/VertShaderSrcSetupMask.vert",
		)

		// Keep one extracted library and proxy per process, including capability checks. Cache a failed
		// attempt too: a failure after the OS loads the library must not load a second copy.
		private val loaded by lazy { runCatching(::loadOnce) }

		fun load(): CubismNativeBinding = loaded.getOrThrow()

		private fun loadOnce(): CubismNativeBinding {
			val platformDir = getPlatformDir()
			val libraryName = getLibraryName()

			val customPathStr = System.getProperty("psd2live.cubism.path")
				?.ifBlank { null }
				?: System.getenv("CUBISM_SDK_PATH")?.ifBlank { null }
				?: System.getenv("LIVE2D_SDK_PATH")?.ifBlank { null }
			val customDir = customPathStr?.let { Path.of(it) }

			fun stageAndOpen(baseDir: Path?): SymbolLookup {
				val directory = if (baseDir == null) {
					Files.createTempDirectory("psd2live-cubism-5-r5-")
				} else {
					Files.createDirectories(baseDir)
					Files.createTempDirectory(baseDir, "psd2live-cubism-5-r5-")
				}
				return try {
					for (relative in runtimeFiles()) extract(directory, relative, customDir, platformDir)
					SymbolLookup.libraryLookup(directory.resolve(libraryName), Arena.global())
				} catch (failure: Throwable) {
					runQuietly { directory.toFile().deleteRecursively() }
					throw failure
				}
			}
			val lookup = try {
				stageAndOpen(null)
			} catch (primaryFailure: Throwable) {
				val fallbackBase = runCatching {
					System.getProperty("user.home")?.takeIf(String::isNotBlank)?.let { Path.of(it, ".psd2live", "cache", "cubism-5-r5") }
				}.getOrNull() ?: throw primaryFailure
				try {
					stageAndOpen(fallbackBase)
				} catch (fallbackFailure: Throwable) {
					fallbackFailure.addSuppressed(primaryFailure)
					throw fallbackFailure
				}
			}
			validateCubismLookup(lookup)
			fun exports(symbol: String) = lookup.find(symbol).isPresent
			pendingCubismLookup = lookup
			val api = try {
				FfmCubismNativeApi
			} finally {
				pendingCubismLookup = null
			}
			return CubismNativeBinding(
				api = api,
				memoryModels = exports("Live2D_CreateModelFromMemory"),
				textureReplace = exports("Live2D_ReplaceTexture"),
				drawCurrent = exports("Live2D_Init") && exports("Live2D_Draw"),
				callerContextModels = exports("Live2D_UsesCallerContext"),
			)
		}

		private fun extract(directory: Path, relative: String, customDir: Path? = null, platformDir: String) {
			val target = directory.resolve(relative).normalize()
			require(target.startsWith(directory)) { "Invalid Cubism runtime resource path: $relative" }
			Files.createDirectories(target.parent)

			// 1. External custom path configured via property or environment variable
			if (customDir != null) {
				val candidate = customDir.resolve(relative).normalize()
				if (Files.isRegularFile(candidate)) {
					Files.copy(candidate, target, StandardCopyOption.REPLACE_EXISTING)
					target.toFile().deleteOnExit()
					return
				}
			}

			// 2. What native/build_live2d_renderer deployed into the source checkout a development build runs from
			val deployed = deployedRendererFile(platformDir, relative)
			if (deployed != null) {
				Files.copy(deployed, target, StandardCopyOption.REPLACE_EXISTING)
				target.toFile().deleteOnExit()
				return
			}

			// 3. Classpath resource
			val resource = "/cubism/$platformDir/$relative"
			val input = CubismSdkPreviewSession::class.java.getResourceAsStream(resource)
				?: error(
					"Missing Cubism SDK 5-r.5 runtime resource: $relative. " +
						"Official Live2D SDK binaries are not distributed with PSD2Live. " +
						"Please configure CUBISM_SDK_PATH or place binaries in src/main/resources/cubism/$platformDir/. " +
						"See docs/zh/guide/EXTERNAL_SDK_SETUP.md for setup instructions."
				)
			input.use { Files.copy(it, target, StandardCopyOption.REPLACE_EXISTING) }
			target.toFile().deleteOnExit()
		}
	}

}

/**
 * Where each motion of a model3 manifest sits, keyed by the lower-case name its file carries
 * (`model.idleCute.motion3.json` is `idlecute`): its group and its index within it.
 */
fun cubismMotionSlots(manifest: String): Map<String, Pair<String, Int>> {
	val motions = runCatching {
		Json.parseToJsonElement(manifest).jsonObject["FileReferences"]?.jsonObject?.get("Motions")?.jsonObject
	}.getOrNull() ?: return emptyMap()
	return buildMap {
		for ((group, entries) in motions) {
			(entries as? JsonArray)?.forEachIndexed { index, entry ->
				val file = (entry as? JsonObject)?.get("File")?.jsonPrimitive?.content ?: return@forEachIndexed
				val name = file.substringAfterLast('/').removeSuffix(".motion3.json").substringAfterLast('.')
				putIfAbsent(name.lowercase(), group to index)
			}
		}
	}
}

/** How long a motion sample may wait for the native runtime before it fails. */
private const val SAMPLE_TIMEOUT_MILLIS = 45_000L
private const val CLOSE_WINDOW_GRACE_MILLIS = 1_000L

/** Execute each distinct release once, even if a previous native call throws. */
private fun finishAll(actions: Iterable<() -> Unit>) {
	var failure: Throwable? = null
	for (action in actions) {
		try {
			action()
		} catch (error: Throwable) {
			val previous = failure
			if (previous == null) failure = error else if (previous !== error) previous.addSuppressed(error)
		}
	}
	failure?.let { throw it }
}
