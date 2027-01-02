/** Unified multi-platform GPU renderer host, window GPU lifecycle, multisampled target, and adaptive vsync pacer. */
package io.github.psd2live.render

import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.util.UiThreadDispatch
import io.github.psd2live.util.closeQuietly
import io.github.psd2live.util.runBestEffort
import io.github.psd2live.util.runQuietly
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.jetbrains.skia.DirectContext
import org.jetbrains.skiko.SkiaLayer
import org.jetbrains.skiko.SkikoRenderDelegate
import org.lwjgl.opengl.GL
import org.lwjgl.opengl.GL11
import java.awt.Container
import java.awt.Window
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.resume

/** Whether the probed OpenGL context satisfies PSD2Live's `#version 330 core` / sampler / instancing renderers. */
internal fun supportsGpuCanvasCapabilities(openGl33: Boolean): Boolean = openGl33

/**
 * The application's unified multi-platform GPU renderer lives in Skia's own window device & queue:
 * - Windows (`amd64` & `arm64`): Direct3D 12 (`Direct3DRenderer` + `p2l_gpu` D3D12), or OpenGL 3.3 (`WindowsOpenGLRenderer`) on `amd64`.
 * - macOS (`arm64` & `x86_64`): Metal (`MetalRenderer` + `p2l_gpu` Metal).
 * - Linux (`x86_64` & `aarch64`): OpenGL 3.3 (`LinuxOpenGLRenderer`).
 *
 * Every canvas (editing, preview, texture atlas) draws on the thread that renders the window into textures Skia
 * samples in the same frame ([GpuTarget]), with no second GPU device, no cross-API bridge, and no CPU pixel readback.
 */
object SkiaGpu {
	sealed interface Status {
		data object Starting : Status
		data class Ready(val description: String) : Status
		data class Unavailable(val reason: String) : Status
	}

	private val _status = MutableStateFlow<Status>(Status.Starting)
	/** Whether the main window renders on a supported GPU backend (Direct3D 12, Metal, or OpenGL 3.3+). */
	val status: StateFlow<Status> = _status.asStateFlow()

	private val windows = WeakHashMap<Window, WindowGpu?>()
	private val disposedWindows = WeakHashMap<Window, Boolean>()
	private val windowBackdrops = WeakHashMap<Window, Int>()
	@Volatile private var activeGpus: Array<WindowGpu> = emptyArray()
	private val observedLayers = WeakHashMap<SkiaLayer, Boolean>()
	private val layoutSyncedLayers = WeakHashMap<SkiaLayer, Boolean>()
	private val observedWindows = WeakHashMap<Window, Boolean>()
	private var primaryWindow = WeakReference<Window>(null)
	@Volatile private var externalPrimary: WindowGpu? = null
	private val _contextChanges = MutableStateFlow(0L)
	/** Invalidates per-window lookups when Skiko replaces a renderer, including floating windows. */
	val contextChanges: StateFlow<Long> = _contextChanges.asStateFlow()

	private val _primary = MutableStateFlow<WindowGpu?>(null)
	/** The main window's GPU; runtimes whose state lives in one context (Cubism) draw there. */
	val primaryFlow: StateFlow<WindowGpu?> = _primary.asStateFlow()
	val primary: WindowGpu? get() = _primary.value

	/**
	 * Applies default graphics startup settings before the first window is created unless the app already called
	 * [GraphicsSettings.applyAtStartup]. Kept under its historical name for callers/tools.
	 */
	fun requestOpenGl() {
		if (GraphicsSettings.startup == null) GraphicsSettings.applyAtStartup(GraphicsOptions())
	}

	internal fun refreshStatus(gpu: WindowGpu) {
		if (gpu === primary) {
			_status.value = if (gpu.gl33Supported) Status.Ready(gpu.description)
			else Status.Unavailable(gpu.unsupportedReason ?: "GPU canvas unavailable (${gpu.description})")
		}
	}

	internal fun markUnsupported(gpu: WindowGpu, reason: String) {
		if (gpu === primary || primary == null) {
			_status.value = Status.Unavailable(reason)
		}
	}

	private val primaryWaiters = ConcurrentLinkedQueue<(WindowGpu) -> Unit>()

	/** Runs [action] with the main window's GPU once it is captured (at once if it is). */
	fun whenPrimary(action: (WindowGpu) -> Unit) {
		primary?.let { action(it); return }
		primaryWaiters += action
		primary?.let { gpu -> while (true) { val next = primaryWaiters.poll() ?: break; next(gpu) } }
	}

	/** Makes [window] the main window once it draws; retries while Skiko is still creating its redrawer/device. */
	fun capturePrimary(window: Window) {
		primaryWindow = WeakReference(window)
		fun attempt(remaining: Int) {
			if (primaryWindow.get() !== window) return
			val gpu = of(window)
			if (gpu != null) {
				gpu.install()
				_primary.value = gpu
				_status.value = if (gpu.gl33Supported) Status.Ready(gpu.description)
				else Status.Unavailable(gpu.unsupportedReason ?: "GPU canvas unavailable (${gpu.description})")
				while (true) { val next = primaryWaiters.poll() ?: break; next(gpu) }
				return
			}
			// Fail fast only when Skiko has initialized an unsupported renderer (e.g. SoftwareRenderer).
			if (remaining == 0 || hasUnsupportedRenderer(window)) {
				_status.value = Status.Unavailable(failure(window))
				return
			}
			javax.swing.Timer(50) { attempt(remaining - 1) }.apply { isRepeats = false }.start()
		}
		javax.swing.SwingUtilities.invokeLater { attempt(40) }
	}

	/** Registers a non-AWT host window GPU (e.g. LWJGL/GLFW headless ComposeScene) as the primary GPU. */
	fun registerExternalPrimary(gpu: WindowGpu) {
		externalPrimary = gpu
		synchronized(windows) {
			val list = activeGpus.filter { it !== gpu && it.valid() } + gpu
			activeGpus = list.toTypedArray()
		}
		_primary.value = gpu
		_status.value = if (gpu.gl33Supported) Status.Ready(gpu.description)
		else Status.Unavailable(gpu.unsupportedReason ?: "GPU canvas unavailable (${gpu.description})")
		_contextChanges.value += 1
		while (true) {
			val next = primaryWaiters.poll() ?: break
			next(gpu)
		}
	}

	/** Unregisters a previously registered non-AWT primary [WindowGpu] and disposes its resources. */
	fun unregisterExternalPrimary(gpu: WindowGpu) {
		if (externalPrimary === gpu) externalPrimary = null
		synchronized(windows) {
			activeGpus = activeGpus.filter { it !== gpu }.toTypedArray()
		}
		if (_primary.value === gpu) {
			_primary.value = null
			_status.value = Status.Starting
		}
		gpu.dispose()
		_contextChanges.value += 1
	}

	/** After the runtime has drained on [window], queue new work for the next primary window. */
	internal fun releasePrimary(window: Window) {
		if (primaryWindow.get() !== window) return
		primaryWindow = WeakReference(null)
		_primary.value = null
		_status.value = Status.Starting
	}

	/** [window]'s GPU, or null when it draws in software or its GPU device is not ready yet. */
	fun of(window: Window?): WindowGpu? {
		if (window == null) return externalPrimary?.takeIf { it.valid() }
		synchronized(windows) {
			if (disposedWindows.containsKey(window)) return null
			var carriedViews: Map<String, CompositedView>? = null
			windows[window]?.let {
				if (it.valid() && window.isDisplayable) {
					if (javax.swing.SwingUtilities.isEventDispatchThread()) it.install()
					return it
				} else {
					carriedViews = it.exportCompositedViews()
					it.rendererLost()
				}
			}
			if (!window.isDisplayable) {
				windows.remove(window)
				rebuildActiveGpusLocked()
				return null
			}
			val made = runCatching { resolve(window) }.getOrNull()
			windows[window] = made
			if (made != null) {
				made.backdropArgb = windowBackdrops[window] ?: 0
				carriedViews?.takeIf { it.isNotEmpty() }?.let(made::importCompositedViews)
				if (javax.swing.SwingUtilities.isEventDispatchThread()) made.install()
			}
			rebuildActiveGpusLocked()
			return made
		}
	}

	/** Sets the opaque clear color applied before compositing [window] (0 leaves it transparent). */
	fun setBackdrop(window: Window?, argb: Int) {
		window ?: return
		synchronized(windows) {
			if (argb == 0) windowBackdrops.remove(window) else windowBackdrops[window] = argb
			windows[window]?.backdropArgb = argb
		}
	}

	/** Disposes [window]'s [WindowGpu] early (e.g. from Compose `DisposableEffect` before `SkiaLayer.dispose`). */
	fun disposeWindow(window: Window?) {
		window ?: return
		detachAndDispose(window)
	}

