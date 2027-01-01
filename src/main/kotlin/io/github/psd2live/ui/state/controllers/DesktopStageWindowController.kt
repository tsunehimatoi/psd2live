/** Desktop stage window controller managing companion windows and primary Skia GPU ownership. */
package io.github.psd2live.ui.state

import io.github.psd2live.application.StageCameraTarget
import io.github.psd2live.application.StageCloseResult
import io.github.psd2live.application.StageMainWindowState
import io.github.psd2live.application.StageModuleCatalog
import io.github.psd2live.application.StageOpenResult
import io.github.psd2live.application.StageWindowSnapshot
import io.github.psd2live.application.StageWindowSpec
import io.github.psd2live.application.WorkspaceStageController
import io.github.psd2live.i18n.tr
import io.github.psd2live.render.SkiaGpu
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.awt.Window
import java.util.concurrent.atomic.AtomicLong

/** Internal UI record backing a single named companion stage window. */
data class ManagedStageWindow(
    val snapshot: StageWindowSnapshot,
    val focusToken: Long,
    val sizeRevision: Long,
    val staggerIndex: Int,
)

/**
 * Desktop implementation of [WorkspaceStageController] backed by [StateFlow]s consumed by Compose windows.
 *
 * Also coordinates [SkiaGpu.primary] ownership when the full main editor window is hidden in companion mode
 * so live GPU preview/canvas stage windows can host Cubism and p2lrt runtimes cleanly and hand ownership back
 * whenever the main window opens or closes.
 */
