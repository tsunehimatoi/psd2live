/** Facade coordinating native `p2lrt`, clean-room Cubism Host, and legacy Cubism SDK preview sessions. */
package io.github.psd2live.core

import io.github.psd2live.rig.model.ParameterId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The preview's two runtimes behind one unified foundation:
 * - [PreviewBackend.P2LRT]: PSD2Live's native `.p2lrt` runtime (default).
 * - [PreviewBackend.CUBISM]: Exported `.moc3` + `.model3.json` comparison preview running through `p2lrt`'s
 *   clean-room Cubism Host Layer against a user-installed `Live2DCubismCore` (or via an injected [cubismFactory]
 *   in legacy bridge unit tests).
 *
 * When Cubism cannot start (e.g. the user has not installed the official Cubism SDK yet), `p2lrt` takes over
 * automatically so the preview always draws on the GPU.
 */
class PreviewSessions(
	private val onFrame: (PreviewFrame) -> Unit,
	private val onStatus: (String?) -> Unit,
	private val onBackend: (PreviewBackend) -> Unit = {},
	private val cubismFactory: (((PreviewFrame) -> Unit, (String?) -> Unit) -> CubismSdkPreviewSession)? = null,
	private val p2lrtAvailable: () -> Boolean = { P2lrtPreviewSession.runtimeAvailable },
) : AutoCloseable {

	private var legacyCubism: CubismSdkPreviewSession? =
		if (cubismFactory != null) createLegacyCubismSession() else null

	/** Kept for legacy bridge tests that inject [cubismFactory] and access [cubism] directly. */
	val cubism: CubismSdkPreviewSession
		get() = legacyCubism ?: createLegacyCubismSession().also { legacyCubism = it }

	private fun createLegacyCubismSession(): CubismSdkPreviewSession {
		val factory = cubismFactory ?: { frames, status -> CubismSdkPreviewSession(frames, status) }
		return factory({ if (active == PreviewBackend.CUBISM) onFrame(it) }, ::cubismStatus)
	}

	suspend fun closeBeforeWindowDisposal() {
		legacyCubism?.closeBeforeWindowDisposal()
	}

	/** The window must release any legacy context-bound session before handing the main GPU to the replacement. */
	fun reopenCubismAfterWindowReplacement() {
		if (cubismFactory != null) {
			legacyCubism = createLegacyCubismSession()
		}
		// The next live view provides the latest model. The last loaded one may belong to another project.
		model = null
		presentation = null
		select(requested)
	}

	private var cubismHostSession: P2lrtPreviewSession? = null
	private val cubismHost: P2lrtPreviewSession
		get() = cubismHostSession ?: P2lrtPreviewSession(
			onFrame = { if (active == PreviewBackend.CUBISM) onFrame(it) },
			onStatus = ::cubismStatus,
			backend = PreviewBackend.CUBISM,
		).also { session ->
			cubismHostSession = session
			model?.let { session.load(it, presentation) }
		}

	private var p2lrtSession: P2lrtPreviewSession? = null
	/** The p2lrt session, loaded with the current model the first time anything draws with it. */
	private val p2lrt: P2lrtPreviewSession
		get() = p2lrtSession ?: P2lrtPreviewSession(
			onFrame = { if (active == PreviewBackend.P2LRT || it.viewId in p2lrtViews) onFrame(it) },
			onStatus = ::p2lrtStatus,
			backend = PreviewBackend.P2LRT,
		).also { session ->
			p2lrtSession = session
			model?.let { session.load(it, presentation) }
		}

	/** Views legacy Cubism cannot draw (another window's context) that p2lrt draws instead. */
	private val p2lrtViews = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

	private val initialBackend: PreviewBackend =
		if (cubismFactory != null) PreviewBackend.CUBISM else PreviewBackend.P2LRT

	/** The runtime the user picked. */
	@Volatile var requested: PreviewBackend = initialBackend
		private set

	/** The runtime that draws: [requested], or p2lrt after Cubism failed to start. */
	@Volatile var active: PreviewBackend = initialBackend
		private set

	/** Why Cubism gave way to p2lrt, while it does. */
	@Volatile var cubismFailure: String? = null
		private set

	private var model: RigPreviewModel? = null
	private var presentation: io.github.psd2live.util.PresentationToken? = null

	/** How the active runtime's frames reach the window, for the log. */
	val renderPath: String?
		get() = when {
			active == PreviewBackend.CUBISM && cubismFactory != null -> legacyCubism?.renderPath
			active == PreviewBackend.CUBISM -> cubismHostSession?.renderPath
			else -> p2lrtSession?.renderPath
		}

	/**
	 * Whether the active native preview runtime can apply per-drawable hiding directly inside the GPU rig
	 * (`p2l_set_mesh_opacity`, ABI 1.10+) without falling back off the composited preview hole.
	 */
	val supportsDrawableHiding: Boolean
		get() = !(active == PreviewBackend.CUBISM && cubismFactory != null) &&
			io.github.psd2live.format.eval.P2lRuntime.load()?.meshOpacitySupported == true

	/**
	 * Whether the active native preview runtime can apply per-drawable draw-order overrides directly inside the GPU rig
	 * (`p2l_set_mesh_draw_order`, ABI 1.10+) without falling back off the composited preview hole.
	 */
	val supportsDrawableOrderOverride: Boolean
		get() = !(active == PreviewBackend.CUBISM && cubismFactory != null) &&
			io.github.psd2live.format.eval.P2lRuntime.load()?.meshDrawOrderSupported == true

	/** Switches to [backend]; the next [load] or the model already loaded plays on it. */
	fun select(backend: PreviewBackend) {
		requested = backend
		cubismFailure = null
		val target = when {
			backend == PreviewBackend.P2LRT && !p2lrtAvailable() -> PreviewBackend.CUBISM
			backend == PreviewBackend.CUBISM && cubismFactory == null && !CubismSdkInstaller.currentStatus.installed && p2lrtAvailable() -> {
				cubismFailure = "Live2D Cubism SDK is not installed"
				PreviewBackend.P2LRT
			}
			else -> backend
		}
		if (active == target) {
			if (cubismFailure != null) onBackend(target)
			return
		}
		activate(target)
	}

	/** Starts a named Cubism motion when [PreviewBackend.CUBISM] is active. */
	fun startMotion(name: String, priority: Int = 3, viewId: String = "") {
		if (active != PreviewBackend.CUBISM) return
		if (cubismFactory != null) {
			legacyCubism?.startMotion(name, priority, viewId)
		} else {
			cubismHostSession?.startMotion(name, priority, viewId)
		}
	}

	/** Sends an interactive sandbox command to `p2lrt` for [viewId]. */
	fun sendInteractive(command: PreviewInteractiveCommand, viewId: String = "") {
		p2lrtSession?.sendInteractive(command, viewId)
	}

	private fun activate(backend: PreviewBackend) {
		if (active == backend) return
		active = backend
		onBackend(backend)
		model?.let(::loadActive)
	}

	fun load(model: RigPreviewModel, presentation: io.github.psd2live.util.PresentationToken? = null) {
		this.presentation = presentation
		this.model = model
		// Both runtimes draw in the window's Skia OpenGL context; without one the canvas paints in software.
		PreviewRenderHost.gpuUnavailableReason()?.let { reason ->
			onStatus("The preview needs the window drawn with OpenGL: $reason")
			return
		}
		loadActive(model)
	}

	private fun loadActive(model: RigPreviewModel) {
		when (active) {
			PreviewBackend.CUBISM -> {
				if (cubismFactory != null) {
					cubism.load(
						model.runtimeBundle,
						model.rig.puppet.parameters.map { it.id },
						presentation,
						atlasPages = model.atlas.pages.map { it.image },
					)
					if (p2lrtViews.isNotEmpty()) p2lrt.load(model, presentation)
				} else {
					cubismHost.load(model, presentation)
				}
			}
			PreviewBackend.P2LRT -> p2lrt.load(model, presentation)
		}
	}

	/**
	 * Asks [request]'s view for a frame. Unified `p2lrt` Cubism Host renders in any window's Core OpenGL context
	 * (including floating dock windows); only the legacy test bridge is restricted to the primary window.
	 */
	fun render(request: PreviewRenderRequest) {
		if (active == PreviewBackend.CUBISM && cubismFactory == null) {
			p2lrtViews.remove(request.viewId)
			cubismHost.render(request)
			return
		}
		val cubismHere = PreviewRenderHost.isPrimaryWindowGpu(request.gpu)
		when {
			active == PreviewBackend.CUBISM && cubismHere -> { p2lrtViews.remove(request.viewId); cubism.render(request) }
			active == PreviewBackend.CUBISM && p2lrtAvailable() -> { p2lrtViews += request.viewId; p2lrt.render(request) }
			active == PreviewBackend.CUBISM -> cubism.render(request)
			else -> p2lrt.render(request)
		}
	}

	fun removeView(viewId: String) {
		p2lrtViews.remove(viewId)
		legacyCubism?.removeView(viewId)
		cubismHostSession?.removeView(viewId)
		p2lrtSession?.removeView(viewId)
	}

	/** Cubism's own motion evaluation, sampled directly in memory through `p2lrt`'s Cubism Host Layer. */
	suspend fun sampleMotionAwait(
		bundle: CubismRuntimeBundle,
		parameters: List<ParameterId>,
		group: String,
		frames: Int,
		fps: Int,
		progress: (Float) -> Unit,
		cancelled: () -> Boolean,
	): List<Map<ParameterId, Float>> {
		if (cubismFactory != null) {
			return cubism.sampleMotionAwait(bundle, parameters, group, frames, fps, progress, cancelled)
		}
		return withContext(Dispatchers.Default) {
			P2lrtPreviewSession.sampleCubismMotion(bundle, parameters, group, frames, fps, progress, cancelled)
		}
	}

	private fun cubismStatus(status: String?) {
		if (active != PreviewBackend.CUBISM) return
		// Initialization can succeed before model creation or drawing reveals a missing SDK or incompatible context/driver.
		if (status != null && status != "ready" && p2lrtAvailable()) {
			cubismFailure = status
			activate(PreviewBackend.P2LRT)
			return
		}
		onStatus(status)
	}

	private fun p2lrtStatus(status: String?) {
		if (active == PreviewBackend.P2LRT || p2lrtViews.isNotEmpty()) onStatus(status)
	}

	override fun close() {
		legacyCubism?.close()
		cubismHostSession?.close()
		p2lrtSession?.close()
	}
}
