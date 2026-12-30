package io.github.psd2live.core

import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.util.PresentationFrame
import java.awt.image.BufferedImage
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/** Neutral target descriptor passed by [PreviewGpuResources.render] into preview draw callbacks. */
internal interface PreviewRenderTarget {
    val framebuffer: Int
    val samples: Int
    val scale: Int
}

/** Neutral context-bound GPU resource port consumed by `core` preview sessions. */
interface PreviewGpuResources {
    val coreProfile: Boolean
    val compatibilityOpenGl: Boolean get() = !coreProfile
    fun <T : AutoCloseable> service(key: Any, factory: () -> T): T
    fun closeService(key: Any)
    fun release(viewId: String)
    fun render(
        viewId: String,
        width: Int,
        height: Int,
        bottomUp: Boolean = false,
        useCanvasAntialiasing: Boolean = false,
        presentation: PresentationFrame? = null,
        draw: (Int, Int, Int) -> Unit,
    ): Boolean
}

/** Neutral executor running preview GPU work on a window context or a dedicated worker thread. */
interface PreviewGpuExecutor : AutoCloseable {
    val providesContext: Boolean
    fun execute(task: (PreviewGpuResources?) -> Unit): Boolean
    override fun close() {}
}

/** Neutral window GPU handle attached to [PreviewRenderRequest]. */
interface PreviewWindowGpu {
    fun post(task: (PreviewGpuResources) -> Unit): Boolean
    /** True while executing inside this window's pre-compositor `drain()` turn on the UI thread. */
    val insideRenderTurn: Boolean get() = false
}

/** Neutral GPU renderer interface for `.p2lrt` and `cubism-host` preview sessions (OpenGL, Metal, Direct3D 12). */
internal interface PreviewP2lrtRenderer : AutoCloseable {
    fun setRig(rig: P2lRuntime.Rig, pages: List<BufferedImage>)
    fun draw(
        rig: P2lRuntime.Rig,
        framebuffer: Int,
        width: Int,
        height: Int,
        pixelsPerCanvas: Float,
        offsetX: Float,
        offsetY: Float,
        samples: Int,
        evalStamp: Long = -1L,
    )
}

internal class ThreadPreviewGpuExecutor(name: String) : PreviewGpuExecutor {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, name).apply { isDaemon = true } }
    override val providesContext: Boolean get() = false

    override fun execute(task: (PreviewGpuResources?) -> Unit): Boolean = try {
        executor.execute { task(null) }
        true
    } catch (_: RejectedExecutionException) {
        false
    }

    override fun close() {
        executor.shutdown()
        runCatching { executor.awaitTermination(2, TimeUnit.SECONDS) }
    }
}

/** Bridges runtime GPU host facilities from `application`/`render` into `core` preview sessions. */
internal object PreviewRenderHost {
    @Volatile var primaryGpuExecutor: () -> PreviewGpuExecutor = { ThreadPreviewGpuExecutor("cubism-sdk-fallback") }
    @Volatile var gpuUnavailableReason: () -> String? = { null }
    @Volatile var isPrimaryWindowGpu: (PreviewWindowGpu?) -> Boolean = { it == null }
    @Volatile var p2lrtRendererFactory: () -> PreviewP2lrtRenderer = {
        error("PreviewRenderHost.p2lrtRendererFactory is not initialized")
    }

    fun threadGpuExecutor(name: String): PreviewGpuExecutor = ThreadPreviewGpuExecutor(name)
}