	/**
	 * Disposes every tracked open window's [WindowGpu] (main + floating docks/editors) while their GPU contexts
	 * are still alive, prior to `exitApplication()` or full-window replacement.
	 */
	fun disposeAllWindows() {
		val toDispose = synchronized(windows) {
			val list = ArrayList<WindowGpu>(windows.size + 1)
			for ((win, gpu) in windows) {
				disposedWindows[win] = true
				if (gpu != null) list.add(gpu)
			}
			externalPrimary?.let { ext ->
				if (!list.contains(ext)) list.add(ext)
			}
			externalPrimary = null
			windows.clear()
			observedWindows.clear()
			windowBackdrops.clear()
			activeGpus = emptyArray()
			list
		}
		primaryWindow = WeakReference(null)
		_primary.value = null
		toDispose.forEach { it.dispose() }
	}

	private fun onWindowClosed(window: Window) {
		detachAndDispose(window)
	}

	private fun detachAndDispose(window: Window) {
		val (removed, stale) = synchronized(windows) {
			disposedWindows[window] = true
			observedWindows.remove(window)
			windowBackdrops.remove(window)
			val prev = windows.remove(window)
			val pruned = rebuildActiveGpusLocked()
			prev to pruned
		}
		if (primaryWindow.get() === window) {
			primaryWindow = WeakReference(null)
			_primary.value = null
		}
		stale.forEach { it.dispose() }
		removed?.dispose()
	}

	private fun rebuildActiveGpusLocked(): List<WindowGpu> {
		val list = ArrayList<WindowGpu>(windows.size)
		var pruned: ArrayList<WindowGpu>? = null
		val iterator = windows.entries.iterator()
		while (iterator.hasNext()) {
			val (win, gpu) = iterator.next()
			if (gpu != null && win.isDisplayable && gpu.valid()) {
				list.add(gpu)
			} else if (!win.isDisplayable) {
				iterator.remove()
				if (gpu != null) (pruned ?: ArrayList<WindowGpu>().also { pruned = it }).add(gpu)
			}
		}
		externalPrimary?.takeIf { it.valid() }?.let { ext ->
			if (!list.contains(ext)) list.add(ext)
		}
		activeGpus = list.toTypedArray()
		return pruned ?: emptyList()
	}

	private fun pruneActiveGpus() {
		val stale = synchronized(windows) { rebuildActiveGpusLocked() }
		stale.forEach { it.dispose() }
	}

	private val activeRenderWindow = ThreadLocal<WindowGpu?>()

	internal val currentRenderWindow: WindowGpu? get() = activeRenderWindow.get()

	internal fun isInsideRenderTurn(): Boolean = activeRenderWindow.get() != null

	internal fun beginRenderTurn(gpu: WindowGpu): WindowGpu? {
		val prev = activeRenderWindow.get()
		activeRenderWindow.set(gpu)
		return prev
	}

	internal fun endRenderTurn(prev: WindowGpu?) {
		if (prev == null) activeRenderWindow.remove() else activeRenderWindow.set(prev)
	}

	/** Requests a redraw on every active GPU window (main + floating docks); zero allocation on the caller thread. */
	fun requestAllRedraws() {
		val gpus = activeGpus
		var stale = false
		for (i in gpus.indices) {
			val gpu = gpus[i]
			if (gpu.valid() && gpu.isDisplayable) gpu.requestRedraw() else stale = true
		}
		if (stale) pruneActiveGpus()
	}

	/**
	 * Requests a redraw on every active GPU window OTHER than [except].
	 * Used when live pose updates run synchronously inside [except]'s pre-compositor `drain()` turn so
	 * [except] paints the new pose in this exact frame without scheduling a redundant second present.
	 */
	fun requestOtherRedraws(except: WindowGpu?) {
		val gpus = activeGpus
		var stale = false
		for (i in gpus.indices) {
			val gpu = gpus[i]
			if (gpu === except) continue
			if (gpu.valid() && gpu.isDisplayable) gpu.requestRedraw() else stale = true
		}
		if (stale) pruneActiveGpus()
	}

	/** True when any open GPU window currently composites via [WindowCompositor]. */
	fun hasActiveCompositor(): Boolean {
		currentRenderWindow?.let { active ->
			if (active.composited.value) return true
		}
		val gpus = activeGpus
		for (i in gpus.indices) {
			if (gpus[i].valid() && gpus[i].isDisplayable && gpus[i].composited.value) return true
		}
		return false
	}

	private fun hasUnsupportedRenderer(window: Window): Boolean {
		val layer = findLayer(window) ?: return false
		val renderer = SkikoInternals.rendererOf(layer) ?: return false
		return renderer.javaClass.simpleName !in WindowBackend.SUPPORTED_RENDERER_NAMES
	}

	private fun failure(window: Window): String = runCatching {
		val layer = findLayer(window) ?: return "The window has no Skia layer"
		val renderer = SkikoInternals.rendererOf(layer) ?: return "The window has no renderer yet"
		"The window draws with ${renderer.javaClass.simpleName}"
	}.getOrElse { it.message ?: it.javaClass.simpleName }

	// --- reflection on Skiko (centralized in SkikoInternals) ---

	private fun resolve(window: Window): WindowGpu? {
		val layer = findLayer(window) ?: return null
		observeWindow(window)
		observeRenderer(window, layer)
		val renderer = SkikoInternals.rendererOf(layer) ?: return null
		val backend = WindowBackend.of(layer, renderer) ?: return null
		return WindowGpu(layer, renderer, backend)
	}

	private fun observeWindow(window: Window) {
		if (observedWindows.put(window, true) != null) return
		val owner = WeakReference(window)
		window.addWindowListener(object : java.awt.event.WindowAdapter() {
			override fun windowClosed(e: java.awt.event.WindowEvent) {
				window.removeWindowListener(this)
				owner.get()?.let(::onWindowClosed)
			}
		})
	}

	/**
	 * Prevents Skiko 0.144.6's `SkiaLayer.adjustSizeToContentScale` (+1 logical / +2 physical px on `.5` fractional
	 * HiDPI sizes such as odd widths/heights at 150% DPI) from desynchronizing `backedLayer` HWND size against
	 * `LayerDrawScope` swapchain backbuffer size (which triggers `DXGI_SCALING_STRETCH` full-window blur on D3D12
	 * and 2px `BOTTOM_LEFT` vertical shift on OpenGL), and sets ClearType `RGB_H` on opaque non-Mac layers.
	 */
	internal fun ensureExactLayerHiDpiSync(layer: SkiaLayer) {
		if (GraphicsSettings.isMac) return
		if (!runCatching { layer.transparency }.getOrDefault(false)) {
			SkikoInternals.ensureLayerPixelGeometry(layer, org.jetbrains.skia.PixelGeometry.RGB_H)
		}
		val backed = SkikoInternals.backedLayerOf(layer) ?: return
		fun snapBackedBounds() {
			val lw = layer.width
			val lh = layer.height
			if (lw > 0 && lh > 0 && (backed.x != 0 || backed.y != 0 || backed.width != lw || backed.height != lh)) {
				backed.setBounds(0, 0, lw, lh)
			}
		}
		snapBackedBounds()
		if (layoutSyncedLayers.put(layer, true) != null) return
		backed.addComponentListener(object : java.awt.event.ComponentAdapter() {
			override fun componentResized(e: java.awt.event.ComponentEvent) = snapBackedBounds()
			override fun componentMoved(e: java.awt.event.ComponentEvent) = snapBackedBounds()
		})
	}

	private fun observeRenderer(window: Window, layer: SkiaLayer) {
		ensureExactLayerHiDpiSync(layer)
		if (observedLayers.put(layer, true) != null) return
		val owner = WeakReference(window)
		layer.onStateChanged(SkiaLayer.PropertyKind.Renderer) {
			// The callback can precede the replacement redrawer's initialization. Resolve after it completes.
			javax.swing.SwingUtilities.invokeLater {
				val currentWindow = owner.get() ?: return@invokeLater
				val replacement = of(currentWindow)
				if (primaryWindow.get() === currentWindow) {
					_primary.value = replacement
					_status.value = replacement?.let {
						if (it.gl33Supported) Status.Ready(it.description)
						else Status.Unavailable(it.unsupportedReason ?: "GPU canvas unavailable (${it.description})")
					} ?: Status.Unavailable(failure(currentWindow))
					if (replacement != null) while (true) { val next = primaryWaiters.poll() ?: break; next(replacement) }
				}
				_contextChanges.value += 1
				currentWindow.repaint()
			}
		}
	}

	private fun findLayer(root: java.awt.Component): SkiaLayer? {
		if (root is SkiaLayer) return root
		if (root is Container) for (child in root.components) findLayer(child)?.let { return it }
		return null
	}

	/** Whether the renderer [layer] uses is still [renderer]: Skiko replaces it when it falls back to another API. */
	internal fun sameRenderer(layer: SkiaLayer, renderer: Any): Boolean =
		runCatching { SkikoInternals.rendererOf(layer) === renderer }.getOrDefault(false)
}

