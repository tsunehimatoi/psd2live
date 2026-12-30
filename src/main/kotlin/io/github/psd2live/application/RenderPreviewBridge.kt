package io.github.psd2live.application

import io.github.psd2live.core.PreviewGpuExecutor
import io.github.psd2live.core.PreviewGpuResources
import io.github.psd2live.core.PreviewP2lrtRenderer
import io.github.psd2live.core.PreviewRenderHost
import io.github.psd2live.core.PreviewWindowGpu
import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.render.GpuExecutor
import io.github.psd2live.render.GpuResources
import io.github.psd2live.render.GraphicsSettings
import io.github.psd2live.render.NativeP2lrtRenderer
import io.github.psd2live.render.P2lrtGlRenderer
import io.github.psd2live.render.PrimaryGpuExecutor
import io.github.psd2live.render.SkiaGpu
import io.github.psd2live.render.TargetQuality
import io.github.psd2live.render.WindowGpu
import io.github.psd2live.util.PresentationFrame
import java.awt.image.BufferedImage
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/** Wires concrete `render` GPU facilities into `core.PreviewRenderHost` across OpenGL, Metal, and Direct3D 12. */
internal object RenderPreviewBridge {
    // Values hold WeakReferences to their keys so WeakHashMap entries are actually collectable once a
    // WindowGpu / GpuResources is dropped (a strong value->key closure pins the key forever in WeakHashMap).
    private val wrappedResources = WeakHashMap<GpuResources, PreviewGpuResources>()
    private val wrappedWindows = WeakHashMap<WindowGpu, PreviewWindowGpu>()
    private val activeTurnResources = ThreadLocal<GpuResources?>()

    @Volatile private var installed = false

    fun install() {
        if (installed) return
        installed = true
        PreviewRenderHost.primaryGpuExecutor = { wrapExecutor(PrimaryGpuExecutor()) }
        PreviewRenderHost.gpuUnavailableReason = {
            (SkiaGpu.status.value as? SkiaGpu.Status.Unavailable)?.reason
        }
        PreviewRenderHost.isPrimaryWindowGpu = { gpu ->
            gpu == null || gpu === wrapWindow(SkiaGpu.primary)
        }
        PreviewRenderHost.p2lrtRendererFactory = {
            val activeRes = activeTurnResources.get()
            val nativeDev = activeRes?.nativeGpu
            if (nativeDev != null) {
                val resRef = WeakReference(activeRes)
                val nativeRenderer = NativeP2lrtRenderer(nativeDev, sharedTextures = activeRes.sharedPageTextures()) {
                    resRef.get()?.activeNativeTarget
                }
                object : PreviewP2lrtRenderer {
                    override fun setRig(rig: P2lRuntime.Rig, pages: List<BufferedImage>) =
                        nativeRenderer.setRig(rig, pages)

                    override fun draw(
                        rig: P2lRuntime.Rig,
                        framebuffer: Int,
                        width: Int,
                        height: Int,
                        pixelsPerCanvas: Float,
                        offsetX: Float,
                        offsetY: Float,
                        samples: Int,
                        evalStamp: Long,
                    ) = nativeRenderer.draw(rig, width, height, pixelsPerCanvas, offsetX, offsetY)

                    override fun close() = nativeRenderer.close()
                }
            } else {
                val gl = P2lrtGlRenderer(sharedTextures = activeRes?.sharedPageTextures())
                object : PreviewP2lrtRenderer {
                    override fun setRig(rig: P2lRuntime.Rig, pages: List<BufferedImage>) = gl.setRig(rig, pages)
                    override fun draw(
                        rig: P2lRuntime.Rig,
                        framebuffer: Int,
                        width: Int,
                        height: Int,
                        pixelsPerCanvas: Float,
                        offsetX: Float,
                        offsetY: Float,
                        samples: Int,
                        evalStamp: Long,
                    ) = gl.draw(rig, framebuffer, width, height, pixelsPerCanvas, offsetX, offsetY, samples, evalStamp)

                    override fun close() = gl.close()
                }
            }
        }
    }

    private inline fun <T> withTurnResources(resources: GpuResources, block: () -> T): T {
        val prev = activeTurnResources.get()
        activeTurnResources.set(resources)
        return try {
            block()
        } finally {
            if (prev == null) activeTurnResources.remove() else activeTurnResources.set(prev)
        }
    }

    fun wrapExecutor(executor: GpuExecutor): PreviewGpuExecutor = object : PreviewGpuExecutor {
        override val providesContext: Boolean get() = executor.providesContext
        override fun execute(task: (PreviewGpuResources?) -> Unit): Boolean =
            executor.execute { res ->
                if (res == null) task(null)
                else withTurnResources(res) { task(wrapResources(res)) }
            }
        override fun close() = executor.close()
    }

    fun wrapWindow(window: WindowGpu?): PreviewWindowGpu? = window?.let { gpu ->
        synchronized(wrappedWindows) {
            wrappedWindows.getOrPut(gpu) {
                val ref = WeakReference(gpu)
                object : PreviewWindowGpu {
                    override val insideRenderTurn: Boolean
                        get() = SkiaGpu.currentRenderWindow === ref.get()

                    override fun post(task: (PreviewGpuResources) -> Unit): Boolean {
                        val live = ref.get()?.takeIf { it.valid() } ?: return false
                        live.post { res -> withTurnResources(res) { task(wrapResources(res)) } }
                        return true
                    }
                }
            }
        }
    }

    fun wrapResources(resources: GpuResources): PreviewGpuResources =
        synchronized(wrappedResources) {
            wrappedResources.getOrPut(resources) {
                val ref = WeakReference(resources)
                object : PreviewGpuResources {
                    override val coreProfile: Boolean get() = ref.get()?.coreProfile == true
                    override val compatibilityOpenGl: Boolean get() = ref.get()?.compatibilityOpenGl == true
                    override fun <T : AutoCloseable> service(key: Any, factory: () -> T): T {
                        val live = checkNotNull(ref.get()) { "GPU context disposed" }
                        return withTurnResources(live) { live.service(key, factory) }
                    }
                    override fun closeService(key: Any) { ref.get()?.closeService(key) }
                    override fun release(viewId: String) { ref.get()?.release(viewId) }
                    override fun render(
                        viewId: String,
                        width: Int,
                        height: Int,
                        bottomUp: Boolean,
                        useCanvasAntialiasing: Boolean,
                        presentation: PresentationFrame?,
                        draw: (Int, Int, Int) -> Unit,
                    ): Boolean {
                        val live = ref.get() ?: return false
                        val quality = if (useCanvasAntialiasing) TargetQuality.of(GraphicsSettings.current.canvasAntialiasing) else TargetQuality.NONE
                        return withTurnResources(live) {
                            live.render(viewId, width, height, bottomUp, quality, presentation) { target ->
                                draw(target.framebuffer, target.scale, target.samples)
                            } != null
                        }
                    }
                }
            }
        }
}
