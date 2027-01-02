/** Unified `p2lrt`-backed preview session driving both native `.p2lrt` and clean-room Cubism Host backends. */
package io.github.psd2live.core

import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.targets.runtime.P2lrt
import io.github.psd2live.util.runQuietly
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO
import javax.swing.SwingUtilities

/**
 * Unified `p2lrt`-backed preview session driving both [PreviewBackend.P2LRT] (compiled `.p2lrt` + advanced skinning/XPBD
 * simulation) and [PreviewBackend.CUBISM] (exported `.moc3` + `.model3.json` bundle evaluated through `p2lrt`'s
 * clean-room Cubism Host Layer against a user-installed `Live2DCubismCore`).
 *
 * Both backends share the exact same multi-window OpenGL 3.2+ Core Profile renderer ([PreviewP2lrtRenderer]),
 * premultiplied-alpha mipmap textures, MSAA/SSAA antialiasing, and SHA-256 byte-digest reload coalescing so unchanged
 * rigs or texture-only edits preserve live simulation, physics pendulums and playing motions without resetting.
 */
class P2lrtPreviewSession(
	private val onFrame: (PreviewFrame) -> Unit,
	private val onStatus: (String?) -> Unit,
	val backend: PreviewBackend = PreviewBackend.P2LRT,
) : AutoCloseable {

	private class SharedModel(
		val id: Long,
		val model: P2lRuntime.Model,
		val digest: ByteArray,
		val writtenParameterIds: Map<ParameterId, String> = emptyMap(),
		val canonicalByWritten: Map<String, ParameterId> = emptyMap(),
		val writtenDrawableIds: Map<String, String> = emptyMap(),
		val motionSlots: Map<String, Pair<String, Int>> = emptyMap(),
	) {
		private val refs = AtomicInteger(1)

		fun retain(): Boolean {
			while (true) {
				val current = refs.get()
				if (current <= 0) return false
				if (refs.compareAndSet(current, current + 1)) return true
			}
		}

		fun release() {
			if (refs.decrementAndGet() == 0) runQuietly { model.close() }
		}
	}

	private class Loaded(
		val generation: Long,
		val shared: SharedModel,
		val pages: List<BufferedImage>,
		val presentation: io.github.psd2live.util.PresentationToken?,
		val cubismFingerprint: CubismBundleFingerprint? = null,
	) {
		private val refs = AtomicInteger(1)

		fun retain(): Boolean {
			while (true) {
				val current = refs.get()
				if (current <= 0) return false
				if (refs.compareAndSet(current, current + 1)) return true
			}
		}

		fun release() {
			if (refs.decrementAndGet() == 0) shared.release()
		}
	}

	private class PendingModel(
		val generation: Long,
		val model: RigPreviewModel,
		val presentation: io.github.psd2live.util.PresentationToken?,
	)

	private class Delivery(val generation: Long, val frame: PreviewFrame)

	private class View(
		val rig: P2lRuntime.Rig,
		var owner: Loaded,
		val gpu: PreviewWindowGpu,
		var generation: Long,
		val idleClipIndex: Int,
	) {
		/** Serializes this rig's native use with a close on another thread, preventing native UAF. */
		val native = Any()
		var nativeClosed = false
		var advanced = -1
		var behaviorFlags = -1
		/** The frame time of the last step, for the simulation's or Cubism scheduler's clock. */
		var lastFrameNanos = 0L
		var lastWasNativeClock = false
		/** The rig's default values, reset per frame without allocating. */
		var values = FloatArray(0)
		var currentValues = FloatArray(0)
		var lastInputValues = FloatArray(0)
		var lastInputValid = false
		var lastCurrentValues = FloatArray(0)
		var lastCurrentValid = false
		/** `parameterIds` by raw id and preallocated `ParameterId` keys, built once per rig instead of on every frame. */
		var parameterIndex: Map<String, Int>? = null
		var parameterIdObjects: Array<ParameterId>? = null
		/** `meshIds` by raw id, built once per rig for O(1) visibility and draw-order override updates. */
		var meshIndex: Map<String, Int>? = null
		var lastHiddenDrawableIds: Set<String> = emptySet()
		var lastHiddenMeshIndices: IntArray = IntArray(0)
		var lastDrawOrderOverrides: Map<String, Float> = emptyMap()
		var lastDrawOrderMeshIndices: IntArray = IntArray(0)
		/** Cached slot mapping from incoming `ParameterFloatMap.keyArray` -> native rig parameter index (zero per-frame HashMap lookups). */
		var lastOverrideKeyArray: Array<ParameterId>? = null
		var lastOverrideSlots: IntArray = IntArray(0)
		var lastCubismDefsRef: List<io.github.psd2live.rig.model.Parameter>? = null
		var cubismMins: FloatArray = FloatArray(0)
		var cubismMaxs: FloatArray = FloatArray(0)
		var cubismDefaults: FloatArray = FloatArray(0)
		var cubismHasRange: BooleanArray = BooleanArray(0)
		var lastFeatures: Int = -1
		var lastNativeClock: Boolean = false
		var lastPointerX: Float = Float.NaN
		var lastPointerY: Float = Float.NaN
		var lastPointerTracking: Boolean = false
		var lastPoseOverrides: Map<ParameterId, Float>? = null
		var lastOutputParameters: Map<ParameterId, Float>? = null
		var evalStamp: Long = 0L
		val interactive = PreviewInteractiveController()

		fun rebindOwner(next: Loaded): Boolean {
			if (!next.retain()) return false
			val old = owner
			owner = next
			generation = next.generation
			lastInputValid = false
			lastCurrentValid = false
			old.release()
			return true
		}

		fun closeNative() {
			val toRelease: Loaded
			synchronized(native) {
				if (nativeClosed) return
				nativeClosed = true
				toRelease = owner
				runQuietly { rig.close() }
			}
			toRelease.release()
		}
	}

	/**
	 * One context's renderer (or cached initialization failure when the driver lacks `#version 150` / GL 3.2+)
	 * and the shared model + page list its meshes and textures are uploaded for.
	 */
	private class ContextRenderer(
		val renderer: PreviewP2lrtRenderer?,
		val initFailure: String? = null,
	) : AutoCloseable {
		var sharedId = -1L
		var pages: List<BufferedImage>? = null
		/** The shared model id whose upload failed (a page past the GPU's limit, or out of memory): not retried every frame. */
		var failedSharedId = -1L
		var reportedInitFailure = false
		override fun close() {
			renderer?.close()
		}
	}

	private val threadName = if (backend == PreviewBackend.CUBISM) "p2lrt-cubism-preview-compile" else "p2lrt-preview-compile"
	private val compiler = Executors.newSingleThreadExecutor { Thread(it, threadName).apply { isDaemon = true } }
	private val latestRender = CanvasLatestQueue<PreviewRenderRequest>()
	private val renderScheduled = ConcurrentHashMap<PreviewWindowGpu, CanvasRenderWake>()
	private val latestDelivery = CanvasLatestQueue<Delivery>()
	private val deliveryScheduled = AtomicBoolean(false)
	private val pendingModel = AtomicReference<PendingModel?>(null)
	private val compileScheduled = AtomicBoolean(false)
	private val lock = Any()
	private val generation = AtomicLong()
	private val sharedIdSeq = AtomicLong()
	@Volatile private var loaded: Loaded? = null
	@Volatile private var closed = false
	private var runtime: P2lRuntime? = null
	private val views = HashMap<String, View>()
	private val lastRequests = HashMap<String, PreviewRenderRequest>()
	private val serviceKey = Any()

	/** How frames reach the window, for the log. */
	val renderPath: String get() = "texture"

	/** Compiles [model] in the background and plays it; requests coalesce to the newest model. */
	fun load(model: RigPreviewModel, presentation: io.github.psd2live.util.PresentationToken? = null) {
		if (closed) return
		synchronized(lock) {
			if (closed) return
			pendingModel.set(PendingModel(generation.incrementAndGet(), model, presentation))
		}
		scheduleCompile()
	}

	/** Queues an interactive sandbox command for [viewId] (or all views when empty) on `p2lrt`. */
	fun sendInteractive(command: PreviewInteractiveCommand, viewId: String = "") {
		if (closed || backend != PreviewBackend.P2LRT) return
		val targets = synchronized(lock) {
			if (viewId.isEmpty()) views.values.toList() else listOfNotNull(views[viewId])
		}
		for (v in targets) v.interactive.queue.offer(command)
	}

	/** Starts a named Cubism motion (or group name) on [viewId] (or all views when empty) when running [PreviewBackend.CUBISM]. */
	fun startMotion(name: String, priority: Int = 3, viewId: String = "") {
		if (closed || backend != PreviewBackend.CUBISM) return
		val targets = synchronized(lock) {
			val current = loaded ?: return
			val matched = if (viewId.isEmpty()) views.values.toList() else listOfNotNull(views[viewId])
			matched.map { it to current }
		}
		for ((view, current) in targets) {
			synchronized(view.native) {
				if (view.nativeClosed) continue
				val slot = current.shared.motionSlots[name.lowercase()]
				val clipIndex = if (slot != null) {
					view.rig.groupClip(slot.first, slot.second)
				} else {
					view.rig.groupClip(name, 0).takeIf { it >= 0 }
						?: view.rig.clipIds.indexOfFirst { it.equals(name, ignoreCase = true) }
				}
				if (clipIndex >= 0) {
					view.rig.playLayer(0, clipIndex, priority)
					view.lastOutputParameters = null
				}
			}
		}
	}

	private fun scheduleCompile() {
		if (closed || !compileScheduled.compareAndSet(false, true)) return
		try {
			compiler.execute(::drainCompiles)
		} catch (_: RejectedExecutionException) {
			compileScheduled.set(false)
		}
	}

	private fun drainCompiles() {
		try {
			while (!closed) {
				val pending = pendingModel.getAndSet(null) ?: break
				val model = pending.model
				val target = pending.generation
				val previous = synchronized(lock) { loaded }
				val result = runCatching {
					val rt = synchronized(lock) {
						runtime ?: (P2lRuntime.load() ?: error("The PSD2Live runtime library is not available")).also { runtime = it }
					}
					if (backend == PreviewBackend.CUBISM) {
						compileCubism(rt, model, target, pending.presentation, previous)
					} else {
						try {
							compileP2lrt(rt, model, target, pending.presentation, previous, simulations = true)
						} catch (failure: Throwable) {
							// A simulation that cannot be prepared must not take the whole preview down: play the rig without it.
							try { compileP2lrt(rt, model, target, pending.presentation, previous, simulations = false) }
							catch (fallback: Throwable) { fallback.addSuppressed(failure); throw fallback }
						}
					}
				}
				result.onFailure {
					// Keep the last model drawing: a failed build of a newer document must not blank the preview.
					val prefix = if (backend == PreviewBackend.CUBISM) "cubism host" else "compile p2lrt"
					postStatus("$prefix: ${it.message ?: it.javaClass.simpleName}", target)
				}
				val next = result.getOrNull() ?: continue
				var replaced: Loaded? = null
				val accepted = synchronized(lock) {
					if (closed || target != generation.get()) false
					else { replaced = loaded; loaded = next; true }
				}
				if (!accepted) { next.release(); continue }
				replaced?.release()
				postStatus("ready", target)
				// Every view renders its last request again with the new rig.
				val gpus = synchronized(lock) { lastRequests.values.mapNotNull { it.gpu }.toSet() }
				gpus.forEach(::scheduleRender)
			}
		} finally {
			compileScheduled.set(false)
			if (!closed && pendingModel.get() != null) scheduleCompile()
		}
	}

	private fun compileP2lrt(
		runtime: P2lRuntime,
		model: RigPreviewModel,
		target: Long,
		presentation: io.github.psd2live.util.PresentationToken?,
		previous: Loaded?,
		simulations: Boolean,
	): Loaded {
		val bytes = P2lrt.write(RigIrCompiler.compile(model, simulations = simulations, includeTexturePngs = false))
		val digest = sha256Bytes(bytes)
		val pages = model.atlas.pages.map { it.image }
		val reused = previous?.shared?.takeIf { it.digest.contentEquals(digest) && it.retain() }
		if (reused != null) {
			return Loaded(target, reused, reuseUnchangedPages(previous.pages, pages), presentation)
		}
		val nativeModel = runtime.loadModel(bytes)
		try {
			nativeModel.createRig().use { rig ->
				// Fitting is cached on the shared native model, including for future views and mode switches.
				rig.setAdvanced(rig.advancedAvailable)
			}
			val shared = SharedModel(sharedIdSeq.incrementAndGet(), nativeModel, digest)
			return Loaded(target, shared, reuseUnchangedPages(previous?.pages, pages), presentation)
		} catch (failure: Throwable) {
			nativeModel.close()
			throw failure
		}
	}

	private fun compileCubism(
		runtime: P2lRuntime,
		model: RigPreviewModel,
		target: Long,
		presentation: io.github.psd2live.util.PresentationToken?,
		previous: Loaded?,
	): Loaded {
		CubismSdkInstaller.ensureActivated(runtime)
		val bundle = model.runtimeBundle
		val fingerprint = CubismBundleFingerprint.of(bundle, previous?.cubismFingerprint)
		val textureSet = fingerprint.texturePaths.toSet()
		val zipBytes = encodeCubismStoredZipBundle(bundle, stubTextures = textureSet)
		val digest = sha256Bytes(zipBytes)

		val assetsByPath = bundle.assets.associateBy { it.path }
		val pages = resolveCubismPreviewPages(
			texturePaths = fingerprint.texturePaths,
			assetsByPath = assetsByPath,
			atlasPages = model.atlas.pages,
			fingerprint = fingerprint,
			previousFingerprint = previous?.cubismFingerprint,
			previousPages = previous?.pages,
		)

		val reused = previous?.shared?.takeIf { it.digest.contentEquals(digest) && it.retain() }
		if (reused != null) {
			return Loaded(target, reused, pages, presentation, cubismFingerprint = fingerprint)
		}

		val parameterIds = model.rig.puppet.parameters.map { it.id }
		val written = runCatching { cubismWrittenParameterIds(bundle, parameterIds) }.getOrDefault(emptyMap())
		val writtenDrawables = runCatching { cubismWrittenDrawableIds(bundle, model.rig.puppet.drawables) }.getOrDefault(emptyMap())
		val canonicalByWritten = buildMap<String, ParameterId>(parameterIds.size * 2) {
			for (id in parameterIds) put(id.raw, id)
			for ((canonical, short) in written) put(short, canonical)
		}
		val manifestText = assetsByPath[bundle.manifestPath]?.bytes?.decodeToString().orEmpty()
		val slots = cubismMotionSlots(manifestText)

		val nativeModel = runtime.loadModel(zipBytes)
		val shared = SharedModel(
			id = sharedIdSeq.incrementAndGet(),
			model = nativeModel,
			digest = digest,
			writtenParameterIds = written,
			canonicalByWritten = canonicalByWritten,
			writtenDrawableIds = writtenDrawables,
			motionSlots = slots,
		)
		return Loaded(target, shared, pages, presentation, cubismFingerprint = fingerprint)
	}

	fun render(request: PreviewRenderRequest) {
		if (closed || request.width <= 0 || request.height <= 0) return
		val gpu = request.gpu ?: return postStatus("The preview needs a window drawn with OpenGL")
		synchronized(lock) {
			if (closed) return
			lastRequests[request.viewId] = request
			latestRender.put(request.viewId, request)
		}
		scheduleRender(gpu)
	}

	private fun scheduleRender(gpu: PreviewWindowGpu) {
		val wake = renderScheduled.getOrPut(gpu) { CanvasRenderWake() }
		if (closed || loaded == null || !wake.request()) return
		postRender(gpu, wake)
	}

	private fun postRender(gpu: PreviewWindowGpu, wake: CanvasRenderWake) {
		gpu.post { resources ->
			wake.begin()
			try { drainRenders(gpu, resources) }
			finally { if (wake.finish() && !closed) postRender(gpu, wake) }
		}
	}

	private fun drainRenders(gpu: PreviewWindowGpu, resources: PreviewGpuResources) {
		val current = loaded ?: return
		val others = ArrayList<PreviewRenderRequest>()
		val rendered = HashSet<String>()
		while (!closed) {
			val request = latestRender.poll() ?: break
			if (request.gpu !== gpu) { others += request; continue }
			renderFrame(current, resources, gpu, request)
			rendered += request.viewId
		}
		others.forEach { latestRender.putIfAbsent(it.viewId, it) }
		// A new rig redraws this window's views that asked for nothing since.
		val stale = synchronized(lock) {
			lastRequests.values.filter {
				it.gpu === gpu && it.viewId !in rendered &&
					(views[it.viewId]?.generation != current.generation || views[it.viewId]?.gpu !== gpu)
			}
		}
		stale.forEach { renderFrame(current, resources, gpu, it) }
		others.mapNotNull { it.gpu }.toSet().forEach(::scheduleRender)
	}

	private fun renderFrame(current: Loaded, resources: PreviewGpuResources, gpu: PreviewWindowGpu, request: PreviewRenderRequest) {
		var displaced: View? = null
		var rebindToCurrent = false
		val view = synchronized(lock) {
			if (closed || loaded !== current || lastRequests[request.viewId]?.gpu !== gpu) return
			var view = views[request.viewId]
			if (view != null && view.owner.shared === current.shared && view.gpu === gpu) {
				if (view.generation != current.generation) rebindToCurrent = true
			} else {
				if (!current.retain()) return
				displaced = view
				val created = try {
					current.shared.model.createRig()
				} catch (failure: Throwable) {
					current.release()
					throw failure
				}
				val idleIndex = if (backend == PreviewBackend.CUBISM) {
					val idx = created.groupClip("Idle", 0)
					if (idx >= 0) created.playLayer(0, idx, 1)
					created.stabilizePhysics()
					idx
				} else {
					created.behaviors(0)
					-1
				}
				view = View(created, current, gpu, current.generation, idleIndex)
				views[request.viewId] = view
			}
			checkNotNull(view)
		}
		displaced?.closeNative()
		try {
			synchronized(view.native) {
				if (view.nativeClosed) return
				if (rebindToCurrent && view.generation != current.generation) {
					if (!view.rebindOwner(current)) return
				}
				draw(view, current, resources, request)
			}
		} catch (failure: Throwable) {
			if (failure is VirtualMachineError) throw failure
			postStatus(failure.message ?: failure.javaClass.simpleName)
		}
	}

	private fun draw(view: View, current: Loaded, resources: PreviewGpuResources, request: PreviewRenderRequest) {
		val context = resources.service(serviceKey) {
			try {
				ContextRenderer(PreviewRenderHost.p2lrtRendererFactory())
			} catch (failure: Throwable) {
				if (failure is VirtualMachineError) throw failure
				ContextRenderer(null, failure.message ?: failure.javaClass.simpleName)
			}
		}
		val glRenderer = context.renderer
		if (glRenderer == null) {
			if (!context.reportedInitFailure) {
				context.reportedInitFailure = true
				postStatus(context.initFailure ?: "P2LRT OpenGL renderer unavailable")
			}
			return
		}
		if (context.sharedId != current.shared.id || context.pages !== current.pages) {
			if (context.failedSharedId == current.shared.id && context.pages === current.pages) return
			context.failedSharedId = current.shared.id
			glRenderer.setRig(view.rig, current.pages)
			context.sharedId = current.shared.id
			context.pages = current.pages
			context.failedSharedId = -1L
		}

		val rig = view.rig
		val visibilityChanged = syncHiddenMeshes(view, current.shared, rig, request.hiddenDrawableIds)
		val drawOrderChanged = syncDrawOrderOverrides(view, current.shared, rig, request.drawableDrawOrders)
		if (visibilityChanged || drawOrderChanged) {
			view.lastInputValid = false
			view.lastPoseOverrides = null
		}
		val parameters: Map<ParameterId, Float>
		val activeAdvanced: Boolean
		val interactiveSnapshot: PreviewInteractiveSnapshot?
		if (backend == PreviewBackend.CUBISM) {
			parameters = evaluateCubismRig(view, current.shared, rig, request)
			activeAdvanced = false
			interactiveSnapshot = null
		} else {
			val (pose, features, snapshot) = evaluateP2lrtRig(view, current, rig, request)
			parameters = pose
			activeAdvanced = features != 0
			interactiveSnapshot = snapshot
		}

		// Cubism's camera (the canvas height fits the shorter side times scale, offsets in clip units) in view pixels.
		val (canvasWidth, canvasHeight) = rig.canvas
		val pixelsPerCanvas = request.scale * minOf(request.width, request.height) / canvasHeight.coerceAtLeast(1f)
		val centerX = request.width * 0.5f * (1f + request.offsetX)
		val centerY = request.height * 0.5f * (1f - request.offsetY)
		val presentation = current.presentation?.frame(
			request.viewId,
			if (io.github.psd2live.util.PresentationMeasurements.onCompleted != null) {
				io.github.psd2live.util.PresentationCamera(request.width, request.height, request.scale, request.offsetX, request.offsetY)
			} else null,
		)
		if (!resources.render(
				request.viewId,
				request.width,
				request.height,
				bottomUp = false,
				useCanvasAntialiasing = true,
				presentation = presentation,
			) { framebuffer, s, samples ->
				glRenderer.draw(
					rig,
					framebuffer,
					request.width * s,
					request.height * s,
					pixelsPerCanvas * s,
					(centerX - canvasWidth * 0.5f * pixelsPerCanvas) * s,
					(centerY - canvasHeight * 0.5f * pixelsPerCanvas) * s,
					samples,
					view.evalStamp,
				)
			}
		) return

		postFrame(
			PreviewFrame(
				width = request.width,
				height = request.height,
				parameters = parameters,
				animationEnabled = request.animationEnabled,
				viewId = request.viewId,
				cameraScale = request.scale,
				cameraOffsetX = request.offsetX,
				cameraOffsetY = request.offsetY,
				backend = backend,
				advanced = activeAdvanced,
				advancedAvailable = if (backend == PreviewBackend.P2LRT) rig.advancedAvailable else 0,
				presentation = presentation,
				interactiveSnapshot = interactiveSnapshot,
			),
			view.gpu,
			current.generation,
		)
	}

	private fun syncHiddenMeshes(
		view: View,
		shared: SharedModel,
		rig: P2lRuntime.Rig,
		hiddenDrawableIds: Set<String>,
	): Boolean {
		if (hiddenDrawableIds === view.lastHiddenDrawableIds ||
			(hiddenDrawableIds.isEmpty() && view.lastHiddenDrawableIds.isEmpty()) ||
			hiddenDrawableIds == view.lastHiddenDrawableIds
		) {
			return false
		}
		for (idx in view.lastHiddenMeshIndices) {
			rig.setMeshOpacity(idx, 1f)
		}
		if (hiddenDrawableIds.isEmpty()) {
			view.lastHiddenDrawableIds = emptySet()
			view.lastHiddenMeshIndices = IntArray(0)
			return true
		}
		val indexById = view.meshIndex ?: rig.meshIds.withIndex().associate { it.value to it.index }.also { view.meshIndex = it }
		val nextIndices = IntArray(hiddenDrawableIds.size)
		var count = 0
		for (rawId in hiddenDrawableIds) {
			val writtenId = shared.writtenDrawableIds[rawId] ?: rawId
			val idx = indexById[writtenId] ?: indexById[rawId] ?: continue
			if (rig.setMeshOpacity(idx, 0f)) {
				nextIndices[count++] = idx
			}
		}
		view.lastHiddenDrawableIds = if (hiddenDrawableIds.size <= 16) HashSet(hiddenDrawableIds) else hiddenDrawableIds.toSet()
		view.lastHiddenMeshIndices = if (count == nextIndices.size) nextIndices else nextIndices.copyOf(count)
		return true
	}

	private fun syncDrawOrderOverrides(
		view: View,
		shared: SharedModel,
		rig: P2lRuntime.Rig,
		drawableDrawOrders: Map<String, Float>,
	): Boolean {
		if (drawableDrawOrders === view.lastDrawOrderOverrides ||
			(drawableDrawOrders.isEmpty() && view.lastDrawOrderOverrides.isEmpty()) ||
			drawableDrawOrders == view.lastDrawOrderOverrides
		) {
			return false
		}
		for (idx in view.lastDrawOrderMeshIndices) {
			rig.setMeshDrawOrder(idx, Float.NaN)
		}
		if (drawableDrawOrders.isEmpty()) {
			view.lastDrawOrderOverrides = emptyMap()
			view.lastDrawOrderMeshIndices = IntArray(0)
			return true
		}
		val indexById = view.meshIndex ?: rig.meshIds.withIndex().associate { it.value to it.index }.also { view.meshIndex = it }
		val nextIndices = IntArray(drawableDrawOrders.size)
		var count = 0
		for ((rawId, order) in drawableDrawOrders) {
			if (!order.isFinite()) continue
			val writtenId = shared.writtenDrawableIds[rawId] ?: rawId
			val idx = indexById[writtenId] ?: indexById[rawId] ?: continue
			if (rig.setMeshDrawOrder(idx, order)) {
				nextIndices[count++] = idx
			}
		}
		view.lastDrawOrderOverrides = if (drawableDrawOrders.size <= 16) HashMap(drawableDrawOrders) else LinkedHashMap(drawableDrawOrders)
		view.lastDrawOrderMeshIndices = if (count == nextIndices.size) nextIndices else nextIndices.copyOf(count)
		return true
	}

	private fun applyOverridesIntoArray(
		view: View,
		overrides: Map<ParameterId, Float>,
		index: Map<String, Int>,
		values: FloatArray,
	) {
		if (overrides is io.github.psd2live.rig.model.ParameterFloatMap) {
			val keys = overrides.keyArray
			val vals = overrides.valuesArray
			val slots = if (view.lastOverrideKeyArray === keys) {
				view.lastOverrideSlots
			} else {
				IntArray(keys.size) { i -> index[keys[i].raw] ?: -1 }.also {
					view.lastOverrideKeyArray = keys
					view.lastOverrideSlots = it
				}
			}
			for (i in slots.indices) {
				val slot = slots[i]
				if (slot >= 0) values[slot] = vals[i]
			}
			return
		}
		for ((id, value) in overrides) index[id.raw]?.let { values[it] = value }
	}

	private fun evaluateP2lrtRig(
		view: View,
		current: Loaded,
		rig: P2lRuntime.Rig,
		request: PreviewRenderRequest,
	): Triple<Map<ParameterId, Float>, Int, PreviewInteractiveSnapshot?> {
		val features = when {
			!request.advanced && !request.interactive -> 0
			request.physics -> rig.advancedAvailable
			else -> rig.advancedAvailable and (SIM or COLLISION).inv()
		}
		if (view.advanced != features) {
			rig.setAdvanced(features)
			view.advanced = features
			view.lastFrameNanos = 0L
		}
		val idObjects = view.parameterIdObjects
			?: Array(rig.parameterIds.size) { i -> ParameterId(rig.parameterIds[i]) }.also { view.parameterIdObjects = it }

		if (request.interactive) {
			val elapsed = if (view.lastFrameNanos == 0L) 1f / 60f else ((request.frameTimeNanos - view.lastFrameNanos) / 1e9f).coerceIn(0.001f, 0.1f)
			view.lastFrameNanos = request.frameTimeNanos
			view.interactive.ensureAlphaTextures(rig, current.pages)
			val desiredBehaviors = (if (request.animationEnabled) P2lRuntime.BLINK or P2lRuntime.BREATH else 0) or
				(if (request.pointerTrackingEnabled) P2lRuntime.LOOK else 0)
			if (view.behaviorFlags != desiredBehaviors) {
				rig.behaviors(desiredBehaviors)
				view.behaviorFlags = desiredBehaviors
			}
			if (request.pointerTrackingEnabled) {
				rig.lookAt(request.pointerX, request.pointerY)
			} else {
				rig.lookAt(0f, 0f)
			}
			val defaults = rig.defaults
			val values = if (view.values.size != defaults.size) defaults.copyOf().also { view.values = it }
			else view.values.also { System.arraycopy(defaults, 0, it, 0, defaults.size) }
			val index = view.parameterIndex ?: rig.parameterIds.withIndex().associate { it.value to it.index }.also { view.parameterIndex = it }
			applyOverridesIntoArray(view, request.parameterOverrides, index, values)
			rig.values = values
			view.interactive.processCommands(rig, elapsed)
			var stages = P2lRuntime.STAGE_GRAPH or P2lRuntime.STAGE_EXPRESSIONS or P2lRuntime.STAGE_BEHAVIORS or P2lRuntime.STAGE_POSES or P2lRuntime.STAGE_CLIPS
			if (request.physics) {
				stages = stages or P2lRuntime.STAGE_PHYSICS or (if ((features and SIM) != 0) P2lRuntime.STAGE_SIM else 0)
			}
			rig.updateStages(elapsed, stages)
			view.evalStamp++
			val currentValues = if (view.currentValues.size != idObjects.size) FloatArray(idObjects.size).also { view.currentValues = it } else view.currentValues
			rig.copyCurrentInto(currentValues)
			val built = io.github.psd2live.rig.model.ParameterFloatMap(idObjects, currentValues.copyOf(), index)
			view.lastFeatures = features
			view.lastPoseOverrides = null
			view.lastInputValid = false
			view.lastCurrentValid = false
			view.lastOutputParameters = built
			val snapshot = view.interactive.captureSnapshot(rig)
			return Triple(built, features, snapshot)
		}

		if (view.behaviorFlags != 0) {
			rig.behaviors(0)
			view.behaviorFlags = 0
		}
		val defaults = rig.defaults
		val values = if (view.values.size != defaults.size) defaults.copyOf().also { view.values = it }
		else view.values.also { System.arraycopy(defaults, 0, it, 0, defaults.size) }
		val index = view.parameterIndex ?: rig.parameterIds.withIndex().associate { it.value to it.index }.also { view.parameterIndex = it }
		applyOverridesIntoArray(view, request.parameterOverrides, index, values)
		val sameInput = (features and SIM) == 0 &&
			view.evalStamp > 0L &&
			view.lastFeatures == features &&
			view.lastInputValid &&
			view.lastInputValues.size == values.size &&
			java.util.Arrays.equals(view.lastInputValues, values) &&
			view.lastOutputParameters != null
		if (sameInput) {
			return Triple(checkNotNull(view.lastOutputParameters), features, null)
		}
		rig.values = values
		if (features and SIM != 0) {
			val elapsed = if (view.lastFrameNanos == 0L) 0f else ((request.frameTimeNanos - view.lastFrameNanos) / 1e9f).coerceIn(0f, 0.1f)
			view.lastFrameNanos = request.frameTimeNanos
			rig.updateSimulation(elapsed)
		} else {
			rig.evaluate()
		}
		view.evalStamp++
		val currentValues = if (view.currentValues.size != idObjects.size) FloatArray(idObjects.size).also { view.currentValues = it } else view.currentValues
		rig.copyCurrentInto(currentValues)
		if (view.lastInputValues.size != values.size) view.lastInputValues = FloatArray(values.size)
		System.arraycopy(values, 0, view.lastInputValues, 0, values.size)
		view.lastInputValid = true
		view.lastFeatures = features
		val sameOutput = view.lastCurrentValid &&
			view.lastCurrentValues.size == currentValues.size &&
			java.util.Arrays.equals(view.lastCurrentValues, currentValues) &&
			view.lastOutputParameters != null
		val built = if (sameOutput) {
			checkNotNull(view.lastOutputParameters)
		} else {
			if (view.lastCurrentValues.size != currentValues.size) view.lastCurrentValues = FloatArray(currentValues.size)
			System.arraycopy(currentValues, 0, view.lastCurrentValues, 0, currentValues.size)
			view.lastCurrentValid = true
			val map = io.github.psd2live.rig.model.ParameterFloatMap(idObjects, currentValues.copyOf(), index)
			view.lastOutputParameters = map
			map
		}
		return Triple(built, features, null)
	}

	private fun evaluateCubismRig(
		view: View,
		shared: SharedModel,
		rig: P2lRuntime.Rig,
		request: PreviewRenderRequest,
	): Map<ParameterId, Float> {
		val idObjects = view.parameterIdObjects ?: Array(rig.parameterIds.size) { i ->
			val raw = rig.parameterIds[i]
			shared.canonicalByWritten[raw] ?: ParameterId(raw)
		}.also { view.parameterIdObjects = it }
		val index = view.parameterIndex ?: rig.parameterIds.withIndex().associate { it.value to it.index }.also { view.parameterIndex = it }

		if (request.nativeClock) {
			val dt = when {
				!view.lastWasNativeClock || view.lastFrameNanos == 0L -> 0f
				request.frameTimeNanos > view.lastFrameNanos -> ((request.frameTimeNanos - view.lastFrameNanos) / 1e9f).coerceIn(0f, 0.1f)
				else -> request.deltaTime.coerceIn(0f, 0.1f)
			}
			view.lastWasNativeClock = true
			view.lastFrameNanos = request.frameTimeNanos

			val desiredBehaviors = P2lRuntime.BLINK or P2lRuntime.BREATH or P2lRuntime.LOOK
			if (view.behaviorFlags != desiredBehaviors) {
				rig.behaviors(desiredBehaviors)
				view.behaviorFlags = desiredBehaviors
			}
			if (request.pointerTrackingEnabled) {
				rig.lookAt(request.pointerX, request.pointerY)
			} else {
				rig.lookAt(0f, 0f)
			}
			rig.clearParameterOverrides()
			for ((id, value) in request.parameterOverrides) {
				val key = shared.writtenParameterIds[id] ?: id.raw
				index[key]?.let { paramIdx -> rig.setParameterOverride(paramIdx, value, 1f) }
			}
			if (rig.clipFinished && view.idleClipIndex >= 0) {
				rig.playLayer(0, view.idleClipIndex, 1)
			}
			val stages = if (request.physics) P2lRuntime.STAGE_ALL else (P2lRuntime.STAGE_ALL and P2lRuntime.STAGE_PHYSICS.inv())
			rig.updateStages(dt, stages)
			view.evalStamp++
			view.lastNativeClock = true
			view.lastPoseOverrides = null
		} else {
			view.lastWasNativeClock = false
			view.lastFrameNanos = request.frameTimeNanos
			val reuseStaticPose = view.evalStamp > 0L &&
				!view.lastNativeClock &&
				view.lastPointerX == request.pointerX &&
				view.lastPointerY == request.pointerY &&
				view.lastPointerTracking == request.pointerTrackingEnabled &&
				view.lastPoseOverrides == request.parameterOverrides &&
				view.lastOutputParameters != null
			if (reuseStaticPose) {
				return checkNotNull(view.lastOutputParameters)
			}
			rig.clearParameterOverrides()
			val defaults = rig.defaults
			val values = if (view.values.size != defaults.size) defaults.copyOf().also { view.values = it }
			else view.values.also { System.arraycopy(defaults, 0, it, 0, defaults.size) }
			val posed = if (request.pointerTrackingEnabled && request.parameterDefinitions.isNotEmpty()) {
				pointerPreviewPose(
					request.parameterOverrides,
					request.pointerX,
					request.pointerY,
					request.parameterDefinitions,
					tracking = true,
					locked = request.lockedParameters,
				)
			} else if (request.parameterDefinitions.isNotEmpty()) {
				boundedPreviewPose(request.parameterOverrides, request.parameterDefinitions)
			} else {
				request.parameterOverrides
			}
			for ((id, value) in posed) {
				val key = shared.writtenParameterIds[id] ?: id.raw
				index[key]?.let { values[it] = value }
			}
			rig.values = values
			rig.evaluate()
			view.evalStamp++
			view.lastNativeClock = false
			view.lastPointerX = request.pointerX
			view.lastPointerY = request.pointerY
			view.lastPointerTracking = request.pointerTrackingEnabled
			view.lastPoseOverrides = if (request.parameterOverrides.isEmpty()) emptyMap() else LinkedHashMap(request.parameterOverrides)
		}

		val currentValues = if (view.currentValues.size != idObjects.size) FloatArray(idObjects.size).also { view.currentValues = it } else view.currentValues
		rig.copyCurrentInto(currentValues)
		val defs = request.parameterDefinitions
		if (defs.isNotEmpty()) {
			if (view.lastCubismDefsRef !== defs || view.cubismHasRange.size != idObjects.size) {
				val byRaw = HashMap<String, io.github.psd2live.rig.model.Parameter>(defs.size * 2)
				for (i in defs.indices) byRaw[defs[i].id.raw] = defs[i]
				val mins = FloatArray(idObjects.size)
				val maxs = FloatArray(idObjects.size)
				val defaults = FloatArray(idObjects.size)
				val hasRange = BooleanArray(idObjects.size)
				for (i in idObjects.indices) {
					val p = byRaw[idObjects[i].raw]
					if (p != null) {
						mins[i] = p.min
						maxs[i] = p.max
						defaults[i] = p.default
						hasRange[i] = true
					}
				}
				view.cubismMins = mins
				view.cubismMaxs = maxs
				view.cubismDefaults = defaults
				view.cubismHasRange = hasRange
				view.lastCubismDefsRef = defs
			}
			val hasRange = view.cubismHasRange
			val mins = view.cubismMins
			val maxs = view.cubismMaxs
			val defaults = view.cubismDefaults
			for (i in currentValues.indices) {
				if (hasRange[i]) {
					val v = currentValues[i]
					currentValues[i] = if (v.isFinite()) v.coerceIn(mins[i], maxs[i]) else defaults[i]
				}
			}
		}
		val canonicalIndex = if (shared.canonicalByWritten.isEmpty()) index else {
			HashMap<String, Int>(idObjects.size * 2).also { m ->
				for (i in idObjects.indices) m[idObjects[i].raw] = i
			}
		}
		val output = io.github.psd2live.rig.model.ParameterFloatMap(idObjects, currentValues.copyOf(), canonicalIndex)
		view.lastOutputParameters = output
		return output
	}

	fun removeView(viewId: String) {
		latestRender.remove(viewId)
		latestDelivery.remove(viewId)
		var dropGpu: PreviewWindowGpu? = null
		val view = synchronized(lock) {
			lastRequests.remove(viewId)
			val removed = views.remove(viewId)
			if (removed != null && views.values.none { it.gpu === removed.gpu } && lastRequests.values.none { it.gpu === removed.gpu }) {
				dropGpu = removed.gpu
			}
			removed
		} ?: return
		dropGpu?.let(renderScheduled::remove)
		view.closeNative()
		view.gpu.post { resources -> resources.release(viewId) }
	}

	private fun postFrame(frame: PreviewFrame, gpu: PreviewWindowGpu, generation: Long) {
		// Pre-compositor synchronous delivery inside the window's active `drain()` turn on EDT:
		// updates LivePoseChannel BEFORE WindowCompositor paints the Parameters Panel in this exact same frame
		// (0-frame latency lockstep AND zero redundant second D3D12/OpenGL swapchain present).
		if (gpu.insideRenderTurn &&
			SwingUtilities.isEventDispatchThread() &&
			!closed &&
			generation == loaded?.generation &&
			latestDelivery.isEmpty() &&
			deliveryScheduled.compareAndSet(false, true)
		) {
			try {
				onFrame(frame)
			} finally {
				deliveryScheduled.set(false)
				if (!closed && !latestDelivery.isEmpty() && deliveryScheduled.compareAndSet(false, true)) {
					SwingUtilities.invokeLater(::deliver)
				}
			}
			return
		}
		latestDelivery.put(frame.viewId, Delivery(generation, frame))
		if (deliveryScheduled.compareAndSet(false, true)) SwingUtilities.invokeLater(::deliver)
	}

	private fun deliver() {
		try {
			val delivery = latestDelivery.poll()
			if (!closed && delivery != null && delivery.generation == loaded?.generation) onFrame(delivery.frame)
		} finally {
			deliveryScheduled.set(false)
			if (!closed && !latestDelivery.isEmpty() && deliveryScheduled.compareAndSet(false, true)) SwingUtilities.invokeLater(::deliver)
		}
	}

	private fun postStatus(status: String?, target: Long? = null) {
		if (!closed) SwingUtilities.invokeLater {
			if (!closed && (target == null || target == generation.get())) onStatus(status)
		}
	}

	override fun close() {
		if (closed) return
		closed = true
		generation.incrementAndGet()
		latestRender.clear()
		latestDelivery.clear()
		pendingModel.set(null)
		compiler.shutdownNow()
		var oldLoaded: Loaded? = null
		val byGpu = synchronized(lock) {
			lastRequests.clear()
			oldLoaded = loaded
			loaded = null
			views.entries.groupBy({ it.value.gpu }, { it.key to it.value }).also { views.clear() }
		}
		renderScheduled.clear()
		for ((gpu, entries) in byGpu) {
			entries.forEach { (_, view) -> view.closeNative() }
			gpu.post { resources ->
				entries.forEach { (viewId, _) -> resources.release(viewId) }
				resources.closeService(serviceKey)
			}
		}
		oldLoaded?.release()
	}

	companion object {
		/** `P2L_SIM` and `P2L_COLLISION`: the advanced features the physics switch turns on and off. */
		private const val SIM = 4
		private const val COLLISION = 8

		/** Whether the runtime library can be found; the p2lrt preview needs it. */
		val runtimeAvailable: Boolean by lazy { P2lRuntime.locate() != null }

		/** Whether `p2l_runtime` was built with the clean-room Cubism host layer enabled. */
		val cubismHostAvailable: Boolean by lazy { runCatching { P2lRuntime.load()?.cubismHostEnabled == true }.getOrDefault(false) }

		private fun sha256Bytes(bytes: ByteArray): ByteArray =
			MessageDigest.getInstance("SHA-256").digest(bytes)

		private fun reuseUnchangedPages(previous: List<BufferedImage>?, next: List<BufferedImage>): List<BufferedImage> {
			if (previous != null && previous.size == next.size && previous.indices.all { previous[it] === next[it] }) {
				return previous
			}
			return next
		}

		fun resolveCubismPreviewPages(
			texturePaths: List<String>,
			assetsByPath: Map<String, CubismRuntimeAsset>,
			atlasPages: List<AtlasPage>,
			fingerprint: CubismBundleFingerprint,
			previousFingerprint: CubismBundleFingerprint?,
			previousPages: List<BufferedImage>?,
		): List<BufferedImage> {
			if (texturePaths.isEmpty()) {
				return reuseUnchangedPages(previousPages, atlasPages.map { it.image })
			}
			val resolved = texturePaths.mapIndexed { pageIndex, path ->
				if (previousFingerprint != null && previousPages != null && pageIndex < previousPages.size &&
					previousFingerprint.textureHash(pageIndex) == fingerprint.textureHash(pageIndex)
				) {
					previousPages[pageIndex]
				} else {
					val pngBytes = assetsByPath[path]?.bytes
					val atlasPage = atlasPages.getOrNull(pageIndex)
					val matchedAtlas = pngBytes?.let { bytes ->
						atlasPage?.takeIf { it.matchesEncodedPng(bytes) }
							?: atlasPages.firstOrNull { it.matchesEncodedPng(bytes) }
					}
					if (matchedAtlas != null) {
						matchedAtlas.image
					} else {
						val decoded = pngBytes?.let(::decodePreviewPageImage)
							?.takeIf { it.width > 1 || it.height > 1 || atlasPage == null }
						decoded ?: atlasPage?.image
							?: BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB)
					}
				}
			}
			return reuseUnchangedPages(previousPages, resolved)
		}

		private fun decodePreviewPageImage(bytes: ByteArray): BufferedImage? =
			runCatching {
				val raster = io.github.psd2live.codec.image.PngCodec.read(bytes)
				PreviewRenderer.rasterImage(raster.width, raster.height, raster.rgba)
			}.getOrNull() ?: runCatching {
				ImageIO.read(ByteArrayInputStream(bytes))
			}.getOrNull()

		/**
		 * Samples a Cubism runtime bundle's motion directly in memory through `p2lrt`'s Cubism Host Layer,
		 * without requiring an OpenGL context, render thread, or temporary filesystem directory.
		 */
		fun sampleCubismMotion(
			bundle: CubismRuntimeBundle,
			parameters: List<ParameterId>,
			group: String,
			frames: Int,
			fps: Int,
			progress: (Float) -> Unit = {},
			cancelled: () -> Boolean = { false },
		): List<Map<ParameterId, Float>> {
			require(frames in 1..1201 && fps in 15..120) { "Invalid motion sample range: frames=$frames, fps=$fps" }
			fun checkpoint() {
				if (cancelled()) throw CancellationException("Motion sampling cancelled")
			}
			checkpoint()
			progress(0f)
			val rt = P2lRuntime.load() ?: error("The PSD2Live native runtime (p2l_runtime) is not available")
			CubismSdkInstaller.ensureActivated(rt)
			checkpoint()

			val manifestText = bundle.assets.firstOrNull { it.path == bundle.manifestPath }?.bytes?.decodeToString().orEmpty()
			val stubTextures = cubismManifestTexturePaths(bundle.manifestPath, manifestText).toSet()
			val zipBytes = encodeCubismStoredZipBundle(bundle, stubTextures = stubTextures)
			val written = runCatching { cubismWrittenParameterIds(bundle, parameters) }.getOrDefault(emptyMap())

			return rt.load(zipBytes).use { rig ->
				checkpoint()
				val clipIndex = rig.groupClip(group, 0)
				require(clipIndex >= 0 && rig.playLayer(0, clipIndex, 3)) { "Observation motion could not start" }
				val nativeIndex = rig.parameterIds.withIndex().associate { it.value to it.index }
				val mapped = parameters.map { id ->
					val key = written[id] ?: id.raw
					id to (nativeIndex[key] ?: -1)
				}
				val defaults = rig.defaults
				val currentBuf = FloatArray(rig.parameterIds.size)
				val samples = ArrayList<Map<ParameterId, Float>>(frames)
				val dt = 1f / fps.toFloat()
				repeat(frames) { frame ->
					checkpoint()
					rig.update(if (frame == 0) 0f else dt)
					rig.copyCurrentInto(currentBuf)
					val pose = LinkedHashMap<ParameterId, Float>(parameters.size * 2)
					for ((id, idx) in mapped) {
						pose[id] = if (idx in currentBuf.indices) currentBuf[idx]
						else if (idx in defaults.indices) defaults[idx]
						else 0f
					}
					samples += pose
					progress((frame + 1).toFloat() / frames)
				}
				checkpoint()
				samples
			}
		}
	}
}