/**
 * Host abstraction allowing [WindowGpu] to run directly on a native LWJGL/GLFW OpenGL window +
 * headless `CanvasLayersComposeScene` without AWT, Swing, `SkiaLayer`, or `SkikoInternals` reflection.
 */
interface ExternalWindowHost {
	fun isOpen(): Boolean
	fun isFocused(): Boolean
	fun contentScale(): Float
	fun refreshRateHz(): Int
	fun directContext(): DirectContext?
	fun requestRedraw()
}

/**
 * One window's Skia GPU context (Direct3D 12, Metal, or OpenGL 3.3+), as the GPU renderer uses it.
 *
 * GPU work runs only on the window's render thread while its context/device is active: inside a canvas's draw
 * ([turn]) or, for work no canvas is drawing (loads, releases, a runtime's own bookkeeping), as [post]ed tasks
 * that run when the window next renders, before Compose draws, or when a canvas of the window [drain]s them.
 */
class WindowGpu internal constructor(
	private val layer: SkiaLayer?,
	private val renderer: Any?,
	private val backend: WindowBackend,
	private val externalHost: ExternalWindowHost? = null,
) {
	internal constructor(
		layer: SkiaLayer,
		renderer: Any,
		binding: GlBinding,
	) : this(layer, renderer, binding as WindowBackend, null)

	companion object {
		/** Creates a [WindowGpu] attached directly to a native GLFW OpenGL window context. */
		fun createForGlfw(
			windowHandle: Long,
			ownerThread: Thread,
			host: ExternalWindowHost,
		): WindowGpu = WindowGpu(
			layer = null,
			renderer = null,
			backend = GlBinding.Glfw(windowHandle, ownerThread),
			externalHost = host,
		)
	}

	/** Which native graphics API drives this window. */
	internal val api: WindowBackend.GpuApi get() = backend.api

	/** True when this window renders via OpenGL (`WindowsOpenGLRenderer` or `LinuxOpenGLRenderer`). */
	val isOpenGl: Boolean get() = backend is GlBinding

	/** The `HGLRC` or `GLXContext` Skia draws with on OpenGL windows; 0 on Metal / Direct3D 12. */
	internal val glContext: Long get() = (backend as? GlBinding)?.context ?: 0L

	/** Shared `p2l_gpu` native renderer instance on Metal / Direct3D 12 / OpenGL windows. */
	internal var nativeGpu: P2lRuntime.GpuDevice? = null
		private set

	/** Per-window native GPU vector overlay renderer (`psd2live_desktop_host`) sharing this window's GPU device/context. */
	internal var desktopOverlay: DesktopHostNative.OverlayRenderer? = null
		private set

	private val presentation: WindowFramePresentation? = if (layer != null && renderer != null) {
		WindowFramePresentation(
			layer,
			renderer,
			backend.drawLock,
			::directContext,
			// On D3D12 and Metal, Skiko runs renderFrame on DispatcherToBlockOn (not EDT) while holding
			// drawLock; only OpenGL requires a thread-bound GL context check here.
			{ valid() && (!isOpenGl || isCurrentContext()) },
			{ frame -> frame.presentation?.let { resources.frame(it.viewId) === frame } == true },
			{ compositor?.presentationOffset() },
		)
	} else null
	private val tasks = ConcurrentLinkedQueue<(GpuResources) -> Unit>()
	private var installed: SkikoRenderDelegate? = null
	internal var compositor: WindowCompositor? = null
		private set
	private var pendingCarriedViews: Map<String, CompositedView>? = null
	private val retiredCompositors = ArrayList<WindowCompositor>()
	private var externalCompositorDelegate: SkikoRenderDelegate? = null
	private var externalHasInvalidations: (() -> Boolean)? = null
	private var externalSceneObject: Any? = null
	internal var hasReplacedWrapper = false
	internal var skipInnerComposeRender = false
	private var inTurn = false
	@Volatile private var disposed = false
	private val gpuPictureHolders = LinkedHashSet<(Boolean) -> Unit>()
	private val frameWaiters = ArrayList<kotlinx.coroutines.CancellableContinuation<Long>>()
	private val _composited = androidx.compose.runtime.mutableStateOf(false)

	/**
	 * Whether the window draws its Compose picture over its [CompositedView]s ([WindowCompositor]): a preview canvas
	 * then leaves a hole for its view instead of drawing its frame. Snapshot state, read where canvases draw, so they
	 * draw again when it changes.
	 */
	val composited: androidx.compose.runtime.State<Boolean> get() = _composited

	/** Whether the frame being rendered composites now, read from inside a canvas's draw. */
	val compositing: Boolean get() = compositor?.active == true

	/** The compositor's frames and the frames its picture was replayed in, for the development tools. */
	val compositorFrames: Pair<Long, Long> get() = composedFrames.get() to pictureFrames.get()
	internal val composedFrames = java.util.concurrent.atomic.AtomicLong()
	internal val pictureFrames = java.util.concurrent.atomic.AtomicLong()
	/** Monotonic counter incremented on every rendered frame regardless of whether `windowCache` is enabled. */
	internal val renderTurnCount = java.util.concurrent.atomic.AtomicLong()
	/** Current window's Skia DirectContext during `WindowCompositor.render`; null outside render turns. */
	@Volatile internal var activeSkiaContext: DirectContext? = null

	internal val contentScale: Float get() = externalHost?.contentScale() ?: runCatching { layer?.contentScale ?: 1f }.getOrDefault(1f)
	internal val isDisplayable: Boolean get() = externalHost?.isOpen() ?: runCatching { layer?.isDisplayable == true }.getOrDefault(false)
	private var capabilities: org.lwjgl.opengl.GLCapabilities? = null
	@Volatile private var capabilitiesFailed = false
	private var consecutiveNativeTurnFailures = 0
	/**
	 * True while the window's GPU backend supports PSD2Live's GPU canvases and `p2lrt` previews
	 * (OpenGL 3.3+, Metal, or Direct3D 12; kept under its historical property name for callers).
	 */
	@Volatile var gl33Supported: Boolean = true
		private set
	@Volatile internal var unsupportedReason: String? = null
		private set
	/** What this context holds for the renderer; touched only during a turn. */
	internal val resources = GpuResources(this)
	/** Non-zero opaque ARGB color used to clear the window surface before compositing (0 leaves it transparent). */
	@Volatile var backdropArgb: Int = 0
	@Volatile var description: String = when (backend.api) {
		WindowBackend.GpuApi.METAL -> "Metal"
		WindowBackend.GpuApi.DIRECT3D12 -> (backend as? WindowBackend.Direct3D12Backend)?.adapterName()?.let { "$it | Direct3D 12" } ?: "Direct3D 12"
		WindowBackend.GpuApi.OPENGL -> "OpenGL"
	}
		private set
	/** Whether Skiko's Windows D3D12 swapchain was upgraded to `DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING`. */
	@Volatile internal var d3d12TearingEnabled: Boolean = false
		private set
	/** Whether Skia's OpenGL context is a core profile, where renderers written for compatibility GL (Cubism's) cannot draw. */
	@Volatile var coreProfile: Boolean = false
		private set

	internal fun valid(): Boolean = !disposed && (
		externalHost?.isOpen() ?: (layer != null && renderer != null && SkiaGpu.sameRenderer(layer, renderer))
	)

	internal fun rendererLost() {
		dispose()
	}

	/**
	 * Registers a callback invoked when this [WindowGpu] is disposed, receiving `true` when the owning GPU context and
	 * `DirectContext` are still alive and current on this thread (safe to close Skia `Picture`/`Image` objects) or
	 * `false` when the context is already dead (must retain GPU-referencing Skia objects in [DeadContextRetainer]).
	 * Returns an idempotent unregister handle.
	 */
	internal fun registerPictureHolder(onDispose: (releaseGpuResources: Boolean) -> Unit): () -> Unit {
		val alreadyDisposed = synchronized(gpuPictureHolders) {
			if (disposed) true else {
				gpuPictureHolders.add(onDispose)
				false
			}
		}
		if (alreadyDisposed) {
			runQuietly { onDispose(false) }
			return {}
		}
		return { synchronized(gpuPictureHolders) { gpuPictureHolders.remove(onDispose) } }
	}

	/**
	 * Safely disposes a Skia [AutoCloseable] (such as a recorded `Picture` referencing adopted GPU textures) outside
	 * [dispose]. Closes it only while this window's GPU context and `DirectContext` are still alive and current;
	 * otherwise retains it in [DeadContextRetainer] so neither EDT nor Skiko's `Reference Cleaner` GC thread can
	 * finalize it against a deleted context.
	 */
	private inline fun <T> withBackendLock(block: () -> T): T {
		val lock = backend.drawLock
		return if (lock != null) synchronized(lock) { block() } else block()
	}

	internal fun releaseGpuManaged(resource: AutoCloseable?) {
		if (resource == null) return
		withBackendLock {
			val rendererAlive = !disposed && (externalHost?.isOpen() ?: (renderer != null && !SkikoInternals.isRendererDisposed(renderer)))
			val liveContext = if (rendererAlive) directContext()?.takeIf { !it.isClosed } else null
			val onUi = UiThreadDispatch.isUiThread()
			val canRelease = rendererAlive && liveContext != null &&
				(isCurrent() || (onUi && isDisplayable && makeCurrent()))
			if (canRelease) {
				runCatching { resource.close() }
			} else {
				DeadContextRetainer.retain(resource)
			}
		}
	}

	/** Releases all Skia/GPU resources owned by this window GPU; idempotent. */
	internal fun dispose() {
		val holders = synchronized(gpuPictureHolders) {
			if (disposed) return
			disposed = true
			if (gpuPictureHolders.isEmpty()) emptyList()
			else ArrayList(gpuPictureHolders).also { gpuPictureHolders.clear() }
		}
		updateCompositedState(false)
		resumeFrameWaiters(System.nanoTime())
		presentation?.uninstall()
		withBackendLock {
			val rendererAlive = externalHost?.isOpen() ?: (renderer != null && !SkikoInternals.isRendererDisposed(renderer))
			val liveContext = if (rendererAlive) directContext()?.takeIf { !it.isClosed } else null
			val onUi = UiThreadDispatch.isUiThread()
			val canReleaseGpu = rendererAlive && liveContext != null &&
				(isCurrent() || (onUi && isDisplayable && makeCurrent()))
			if (canReleaseGpu) {
				if (isOpenGl) capabilities?.let { runBestEffort("WindowGpu.setGlCapabilities") { GL.setCapabilities(it) } }
				runBestEffort("WindowGpu.flushContextOnDispose") { liveContext.flush() }
				// Drop cached SkPictures (CompositedCanvas and SkiaLayer's last frame) before closing GpuTargets so
				// GPU SkImage refcounts reach zero while DirectContext is still alive and current.
				holders.forEach { runQuietly { it(true) } }
				clearLayerPicture(releaseGpuResources = true)
				compositor?.close(releaseGpuResources = true)
				compositor = null
				pendingCarriedViews = null
				externalCompositorDelegate = null
				externalHasInvalidations = null
				externalSceneObject = null
				retiredCompositors.forEach { runQuietly { it.close(releaseGpuResources = true) } }
				retiredCompositors.clear()
				multisampled.close(releaseGpuResources = true)
				if (gl33Supported && !capabilitiesFailed) {
					runTasks()
					resources.close()
				} else {
					tasks.clear()
					resources.closeWithoutContext()
				}
				desktopOverlay.closeQuietly()
				desktopOverlay = null
				nativeGpu.closeQuietly()
				nativeGpu = null
				runBestEffort("WindowGpu.flushContextAfterDispose") { liveContext.flush() }
				if (isOpenGl) runBestEffort("WindowGpu.resetGlAll") { liveContext.resetGLAll() }
			} else {
				holders.forEach { runQuietly { it(false) } }
				clearLayerPicture(releaseGpuResources = false)
				tasks.clear()
				resources.closeWithoutContext()
				if (!isOpenGl) {
					desktopOverlay.closeQuietly()
					nativeGpu.closeQuietly()
				} else {
					DeadContextRetainer.retain(desktopOverlay)
					DeadContextRetainer.retain(nativeGpu)
				}
				desktopOverlay = null
				nativeGpu = null
				compositor?.close(releaseGpuResources = false)
				compositor = null
				pendingCarriedViews = null
				externalCompositorDelegate = null
				externalHasInvalidations = null
				externalSceneObject = null
				retiredCompositors.forEach { runQuietly { it.close(releaseGpuResources = false) } }
				retiredCompositors.clear()
				multisampled.close(releaseGpuResources = false)
			}
		}
	}

	/**
	 * Clears `SkiaLayer.picture` (Skiko's last recorded window `Picture`, which may hold `sk_sp<SkImage>` refs to
	 * compositor snapshots or `GpuTarget` textures) before `SkiaLayer.dispose()` destroys the native device and then
	 * closes that picture.
	 */
	private fun clearLayerPicture(releaseGpuResources: Boolean) {
		val skiaLayer = layer ?: return
		val pictureField = SkikoInternals.skiaLayerPictureField ?: return
		val lock = runCatching { SkikoInternals.skiaLayerPictureLockField?.get(skiaLayer) }.getOrNull() ?: skiaLayer
		val holder = synchronized(lock) {
			val current = runCatching { pictureField.get(skiaLayer) }.getOrNull()
			if (current != null) runBestEffort("WindowGpu.clearLayerPictureField") { pictureField.set(skiaLayer, null) }
			current
		} ?: return
		val pic = SkikoInternals.pictureOf(holder) ?: return
		if (releaseGpuResources) {
			pic.closeQuietly()
		} else {
			DeadContextRetainer.retain(pic)
		}
	}

	private fun updateCompositedState(value: Boolean) {
		if (_composited.value == value) return
		UiThreadDispatch.post {
			if (_composited.value != value) _composited.value = value
		}
	}

	/**
	 * Attempts to drain queued GPU cleanup tasks directly on the UI thread even when the window is minimized
	 * and Skiko is not scheduling frames (used by Cubism shutdown before window disposal/replacement).
	 */
	internal fun drainForShutdown(): Boolean {
		if (!valid() || tasks.isEmpty()) return tasks.isEmpty()
		if (!gl33Supported || capabilitiesFailed) {
			tasks.clear()
			return true
		}
		if (!UiThreadDispatch.isUiThread()) return false
		if (!isCurrent() && !makeCurrent()) return false
		drain()
		return tasks.isEmpty()
	}

	/** The `DirectContext` that draws the window; null before its first frame. */
	internal fun directContext(): DirectContext? =
		externalHost?.directContext() ?: renderer?.let(SkikoInternals::directContextOf)

	internal fun isCurrentContext(): Boolean = isCurrent()
	internal val pixelGeometry: org.jetbrains.skia.PixelGeometry?
		get() {
			if (externalHost != null) {
				return if (!GraphicsSettings.isMac) org.jetbrains.skia.PixelGeometry.RGB_H else org.jetbrains.skia.PixelGeometry.UNKNOWN
			}
			val skiaLayer = layer ?: return org.jetbrains.skia.PixelGeometry.UNKNOWN
			val reported = runCatching { skiaLayer.pixelGeometry }.getOrNull()
			if (reported != null && reported != org.jetbrains.skia.PixelGeometry.UNKNOWN) return reported
			val transparent = runCatching { skiaLayer.transparency }.getOrDefault(false)
			return if (!transparent && !GraphicsSettings.isMac) org.jetbrains.skia.PixelGeometry.RGB_H
			else org.jetbrains.skia.PixelGeometry.UNKNOWN
		}

	/** Whether this context is current on the calling thread, which is what lets GPU calls reach it. */
	private fun isCurrent(): Boolean = runCatching { backend.isCurrent() }.getOrDefault(false)

	private fun failCapabilities(reason: String): Nothing? {
		capabilitiesFailed = true
		gl33Supported = false
		unsupportedReason = reason
		System.err.println("GPU canvas disabled: $reason")
		tasks.clear()
		SkiaGpu.markUnsupported(this, reason)
		return null
	}

	private fun ensureNativeBackendInitialized(): Boolean {
		if (nativeGpu != null) return true
		return try {
			val runtime = P2lRuntime.load()?.takeIf { it.gpuSupported }
				?: run {
					failCapabilities("PSD2Live native GPU runtime (ABI 1.7+) unavailable")
					return false
				}
			val desktopHost = DesktopHostNative.load()
			when (val b = backend) {
				is WindowBackend.MetalBackend -> {
					val host = desktopHost ?: run {
						failCapabilities("PSD2Live desktop-host native library unavailable")
						return false
					}
					val (mtlDev, mtlQueue) = b.metalDeviceAndQueue()
						?: host.probeSkikoMetal(b.metalDeviceObj())
						?: run {
							failCapabilities("Skiko Metal device probe failed")
							return false
						}
					val created = runtime.createMetalGpu(mtlDev, mtlQueue)
					val overlay = try {
						host.createMetalOverlay(mtlDev, mtlQueue)
					} catch (failure: Throwable) {
						created.closeQuietly()
						throw failure
					}
					nativeGpu = created
					desktopOverlay = overlay
					val adapter = created.adapterName.ifBlank { "Apple Metal GPU" }
					description = "$adapter | Metal"
					println("Metal: $description")
				}
				is WindowBackend.Direct3D12Backend -> {
					val host = desktopHost ?: run {
						failCapabilities("PSD2Live desktop-host native library unavailable")
						return false
					}
					val dxPtr = b.directXDevicePtr()
					val hwnd = b.expectedHwnd()
					val (d3dDev, d3dQueue) = b.direct3DDeviceAndQueue()
						?: host.probeSkikoD3d12(dxPtr, hwnd)
						?: run {
							failCapabilities("Skiko Direct3D 12 device probe failed")
							return false
						}
					// Upgrade Skiko's HWND swapchain to ALLOW_TEARING + DXGI_SCALING_NONE while between frames
					// when VSync is OFF or Adaptive-managed so VSync=OFF runs uncapped (>240 FPS) on D3D12,
					// while leaving explicit VSync=ON on Skiko's native SyncInterval=1 swapchain without tearing.
					if (GraphicsSettings.startup?.vsync != VsyncMode.ON || GraphicsSettings.windowsVsyncManagedByPacer) {
						runBestEffort("WindowGpu.enableD3d12Tearing") {
							val ctx = directContext()?.takeIf { !it.isClosed }
							if (ctx != null) {
								ctx.flush()
								ctx.submit(true)
								if (renderer != null && SkikoInternals.disposeDirect3DSurfaces(renderer)) {
									ctx.flush()
									ctx.submit(true)
									d3d12TearingEnabled = host.enableSkikoD3d12Tearing(dxPtr, hwnd)
								}
							}
						}
					}
					val created = runtime.createD3d12Gpu(d3dDev, d3dQueue)
					val overlay = try {
						host.createD3d12Overlay(d3dDev, d3dQueue)
					} catch (failure: Throwable) {
						created.closeQuietly()
						throw failure
					}
					nativeGpu = created
					desktopOverlay = overlay
					val adapter = created.adapterName.ifBlank { b.adapterName().orEmpty() }.ifBlank { "Direct3D 12 GPU" }
					description = "$adapter | Direct3D 12"
					println("Direct3D 12: $description")
				}
				is GlBinding -> {
					val host = desktopHost ?: run {
						failCapabilities("PSD2Live desktop-host native library unavailable")
						return false
					}
					if (capabilities == null) {
						val probed = try {
							GL.createCapabilities()
						} catch (failure: Throwable) {
							if (failure is VirtualMachineError) throw failure
							failCapabilities("OpenGL native bindings unavailable (${failure.message ?: failure.javaClass.simpleName})")
							return false
						}
						capabilities = probed
						val profile = if (probed.OpenGL32) runCatching { GL11.glGetInteger(0x9126) }.getOrDefault(0) else 0 // GL_CONTEXT_PROFILE_MASK
						coreProfile = profile and 1 != 0
						if (!supportsGpuCanvasCapabilities(probed.OpenGL33)) {
							val rendererName = runCatching { GL11.glGetString(GL11.GL_RENDERER) }.getOrNull() ?: "Unknown GPU"
							val versionName = runCatching { GL11.glGetString(GL11.GL_VERSION) }.getOrNull() ?: "Unknown version"
							description = "$rendererName | $versionName${if (coreProfile) " core" else ""}"
							failCapabilities("OpenGL 3.3 required ($description)")
							return false
						}
					} else {
						GL.setCapabilities(capabilities)
					}
					val created = runtime.createOpenGlGpu(isGles = false)
					val overlay = try {
						host.createOpenGlOverlay()
					} catch (failure: Throwable) {
						created.closeQuietly()
						throw failure
					}
					nativeGpu = created
					desktopOverlay = overlay
					val adapter = created.adapterName.ifBlank { runCatching { GL11.glGetString(GL11.GL_RENDERER) }.getOrNull() ?: "OpenGL GPU" }
					val versionName = runCatching { GL11.glGetString(GL11.GL_VERSION) }.getOrNull() ?: "OpenGL 3.3"
					description = "$adapter | $versionName${if (coreProfile) " core" else ""}"
					println("OpenGL: $description")
				}
			}
			if (this === SkiaGpu.primary) SkiaGpu.refreshStatus(this)
			true
		} catch (failure: Throwable) {
			if (failure is VirtualMachineError) throw failure
			failCapabilities("${backend.api} native initialization failed (${failure.message ?: failure.javaClass.simpleName})")
			false
		}
	}

	/**
	 * Runs [block] with the window's GPU context/device active; null when the calling thread is not rendering this
	 * window or the backend lacks required GPU canvas capabilities (the block does not run).
	 */
	fun <T> turn(block: (GpuResources) -> T): T? {
		if (!valid() || capabilitiesFailed || !gl33Supported) return null
		// Installed before the context check: the installed delegate is what makes the context current (Linux).
		if (UiThreadDispatch.isUiThread()) ensureInstalled()
		if (!isCurrent()) return null
		return withBackendLock {
			if (disposed || !valid() || capabilitiesFailed || !gl33Supported) return@withBackendLock null
			val skia = directContext() ?: return@withBackendLock null
			if (!ensureNativeBackendInitialized()) return@withBackendLock null
			if (isOpenGl) capabilities?.let { GL.setCapabilities(it) }
			if (inTurn) {
				runTasks()
				return@withBackendLock block(resources)
			}
			inTurn = true
			try {
				resources.flushPendingNativeSkiaReads()
				if (isOpenGl) resources.restoreDefaults()
				runTasks()
				block(resources).also { consecutiveNativeTurnFailures = 0 }
			} catch (failure: Throwable) {
				if (failure is VirtualMachineError) throw failure
				consecutiveNativeTurnFailures += 1
				if (consecutiveNativeTurnFailures >= 3) {
					failCapabilities("${backend.api} native rendering lost (${failure.message ?: failure.javaClass.simpleName})")
				}
				throw failure
			} finally {
				inTurn = false
				if (isOpenGl) skia.resetGLAll()
			}
		}
	}

	/**
	 * Runs the posted tasks now if this thread is rendering the window. A task's own failure is caught in
	 * [runTasks]; this also catches the turn's setup and state restores (including LWJGL LinkageError).
	 */
	fun drain() {
		if (tasks.isNotEmpty()) try {
			turn { }
		} catch (failure: Throwable) {
			if (failure is VirtualMachineError) throw failure
			System.err.println("GPU turn failed: $failure")
		}
	}

	/** Queues [task] for the next turn and asks the window to render one; any thread. */
	fun post(task: (GpuResources) -> Unit) {
		if (disposed || capabilitiesFailed || !gl33Supported) return
		tasks += task
		UiThreadDispatch.post {
			if (!valid()) return@post
			ensureInstalled()
			requestRedraw()
		}
	}

	private fun runTasks() {
		while (true) {
			val task = tasks.poll() ?: return
			try {
				task(resources)
			} catch (failure: Throwable) {
				if (failure is VirtualMachineError) throw failure
				System.err.println("GPU task failed: $failure")
			}
		}
	}

	/** Wraps the window's render delegate now, so its next frame runs with the context current; on the EDT. */
	internal fun install() = ensureInstalled()

	internal fun exportCompositedViews(): Map<String, CompositedView> =
		compositor?.snapshotViews() ?: pendingCarriedViews.orEmpty()

	internal fun importCompositedViews(views: Map<String, CompositedView>) {
		if (views.isEmpty()) return
		val live = compositor
		if (live != null) {
			for ((id, v) in views) live.show(id, v)
		} else {
			pendingCarriedViews = pendingCarriedViews.orEmpty() + views
		}
	}

	/** Shows [view] under the window's picture until [hideView]; see [CompositedView]. */
	fun showView(viewId: String, view: CompositedView) {
		val live = compositor
		if (live != null) live.show(viewId, view)
		else pendingCarriedViews = (pendingCarriedViews.orEmpty() + (viewId to view))
	}

	fun hideView(viewId: String) {
		compositor?.hide(viewId)
		pendingCarriedViews = pendingCarriedViews?.minus(viewId)
	}

	fun hideView(viewId: String, expected: CompositedView) {
		compositor?.hide(viewId, expected)
		pendingCarriedViews = pendingCarriedViews?.let { map -> if (map[viewId] === expected) map - viewId else map }
	}

	/** Yields briefly when the window cannot deliver a vsync frame, so callers in `while (isActive)` loops never busy-spin or starve the EDT. */
	private suspend fun fallbackFrame(): Long {
		kotlinx.coroutines.delay(16L)
		return System.nanoTime()
	}

	/**
	 * Suspends until the window next renders and returns its frame time, asking for that frame. A preview's frame
	 * pump waits here rather than on Compose's frame clock: a waiter there makes Compose draw the whole window
	 * every frame. Resumed at the start of the frame, before its GPU tasks run, so a caller on an immediate EDT
	 * dispatcher requests its preview frame in time for this one.
	 *
	 * Under a frame rate limit ([GraphicsSettings.frameRateCap], lower while the window is not active) the frame is
	 * asked for only once the limit allows it: previews are what keep a window drawing continuously.
	 */
	suspend fun awaitFrame(): Long {
		if (!valid() || !isDisplayable) return fallbackFrame()
		if (GraphicsSettings.pauseInBackground) {
			while (GraphicsSettings.pauseInBackground && !windowActive()) {
				if (!valid() || !isDisplayable) return fallbackFrame()
				kotlinx.coroutines.delay(100L)
			}
		}
		val active = windowActive()
		if (pacing?.shouldWaitForVsync(active) == true) {
			WindowsDwm.flushAsync()
		}
		val cap = GraphicsSettings.frameRateCap(active = active)
		if (cap > 0) {
			// Asked for half a refresh early: the frame then starts at the refresh nearest the time due, rather than
			// the one after it, which would bring 30 FPS down to 24 on a 60 Hz display.
			val wait = lastWaitedFrame + 1_000_000_000L / cap - refreshNanos() / 2 - System.nanoTime()
			if (wait > 1_000_000L) kotlinx.coroutines.delay(wait / 1_000_000L)
		}
		if (!valid() || !isDisplayable) return fallbackFrame()
		val frameTime = kotlinx.coroutines.suspendCancellableCoroutine { waiter ->
			if (!valid() || !isDisplayable) {
				waiter.resume(0L)
				return@suspendCancellableCoroutine
			}
			synchronized(frameWaiters) { frameWaiters += waiter }
			waiter.invokeOnCancellation { synchronized(frameWaiters) { frameWaiters -= waiter } }
			if (UiThreadDispatch.isUiThread()) {
				if (!valid() || !isDisplayable) {
					resumeFrameWaiters(System.nanoTime())
				} else {
					ensureInstalled()
					requestRedraw()
				}
			} else {
				UiThreadDispatch.post {
					if (!valid() || !isDisplayable) {
						resumeFrameWaiters(System.nanoTime())
					} else {
						ensureInstalled()
						requestRedraw()
					}
				}
			}
		}
		if (!valid() || !isDisplayable) return fallbackFrame()
		return frameTime
	}

	/** When the last frame a preview waited for started ([System.nanoTime]). */
	@Volatile private var lastWaitedFrame = 0L

	private fun windowActive(): Boolean =
		externalHost?.isFocused() ?: runCatching { layer?.let { javax.swing.SwingUtilities.getWindowAncestor(it)?.isActive } }.getOrNull() ?: true

	private var refreshPeriod = 0L
	private var refreshCheckedAt = 0L

	/** The display's refresh period, read at most once a second; 0 when the display does not say. */
	private fun refreshNanos(): Long {
		val now = System.nanoTime()
		if (now - refreshCheckedAt > 1_000_000_000L) {
			refreshCheckedAt = now
			val rate = externalHost?.refreshRateHz()
				?: runCatching { layer?.graphicsConfiguration?.device?.displayMode?.refreshRate ?: 0 }.getOrDefault(0)
			refreshPeriod = if (rate > 0) 1_000_000_000L / rate else 0L
		}
		return refreshPeriod
	}

	private fun resumeFrameWaiters(nanoTime: Long) {
		val ready = synchronized(frameWaiters) {
			if (frameWaiters.isEmpty()) return
			ArrayList(frameWaiters).also { frameWaiters.clear() }
		}
		lastWaitedFrame = System.nanoTime()
		for (waiter in ready) if (waiter.isActive) runQuietly { waiter.resume(nanoTime) }
	}

	/** Makes the window's context current for work before Skiko's own draw does; true when it is. */
	private fun makeCurrent(): Boolean = runCatching { backend.makeCurrent() }.getOrDefault(false)

	private fun applyPendingCarriedViews(target: WindowCompositor) {
		val carried = pendingCarriedViews ?: return
		pendingCarriedViews = null
		for ((id, v) in carried) target.show(id, v)
	}

	/**
	 * Synchronizes [compositor] with runtime [GraphicsSettings.compositing] (`windowCache`) toggles:
	 * - When toggled off, snapshots active [CompositedView]s into [pendingCarriedViews] and immediately closes
	 *   [compositor] so `DirtyLayerCaptureList` is detached (clearing `capturedDirty`) and the 3-slot GPU surfaces
	 *   and cached layers are released from VRAM.
	 * - When toggled back on, recreates [compositor] via [create] and restores [pendingCarriedViews].
	 */
	internal fun syncCompositorForRuntimeToggle(
		releaseGpuResources: Boolean,
		create: () -> WindowCompositor?,
	): WindowCompositor? {
		if (!GraphicsSettings.compositing) {
			val active = compositor
			if (active != null) {
				val carried = active.snapshotViews()
				if (carried.isNotEmpty()) {
					pendingCarriedViews = pendingCarriedViews.orEmpty() + carried
				}
				compositor = null
				runQuietly { active.close(releaseGpuResources) }
			}
			return null
		}
		return compositor ?: create()?.also { created ->
			applyPendingCarriedViews(created)
			compositor = created
		}
	}

	/** Installs a direct [WindowCompositor] for a non-AWT host (GLFW + headless `CanvasLayersComposeScene`). */
	fun installExternalCompositor(
		renderDelegate: SkikoRenderDelegate,
		hasInvalidations: () -> Boolean,
		sceneObject: Any? = null,
	) {
		externalCompositorDelegate = renderDelegate
		externalHasInvalidations = hasInvalidations
		externalSceneObject = sceneObject
		val previous = compositor
		if (!GraphicsSettings.compositing) {
			if (previous != null) {
				val carried = previous.snapshotViews()
				if (carried.isNotEmpty()) pendingCarriedViews = pendingCarriedViews.orEmpty() + carried
				compositor = null
				retiredCompositors += previous
			}
			return
		}
		val composer = WindowCompositor(this, renderDelegate, directHasInvalidations = hasInvalidations, directSceneObject = sceneObject)
		if (previous != null) {
			composer.copyViewsFrom(previous)
			retiredCompositors += previous
		}
		applyPendingCarriedViews(composer)
		compositor = composer
	}

	/** Notifies an external host's direct compositor that its `ComposeScene` invalidated. */
	fun markExternalSceneInvalidated() {
		compositor?.markSceneInvalidated()
	}

	/** Executes one complete GPU frame turn on an external host (GLFW main loop) with zero AWT/Swing overhead. */
	fun renderExternalFrame(
		canvas: org.jetbrains.skia.Canvas,
		width: Int,
		height: Int,
		nanoTime: Long,
		renderDelegate: SkikoRenderDelegate,
	) {
		if (!valid()) return
		var canvasFrame = false
		try {
			val started = System.nanoTime()
			val renderTurn = renderTurnCount.incrementAndGet()
			resumeFrameWaiters(nanoTime)
			FrameInputBatcher.flushAll()
			val current = makeCurrent()
			if (current) {
				resources.beginCanvasFrame()
				canvasFrame = true
			}
			val prevRenderWin = SkiaGpu.beginRenderTurn(this)
			try {
				drain()
			} finally {
				SkiaGpu.endRenderTurn(prevRenderWin)
			}
			if (current) directContext()?.let(cacheBudget::apply)
			val liveSkia = if (current) directContext()?.takeIf { !it.isClosed } else null
			if (liveSkia != null) {
				SkiaShelfAtlasRegistry.beginRenderTurn(this, liveSkia, renderTurn)
				GpuThumbnailService.onWindowRenderTurn(this, renderTurn)
			}
			val composer = syncCompositorForRuntimeToggle(releaseGpuResources = current && liveSkia != null) {
				val extDelegate = externalCompositorDelegate ?: return@syncCompositorForRuntimeToggle null
				val extInvalidations = externalHasInvalidations ?: return@syncCompositorForRuntimeToggle null
				WindowCompositor(this, extDelegate, directHasInvalidations = extInvalidations, directSceneObject = externalSceneObject)
			}
			val skia = if (GraphicsSettings.compositing && composer != null) liveSkia else null
			activeSkiaContext = liveSkia
			val composited = try {
				val ok = skia != null && composer != null && runCatching { composer.render(canvas, width, height, nanoTime, skia) }
					.onFailure { System.err.println("GLFW window compositor failed: $it") }.getOrDefault(false)
				if (!ok && !multisampled.render(canvas, width, height) { renderDelegate.onRender(it, width, height, nanoTime) }) {
					renderDelegate.onRender(canvas, width, height, nanoTime)
				}
				ok
			} finally {
				if (liveSkia != null) SkiaShelfAtlasRegistry.flushDirtySnapshots(this)
				activeSkiaContext = null
			}
			if (composited != _composited.value) {
				updateCompositedState(composited)
				composer?.invalidate()
				requestRedraw()
			}
			frameStats.record(started, System.nanoTime())
			if (GraphicsSettings.current.performanceOverlay) {
				runBestEffort("WindowGpu.drawPerformanceOverlay") { PerformanceOverlay.draw(canvas, width, frameStats, contentScale, description) }
			}
		} finally {
			if (canvasFrame) resources.endCanvasFrame { turn { it.finishPageHandoff() } }
			if (retiredCompositors.isNotEmpty()) {
				retiredCompositors.forEach { runQuietly { it.close() } }
				retiredCompositors.clear()
			}
		}
	}

	/** Runs posted tasks at the start of every frame the window renders, then draws it through the compositor. */
	private fun ensureInstalled() {
		if (!valid() || externalHost != null) return
		val skiaLayer = layer ?: return
		val current = skiaLayer.renderDelegate ?: return
		if (current === installed) return
		SkiaGpu.ensureExactLayerHiDpiSync(skiaLayer)
		// Unwrap stale WindowRenderWrappers left by a disposed/replaced redrawer so `inner` stays directly on
		// ComposeSceneMediator (`directMediator == true`) instead of building a dead wrapper chain.
		var inner = current
		var inheritedFromDisposed: WindowCompositor? = null
		while (inner is WindowRenderWrapper && inner.owner !== this) {
			if (inheritedFromDisposed == null) inheritedFromDisposed = inner.owner.compositor
			inner = inner.delegate
		}
		// Defer closing the replaced compositor until after the frame unwinds (ensureInstalled can run mid-turn).
		val previous = compositor
		val previousWrapper = installed
		if (previous != null) {
			if (inner !== current || inner is WindowRenderWrapper ||
				(previousWrapper != null && wrapsRenderDelegate(inner, previousWrapper))
			) {
				hasReplacedWrapper = true
			}
			val carried = previous.snapshotViews()
			if (carried.isNotEmpty()) pendingCarriedViews = pendingCarriedViews.orEmpty() + carried
			retiredCompositors += previous
		} else if (inheritedFromDisposed != null) {
			val carried = inheritedFromDisposed.snapshotViews()
			if (carried.isNotEmpty()) pendingCarriedViews = pendingCarriedViews.orEmpty() + carried
		}
		compositor = if (GraphicsSettings.compositing) {
			WindowCompositor(this, inner).also(::applyPendingCarriedViews)
		} else {
			null
		}
		val wrapper = object : WindowRenderWrapper(this, inner) {
			override fun onRender(canvas: org.jetbrains.skia.Canvas, width: Int, height: Int, nanoTime: Long) {
				if (!valid()) return inner.onRender(canvas, width, height, nanoTime)
				// Replaced by a wrapper around this one (another delegate wrapped it meanwhile): that one does the work.
				if (installed !== this) {
					if (skipInnerComposeRender) return
					return inner.onRender(canvas, width, height, nanoTime)
				}
				withBackendLock {
					presentation?.begin()
					var presented = false
					var canvasFrame = false
					try {
						val started = System.nanoTime()
						val renderTurn = renderTurnCount.incrementAndGet()
						pacing?.frame(started, active = windowActive())
						resumeFrameWaiters(nanoTime)
						FrameInputBatcher.flushAll()
						// Compose records before Skiko makes the context current (on Linux another window's may be): the
						// canvases drawing in this render need the window's own.
						val current = makeCurrent()
						if (current) {
							// Compose may dispose an old view and draw its replacement with the same atlas in this frame.
							resources.beginCanvasFrame()
							canvasFrame = true
						}
						val prevRenderWin = SkiaGpu.beginRenderTurn(this@WindowGpu)
						try {
							drain()
						} finally {
							SkiaGpu.endRenderTurn(prevRenderWin)
						}
						if (installed !== this) {
							inner.onRender(canvas, width, height, nanoTime)
							return@withBackendLock
						}
						if (current) directContext()?.let(cacheBudget::apply)
						val liveSkia = if (current) directContext()?.takeIf { !it.isClosed } else null
						if (liveSkia != null) {
							SkiaShelfAtlasRegistry.beginRenderTurn(this@WindowGpu, liveSkia, renderTurn)
							GpuThumbnailService.onWindowRenderTurn(this@WindowGpu, renderTurn)
						}
						val composer = syncCompositorForRuntimeToggle(releaseGpuResources = current && liveSkia != null) {
							WindowCompositor(this@WindowGpu, inner)
						}
						val skia = if (GraphicsSettings.compositing && composer != null) liveSkia else null
						activeSkiaContext = liveSkia
						val composited = try {
							val ok = skia != null && composer != null && runCatching { composer.render(canvas, width, height, nanoTime, skia) }
								.onFailure { presentation?.end(false); System.err.println("Window compositor failed: $it") }.getOrDefault(false)
							if (!ok && !multisampled.render(canvas, width, height) { inner.onRender(it, width, height, nanoTime) })
								inner.onRender(canvas, width, height, nanoTime)
							ok
						} finally {
							if (liveSkia != null) SkiaShelfAtlasRegistry.flushDirtySnapshots(this@WindowGpu)
							activeSkiaContext = null
						}
						if (composited != _composited.value) {
							updateCompositedState(composited)
							composer?.invalidate()
							requestRedraw()
						}
						frameStats.record(started, System.nanoTime())
						if (GraphicsSettings.current.performanceOverlay) runBestEffort("WindowGpu.drawPerformanceOverlay") { PerformanceOverlay.draw(canvas, width, frameStats, contentScale, description) }
						presented = true
					} finally {
						try {
							if (canvasFrame) resources.endCanvasFrame { turn { it.finishPageHandoff() } }
							if (retiredCompositors.isNotEmpty() && installed === this) {
								retiredCompositors.forEach { runQuietly { it.close() } }
								retiredCompositors.clear()
							}
						} finally { presentation?.end(presented) }
					}
				}
			}
		}
		installed = wrapper
		skiaLayer.renderDelegate = wrapper
	}

	private fun wrapsRenderDelegate(outer: SkikoRenderDelegate, target: SkikoRenderDelegate, depth: Int = 0): Boolean {
		if (outer === target) return true
		if (depth >= 8) return false
		if (outer is WindowRenderWrapper) return wrapsRenderDelegate(outer.delegate, target, depth + 1)
		var cls: Class<*>? = outer.javaClass
		while (cls != null && cls != Any::class.java) {
			for (field in cls.declaredFields) {
				if (!SkikoRenderDelegate::class.java.isAssignableFrom(field.type)) continue
				val child = runCatching {
					field.isAccessible = true
					field.get(outer) as? SkikoRenderDelegate
				}.getOrNull() ?: continue
				if (child !== outer && wrapsRenderDelegate(child, target, depth + 1)) return true
			}
			cls = cls.superclass
		}
		return false
	}

	internal fun requestRedraw() {
		if (!valid()) return
		val ext = externalHost
		if (ext != null) {
			ext.requestRedraw()
			return
		}
		if (UiThreadDispatch.isUiThread()) {
			runBestEffort("WindowGpu.requestRedraw") { layer?.needRender() }
		} else {
			UiThreadDispatch.post {
				if (valid()) runBestEffort("WindowGpu.requestRedraw") { layer?.needRender() }
			}
		}
	}

	private val pacing: AdaptiveVsync? = layer?.let { AdaptiveVsync(it) }
	private val multisampled = MultisampledWindow(this)
	private val cacheBudget = CacheBudget()
	private val frameStats = FrameStats()
}

