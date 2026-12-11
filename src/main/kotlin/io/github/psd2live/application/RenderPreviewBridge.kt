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
import io.github.psd2live.render.P2lrtGlRenderer
import io.github.psd2live.render.PrimaryGpuExecutor
import io.github.psd2live.render.SkiaGpu
import io.github.psd2live.render.TargetQuality
import io.github.psd2live.render.WindowGpu
import io.github.psd2live.util.PresentationFrame
import java.awt.image.BufferedImage
import java.util.Collections
import java.util.WeakHashMap

/** Wires concrete `render` GPU facilities into `core.PreviewRenderHost`. */
internal object RenderPreviewBridge {
    private val wrappedResources = Collections.synchronizedMap(WeakHashMap<GpuResources, PreviewGpuResources>())
    private val wrappedWindows = Collections.synchronizedMap(WeakHashMap<WindowGpu, PreviewWindowGpu>())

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
            val gl = P2lrtGlRenderer()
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
                ) = gl.draw(rig, framebuffer, width, height, pixelsPerCanvas, offsetX, offsetY, samples)

                override fun close() = gl.close()
            }
        }
    }

    fun wrapExecutor(executor: GpuExecutor): PreviewGpuExecutor = object : PreviewGpuExecutor {
        override val providesContext: Boolean get() = executor.providesContext
        override fun execute(task: (PreviewGpuResources?) -> Unit): Boolean =
            executor.execute { res -> task(res?.let(::wrapResources)) }
        override fun close() = executor.close()
    }

    fun wrapWindow(window: WindowGpu?): PreviewWindowGpu? = window?.let { gpu ->
        wrappedWindows[gpu] ?: object : PreviewWindowGpu {
            override fun post(task: (PreviewGpuResources) -> Unit): Boolean {
                gpu.post { res -> task(wrapResources(res)) }
                return true
            }
        }.also { wrappedWindows[gpu] = it }
    }

    fun wrapResources(resources: GpuResources): PreviewGpuResources =
        wrappedResources[resources] ?: object : PreviewGpuResources {
            override val coreProfile: Boolean get() = resources.coreProfile
            override fun <T : AutoCloseable> service(key: Any, factory: () -> T): T = resources.service(key, factory)
            override fun closeService(key: Any) = resources.closeService(key)
            override fun release(viewId: String) = resources.release(viewId)
            override fun render(
                viewId: String,
                width: Int,
                height: Int,
                bottomUp: Boolean,
                useCanvasAntialiasing: Boolean,
                presentation: PresentationFrame?,
                draw: (Int, Int, Int) -> Unit,
            ): Boolean {
                val quality = if (useCanvasAntialiasing) TargetQuality.of(GraphicsSettings.current.canvasAntialiasing) else TargetQuality.NONE
                return resources.render(viewId, width, height, bottomUp, quality, presentation) { target ->
                    draw(target.framebuffer, target.scale, target.samples)
                } != null
            }
        }.also { wrappedResources[resources] = it }
}