class DesktopStageWindowController(
    private val viewModel: PSD2LiveViewModel,
    initialMainWindowVisible: Boolean = true,
    private val titleResolver: (String) -> String = ::defaultStageModuleTitle,
) : WorkspaceStageController, AutoCloseable {
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val tokenCounter = AtomicLong(0L)

    private val entries = LinkedHashMap<String, ManagedStageWindow>()
    private val _windows = MutableStateFlow<List<ManagedStageWindow>>(emptyList())
    val windows: StateFlow<List<ManagedStageWindow>> = _windows.asStateFlow()

    private val _mainWindowVisible = MutableStateFlow(initialMainWindowVisible)
    val mainWindowVisible: StateFlow<Boolean> = _mainWindowVisible.asStateFlow()

    private val _mainWindowFocused = MutableStateFlow(false)

    private val _focusMainRequests = MutableStateFlow(0L)
    val focusMainRequests: StateFlow<Long> = _focusMainRequests.asStateFlow()

    private data class LiveStageAwt(
        val window: Window,
        val requiresGpu: Boolean,
    )

    private var mainAwtWindow: Window? = null
    private val liveStageAwt = LinkedHashMap<String, LiveStageAwt>()
    private var primaryOwner: Window? = null

    override val available: Boolean = true

    override fun mainWindowState(): StageMainWindowState = synchronized(lock) {
        StageMainWindowState(
            visible = _mainWindowVisible.value,
            focused = _mainWindowFocused.value && _mainWindowVisible.value,
        )
    }

    override fun setMainWindow(visible: Boolean, focus: Boolean): StageMainWindowState {
        synchronized(lock) {
            _mainWindowVisible.value = visible
            if (!visible) {
                _mainWindowFocused.value = false
            } else if (focus) {
                _focusMainRequests.value = tokenCounter.incrementAndGet()
            }
            return StageMainWindowState(
                visible = visible,
                focused = if (visible) (_mainWindowFocused.value || focus) else false,
            )
        }
    }

    override fun listWindows(): List<StageWindowSnapshot> = synchronized(lock) {
        entries.values.map { it.snapshot }
    }

    override fun openWindow(spec: StageWindowSpec): StageOpenResult {
        val descriptor = StageModuleCatalog.requireValidModule(spec.module)
        val now = System.currentTimeMillis()
        val result = synchronized(lock) {
            val existing = entries[spec.windowId]
            if (existing != null && !existing.snapshot.open && existing.snapshot.closedBy == "user" && !spec.forceReopen) {
                return StageOpenResult(
                    window = existing.snapshot,
                    created = false,
                    reopened = false,
                    skippedUserClosed = true,
                )
            }
            val created = existing == null
            val reopened = existing != null && !existing.snapshot.open
            val resolvedWidth = spec.width
                ?: existing?.snapshot?.takeIf { it.module == spec.module }?.width
                ?: descriptor.defaultWidth
            val resolvedHeight = spec.height
                ?: existing?.snapshot?.takeIf { it.module == spec.module }?.height
                ?: descriptor.defaultHeight
            val resolvedTitle = spec.title ?: titleResolver(spec.module)
            val shouldFocus = spec.focus ?: (created || reopened)
            val nextFocusToken = if (shouldFocus) tokenCounter.incrementAndGet() else (existing?.focusToken ?: 0L)
            val sizeChanged = existing == null ||
                spec.width != null ||
                spec.height != null ||
                existing.snapshot.width != resolvedWidth ||
                existing.snapshot.height != resolvedHeight
            val nextSizeRevision = if (sizeChanged) tokenCounter.incrementAndGet() else existing.sizeRevision
            val stagger = existing?.staggerIndex ?: entries.values.count { it.snapshot.open }
            val snapshot = StageWindowSnapshot(
                windowId = spec.windowId,
                module = spec.module,
                title = resolvedTitle,
                width = resolvedWidth.coerceIn(StageModuleCatalog.MIN_WIDTH, StageModuleCatalog.MAX_WIDTH),
                height = resolvedHeight.coerceIn(StageModuleCatalog.MIN_HEIGHT, StageModuleCatalog.MAX_HEIGHT),
                alwaysOnTop = spec.alwaysOnTop,
                transparent = spec.transparent,
                open = true,
                closedBy = null,
                updatedAt = now,
            )
            entries[spec.windowId] = ManagedStageWindow(
                snapshot = snapshot,
                focusToken = nextFocusToken,
                sizeRevision = nextSizeRevision,
                staggerIndex = stagger,
            )
            publishWindowsLocked()
            StageOpenResult(
                window = snapshot,
                created = created,
                reopened = reopened,
                skippedUserClosed = false,
            )
        }
        // Keep companion sessions off the human Start onboarding page and ensure live Preview mode is active.
        if (!result.skippedUserClosed) {
            if (!_mainWindowVisible.value) {
                viewModel.leaveStartPage()
            }
            if (spec.module == "preview") {
                ensurePreviewCanvasId()
            }
        }
        return result
    }

    /**
     * Ensures [viewModel] has an active [CanvasMode.PREVIEW] canvas so `requestSdkFrame` renders live frames
     * (p2lrt or Cubism) instead of silently skipping a canvas that is still in [CanvasMode.EDIT].
     */
    fun ensurePreviewCanvasId(): String {
        val current = viewModel.state.value
        current.activeWorkspace.canvases.firstOrNull { it.mode == CanvasMode.PREVIEW }?.let { return it.id }
        return if (!_mainWindowVisible.value) {
            viewModel.setCanvasMode(PRIMARY_CANVAS_ID, CanvasMode.PREVIEW)
            PRIMARY_CANVAS_ID
        } else {
            viewModel.addCanvas(CanvasMode.PREVIEW, focus = false)
        }
    }

    override fun closeWindow(windowId: String?, closeAll: Boolean): StageCloseResult {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val closedIds = mutableListOf<String>()
            val targets = when {
                closeAll -> entries.values.filter { it.snapshot.open }.map { it.snapshot.windowId }
                windowId != null -> listOfNotNull(entries[windowId]?.takeIf { it.snapshot.open }?.snapshot?.windowId)
                else -> emptyList()
            }
            for (id in targets) {
                val entry = entries[id] ?: continue
                entries[id] = entry.copy(
                    snapshot = entry.snapshot.copy(
                        open = false,
                        closedBy = "agent",
                        updatedAt = now,
                    ),
                )
                closedIds += id
            }
            if (closedIds.isNotEmpty()) {
                publishWindowsLocked()
            }
            return StageCloseResult(
                closedIds = closedIds,
                openCount = entries.values.count { it.snapshot.open },
            )
        }
    }

    override fun applyPreviewContext(
        pose: Map<String, Float>?,
        resetPose: Boolean,
        camera: StageCameraTarget?,
    ) {
        if (camera == null) return
        val canvasId = ensurePreviewCanvasId()
        val current = viewModel.state.value.activeWorkspace.canvases
            .firstOrNull { it.id == canvasId }
            ?.previewSession?.camera
            ?: TabCamera()
        val next = if (camera.reset) {
            TabCamera(
                zoom = camera.zoom ?: 1f,
                panX = camera.panX ?: 0f,
                panY = camera.panY ?: 0f,
            )
        } else {
            TabCamera(
                zoom = camera.zoom ?: current.zoom,
                panX = camera.panX ?: current.panX,
                panY = camera.panY ?: current.panY,
            )
        }
        viewModel.setCanvasView(next.zoom, next.panX, next.panY, canvasId, mode = CanvasMode.PREVIEW)
    }

    /** Called by UI when the user clicks the window close button. */
    fun dismissWindowByUser(windowId: String) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val entry = entries[windowId] ?: return
            if (!entry.snapshot.open) return
            entries[windowId] = entry.copy(
                snapshot = entry.snapshot.copy(
                    open = false,
                    closedBy = "user",
                    updatedAt = now,
                ),
            )
            publishWindowsLocked()
        }
    }

    /** Called by UI when the user toggles pin (always-on-top) from the stage header. */
    fun toggleAlwaysOnTop(windowId: String) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val entry = entries[windowId] ?: return
            entries[windowId] = entry.copy(
                snapshot = entry.snapshot.copy(
                    alwaysOnTop = !entry.snapshot.alwaysOnTop,
                    updatedAt = now,
                ),
            )
            publishWindowsLocked()
        }
    }

    /** Records actual resized dimensions when the user resizes a stage window manually. */
    fun noteUserResized(windowId: String, width: Int, height: Int) {
        synchronized(lock) {
            val entry = entries[windowId] ?: return
            if (entry.snapshot.width == width && entry.snapshot.height == height) return
            entries[windowId] = entry.copy(
                snapshot = entry.snapshot.copy(
                    width = width.coerceIn(StageModuleCatalog.MIN_WIDTH, StageModuleCatalog.MAX_WIDTH),
                    height = height.coerceIn(StageModuleCatalog.MIN_HEIGHT, StageModuleCatalog.MAX_HEIGHT),
                ),
            )
            publishWindowsLocked()
        }
    }

    fun noteMainWindowFocus(focused: Boolean) {
        _mainWindowFocused.value = focused
    }

    /** Registers the full main editor AWT window so it takes priority as [SkiaGpu.primary]. */
    fun attachMainWindow(window: Window) {
        val previous = synchronized(lock) {
            mainAwtWindow = window
            val prev = primaryOwner
            if (prev === window) return
            primaryOwner = window
            prev
        }
        handoffPrimaryGpu(previous, window)
    }

    /** Releases the main editor AWT window when hidden or replaced, promoting any live GPU stage window. */
    fun detachMainWindow(window: Window) {
        val (wasPrimary, fallback) = synchronized(lock) {
            if (mainAwtWindow === window) mainAwtWindow = null
            val owned = primaryOwner === window
            val next = if (owned) selectBestPrimaryLocked() else null
            if (owned) primaryOwner = next
            owned to next
        }
        if (wasPrimary) {
            handoffPrimaryGpu(window, fallback)
        }
    }

    /** Registers a live companion stage AWT window for potential [SkiaGpu.primary] promotion. */
    fun attachStageWindow(windowId: String, window: Window, moduleId: String) {
        val requiresGpu = StageModuleCatalog.find(moduleId)?.requiresGpu == true
        val promote = synchronized(lock) {
            liveStageAwt[windowId] = LiveStageAwt(window, requiresGpu)
            val current = primaryOwner
            val shouldPromote = mainAwtWindow == null && (
                current == null ||
                    (requiresGpu && liveStageAwt.values.none { it.window === current && it.requiresGpu })
                )
            if (shouldPromote) {
                val prev = current
                primaryOwner = window
                prev to window
            } else {
                null
            }
        }
        if (promote != null) {
            handoffPrimaryGpu(promote.first, promote.second)
        }
    }

    /** Releases a disposed companion stage AWT window and migrates [SkiaGpu.primary] if it owned it. */
    fun detachStageWindow(windowId: String, window: Window) {
        val (wasPrimary, fallback) = synchronized(lock) {
            if (liveStageAwt[windowId]?.window === window) {
                liveStageAwt.remove(windowId)
            }
            val owned = primaryOwner === window
            val next = if (owned) selectBestPrimaryLocked() else null
            if (owned) primaryOwner = next
            owned to next
        }
        if (wasPrimary) {
            handoffPrimaryGpu(window, fallback)
        }
    }

    /** Focuses the main window if visible, otherwise focuses the most recently updated open stage window, or opens main. */
    fun focusActiveOrShowMain() {
        val stageToFocus = synchronized(lock) {
            if (_mainWindowVisible.value) {
                _focusMainRequests.value = tokenCounter.incrementAndGet()
                return
            }
            val openEntry = entries.values
                .filter { it.snapshot.open }
                .maxByOrNull { it.snapshot.updatedAt }
            if (openEntry != null) {
                entries[openEntry.snapshot.windowId] = openEntry.copy(focusToken = tokenCounter.incrementAndGet())
                publishWindowsLocked()
                openEntry.snapshot.windowId
            } else {
                _mainWindowVisible.value = true
                _focusMainRequests.value = tokenCounter.incrementAndGet()
                null
            }
        }
        if (stageToFocus != null) {
            val awt = synchronized(lock) { liveStageAwt[stageToFocus]?.window }
            awt?.let(::raiseAwtWindow)
        }
    }

    private fun selectBestPrimaryLocked(): Window? {
        mainAwtWindow?.takeIf { it.isDisplayable }?.let { return it }
        liveStageAwt.values.firstOrNull { it.requiresGpu && it.window.isDisplayable }?.let { return it.window }
        return liveStageAwt.values.firstOrNull { it.window.isDisplayable }?.window
    }

    private fun handoffPrimaryGpu(previous: Window?, next: Window?) {
        if (previous === next) return
        if (previous == null) {
            next?.let(SkiaGpu::capturePrimary)
            return
        }
        scope.launch {
            viewModel.replacePreviewWindow {
                SkiaGpu.releasePrimary(previous)
                if (next != null && next.isDisplayable) {
                    SkiaGpu.capturePrimary(next)
                }
                true
            }
        }
    }

    private fun publishWindowsLocked() {
        _windows.value = entries.values.toList()
    }

    override fun close() {
        scope.cancel()
        synchronized(lock) {
            liveStageAwt.clear()
            mainAwtWindow = null
            primaryOwner = null
        }
    }

    companion object {
        fun defaultStageModuleTitle(id: String): String = when (id) {
            "preview" -> tr("tab.preview")
            "canvas" -> tr("dock.canvas")
            "hierarchy" -> tr("dock.hierarchy")
            "skeleton" -> tr("dock.skeleton")
            "history" -> tr("dock.history")
            "storage" -> tr("dock.storage")
            "log" -> tr("dock.log")
            "animationEditor" -> tr("dock.animationEditor")
            "logicGraph" -> tr("logicGraph.page.tab")
            "settings" -> tr("dock.settings")
            "layers" -> tr("tab.layers")
            "parameters" -> tr("tab.parameters")
            "tools" -> tr("tab.toolDetails")
            "mesh" -> tr("tab.mesh")
            "inspector" -> tr("tab.inspector")
            "animation" -> tr("tab.animation")
            "physics" -> tr("tab.physics")
            "simulation" -> tr("tab.simulation")
            "interior" -> tr("interior.title")
            "shadow" -> tr("tab.shadow")
            "atlas" -> tr("dock.atlas")
            "texture" -> tr("dock.texture")
            "materials" -> tr("dock.materials")
            else -> id
        }

        internal fun raiseAwtWindow(window: Window) {
            javax.swing.SwingUtilities.invokeLater {
                if (!window.isDisplayable) return@invokeLater
                if (window is java.awt.Frame && (window.extendedState and java.awt.Frame.ICONIFIED) != 0) {
                    window.extendedState = window.extendedState and java.awt.Frame.ICONIFIED.inv()
                }
                window.isVisible = true
                window.toFront()
                window.requestFocus()
                if (window.isAlwaysOnTopSupported && !window.isAlwaysOnTop) {
                    window.isAlwaysOnTop = true
                    window.isAlwaysOnTop = false
                }
            }
        }
    }
}