private abstract class WindowRenderWrapper(
	val owner: WindowGpu,
	val delegate: SkikoRenderDelegate,
) : SkikoRenderDelegate

/**
 * Retains GPU-backed Skia [AutoCloseable] wrappers (surfaces/images) whose owning GPU context and `DirectContext`
 * were already destroyed by Skiko before [WindowGpu.dispose] ran. Calling `.close()` or letting Skiko's
 * `Reference Cleaner` GC thread finalize them against a deleted `HGLRC` can hang/deadlock inside `nvoglv64.dll`.
 * Only populated in the dead-context fallback path; zero retention during normal pre-disposal teardown.
 */
internal object DeadContextRetainer {
	private val retained = ConcurrentLinkedQueue<AutoCloseable>()

	fun retain(resource: AutoCloseable?) {
		if (resource != null) retained.add(resource)
	}

	internal fun sizeForTests(): Int = retained.size
}

/**
 * Keeps Skia's GPU resource cache at the size the settings ask for ([GpuCacheSize]); [GpuCacheSize.AUTO] puts back
 * the budget the context started with.
 */
internal class CacheBudget {
	private var initial = -1L
	private var applied = -1L

	fun apply(skia: DirectContext) {
		if (initial < 0) initial = runCatching { skia.resourceCacheLimit }.getOrDefault(-1L).also { applied = it }
		if (initial < 0) return
		val megabytes = GraphicsSettings.current.gpuCache.megabytes
		val wanted = if (megabytes == 0) initial else megabytes * 1024L * 1024L
		if (wanted != applied) {
			runBestEffort("CacheBudget.setResourceCacheLimit") { skia.resourceCacheLimit = wanted }
			applied = wanted
		}
	}
}

/**
 * Draws the window through a multisampled target. Skia turns a frame's draws into GPU work on the CPU, and without
 * MSAA it makes the coverage of every antialiased path and shape there too; with MSAA the GPU's own rasterizer does,
 * which halves that part of the frame. Skiko's window surface is single-sampled, so the frame Compose records is
 * replayed into a multisampled texture of the window's size and the window draws that texture: Skiko then replays
 * one image instead of the whole window.
 */
internal class MultisampledWindow(private val gpu: WindowGpu) : AutoCloseable {
	private val surfaces = arrayOfNulls<org.jetbrains.skia.Surface>(WindowCompositor.RING_SLOTS)
	private var nextSlot = 0
	private var surfaceWidth = 0
	private var surfaceHeight = 0
	private var surfaceSamples = 0
	private var surfaceGeometry: org.jetbrains.skia.PixelGeometry = org.jetbrains.skia.PixelGeometry.UNKNOWN

	/** Records [draw] and draws it into [canvas] through the multisampled target; false when it did not. */
	fun render(canvas: org.jetbrains.skia.Canvas, width: Int, height: Int, draw: (org.jetbrains.skia.Canvas) -> Unit): Boolean {
		if (!gpu.isCurrentContext()) return false
		val samples = effectiveSamples()
		if (samples <= 1 || width <= 0 || height <= 0) {
			val contextAlive = gpu.directContext()?.let { !it.isClosed } == true
			close(releaseGpuResources = contextAlive)
			return false
		}
		val context = gpu.directContext()?.takeIf { !it.isClosed } ?: return false
		val geometry = gpu.pixelGeometry ?: org.jetbrains.skia.PixelGeometry.UNKNOWN
		if (surfaces[0] == null || surfaceWidth != width || surfaceHeight != height || surfaceSamples != samples || surfaceGeometry != geometry) {
			close(releaseGpuResources = true)
			val first = target(context, org.jetbrains.skia.ImageInfo.makeN32Premul(width, height),
				org.jetbrains.skia.SurfaceProps(pixelGeometry = geometry)) ?: return false
			surfaces[0] = first
			nextSlot = 0
			surfaceWidth = width
			surfaceHeight = height
			surfaceSamples = samples
			surfaceGeometry = geometry
		}
		val slot = nextSlot
		nextSlot = (nextSlot + 1) % WindowCompositor.RING_SLOTS
		var surface = surfaces[slot]
		if (surface == null) {
			surface = target(context, org.jetbrains.skia.ImageInfo.makeN32Premul(width, height),
				org.jetbrains.skia.SurfaceProps(pixelGeometry = geometry))
			if (surface != null) {
				surfaces[slot] = surface
			} else {
				surface = surfaces[0] ?: return false
				surface.notifyContentWillChange(org.jetbrains.skia.ContentChangeMode.DISCARD)
			}
		}
		surface.canvas.clear(0)
		draw(surface.canvas)
		surface.makeImageSnapshot().use { canvas.drawImage(it, 0f, 0f) }
		return true
	}

	override fun close() = close(releaseGpuResources = true)

	fun close(releaseGpuResources: Boolean) {
		for (i in 0 until WindowCompositor.RING_SLOTS) {
			if (releaseGpuResources) {
				surfaces[i].closeQuietly()
			} else {
				DeadContextRetainer.retain(surfaces[i])
			}
			surfaces[i] = null
		}
		nextSlot = 0
		surfaceWidth = 0
		surfaceHeight = 0
		surfaceSamples = 0
		surfaceGeometry = org.jetbrains.skia.PixelGeometry.UNKNOWN
	}

	companion object {
		@Volatile private var refusedFrom = Int.MAX_VALUE

		/** Resets the refused sample threshold; for tests only. */
		internal fun resetRefusedForTests() {
			refusedFrom = Int.MAX_VALUE
		}

		/** The window's samples now, also those of the compositor's cached picture ([WindowCompositor]); 0 without MSAA. */
		fun effectiveSamples(): Int = clampSamples(GraphicsSettings.samples)

		/** Clamps [wanted] to samples not yet refused by the GPU; 0 when single-sampled. */
		fun clampSamples(wanted: Int): Int = wanted.takeIf { it in 2 until refusedFrom } ?: 0

		/** A target with [requestedSamples], or null when MSAA is off, the size is empty, or the GPU cannot make one. */
		fun target(
			context: org.jetbrains.skia.DirectContext?,
			info: org.jetbrains.skia.ImageInfo,
			props: org.jetbrains.skia.SurfaceProps,
			requestedSamples: Int = effectiveSamples(),
		): org.jetbrains.skia.Surface? {
			if (context == null || info.width <= 0 || info.height <= 0) return null
			val samples = clampSamples(requestedSamples)
			if (samples <= 1) return null
			return try {
				org.jetbrains.skia.Surface.makeRenderTarget(context, false, info, samples, org.jetbrains.skia.SurfaceOrigin.TOP_LEFT, props, false)
			} catch (failure: Throwable) {
				if (failure is VirtualMachineError) throw failure
				refusedFrom = minOf(refusedFrom, samples)
				System.err.println("Multisampled window target unavailable at $samples samples, drawing without it: $failure")
				null
			}
		}
	}
}

/**
 * Windows DWM vsync wait via FFM (`dwmapi.DwmFlush`), executed off-EDT on a dedicated daemon thread so
 * [AdaptiveVsync] paces frames without mutating Skiko's `final` `SkiaLayerProperties.isVsyncEnabled` field.
 */
internal object WindowsDwm {
	private object Native {
		val dwmFlush: java.lang.invoke.MethodHandle? = runCatching {
			if (!GraphicsSettings.isWindows) return@runCatching null
			val lookup = java.lang.foreign.SymbolLookup.libraryLookup("dwmapi", java.lang.foreign.Arena.global())
			val symbol = lookup.find("DwmFlush").orElse(null) ?: return@runCatching null
			java.lang.foreign.Linker.nativeLinker().downcallHandle(
				symbol,
				java.lang.foreign.FunctionDescriptor.of(java.lang.foreign.ValueLayout.JAVA_INT),
			)
		}.getOrNull()
	}

	private val executor by lazy {
		java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
			Thread(runnable, "psd2live-dwm-vsync").apply { isDaemon = true }
		}
	}

	/** Suspends until the next DWM composition cycle; no-op off Windows or when DWM is unavailable. */
	suspend fun flushAsync() {
		val handle = Native.dwmFlush ?: return
		kotlinx.coroutines.suspendCancellableCoroutine<Unit> { cont ->
			val future = executor.submit {
				runQuietly { handle.invokeExact() as Int }
				if (cont.isActive) cont.resume(Unit)
			}
			cont.invokeOnCancellation { future.cancel(false) }
		}
	}
}

/**
 * Adaptive vsync pacer for Windows ([VsyncMode.ADAPTIVE] and [VsyncMode.ON] when [GraphicsSettings.windowsVsyncManagedByPacer]).
 */
internal class AdaptiveVsync(
	private val refreshRateProvider: () -> Int,
) {
	constructor(layer: SkiaLayer) : this({
		runCatching { layer.graphicsConfiguration?.device?.displayMode?.refreshRate ?: 0 }.getOrDefault(0)
	})

	private var period = 0L
	private var periodCheckedAt = 0L
	private var last = 0L
	private var late = 0
	private var early = 0
	/** Whether frames are presented without waiting for DWM. */
	@Volatile var free = false
		private set

	/** Whether [WindowGpu.awaitFrame] should wait for `DwmFlush` before requesting the next frame. */
	fun shouldWaitForVsync(active: Boolean): Boolean {
		if (!GraphicsSettings.isWindows || !GraphicsSettings.windowsVsyncManagedByPacer) return false
		return when {
			GraphicsSettings.adaptiveVsync -> !free && active
			GraphicsSettings.current.vsync == VsyncMode.ON -> true
			else -> false
		}
	}

	fun frame(now: Long, active: Boolean = true) {
		if (!GraphicsSettings.isWindows || !GraphicsSettings.windowsVsyncManagedByPacer) {
			if (free) set(false)
			return
		}
		if (!GraphicsSettings.adaptiveVsync) {
			if (free) set(false)
			return
		}
		// Never treat DWM throttling of an inactive/occluded window as missed frames.
		if (!active) {
			late = 0
			early = 0
			last = now
			if (free) set(false)
			return
		}
		if (now - periodCheckedAt > 1_000_000_000L) {
			periodCheckedAt = now
			val rate = refreshRateProvider()
			period = if (rate > 0) 1_000_000_000L / rate else 0L
		}
		val interval = now - last
		last = now
		if (period == 0L || interval <= 0L || interval > period * 4) { late = 0; early = 0; return }
		if (!free) {
			// Waiting made this frame take two refreshes or more.
			if (interval > period * 3 / 2) late++ else late = 0
			if (late >= 3) set(true)
		} else {
			// Drawn faster than the display refreshes: waiting would no longer drop a refresh.
			if (interval < period * 17 / 20) early++ else early = 0
			if (early >= 8) set(false)
		}
	}

	private fun set(free: Boolean) {
		this.free = free
		late = 0
		early = 0
	}
}
