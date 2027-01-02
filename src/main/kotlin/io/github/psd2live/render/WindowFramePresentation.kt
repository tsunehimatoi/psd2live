/**
 * Opt-in receipt hook that records GPU completion timestamps after Skiko replays a picture onto the window surface.
 */
package io.github.psd2live.render

import io.github.psd2live.util.PresentationFrame
import io.github.psd2live.util.PresentationMeasurements
import io.github.psd2live.util.runBestEffort
import org.jetbrains.skia.DirectContext
import org.jetbrains.skiko.ExperimentalSkikoApi
import org.jetbrains.skiko.GraphicsApi
import org.jetbrains.skiko.OS
import org.jetbrains.skiko.SkiaLayer
import org.jetbrains.skiko.SkiaLayerAnalytics

/**
 * Opt-in receipt after Skiko replays the recorded picture onto the actual window surface. `onRender` alone
 * only records a picture. The hook wraps Skiko 0.156's `AwtRenderer.deviceAnalytics` (`afterFrameRender`),
 * which `FrameProducer` invokes immediately after `renderer.renderFrame` / `drawFrame` finishes replaying
 * `SkiaLayer.picture`; failure disables measurement and never substitutes a recording timestamp.
 * This does not observe buffer swap/scanout.
 */
@OptIn(ExperimentalSkikoApi::class)
internal class WindowFramePresentation(
    private val layer: SkiaLayer,
    private val renderer: Any,
    private val drawLock: Any?,
    private val context: () -> DirectContext?,
    private val valid: () -> Boolean,
    private val current: (GpuFrame) -> Boolean,
    private val sceneOffset: () -> Pair<Float, Float>?,
) {
    private data class Recording(
        val previousPicture: Any?,
        val frames: MutableList<GpuFrame> = ArrayList(),
        var origins: java.util.IdentityHashMap<GpuFrame, Pair<Float, Float>>? = null,
    )

    @Volatile private var recorded: Recording? = null
    private var recording: Recording? = null
    private var installed: Boolean? = null
    private var originalAnalytics: SkiaLayerAnalytics? = null
    private var originalDeviceAnalytics: SkiaLayerAnalytics.DeviceAnalytics? = null

    fun begin() {
        recorded = null
        if (PresentationMeasurements.onCompleted == null || !install()) return
        val pictureField = SkikoInternals.skiaLayerPictureField ?: return
        recording = Recording(pictureField.get(layer))
        active.set(this)
    }

    fun end(success: Boolean) {
        if (active.get() === this) active.remove()
        recorded = recording?.takeIf { success && it.frames.isNotEmpty() }
        recording = null
    }

    /** Restores Skiko's original `AwtRenderer` analytics hooks when the window closes. */
    fun uninstall() {
        recorded = null
        recording = null
        val origDev = originalDeviceAnalytics
        val origAnalytics = originalAnalytics
        originalDeviceAnalytics = null
        originalAnalytics = null
        installed = null
        if (origDev != null) {
            runBestEffort("WindowFramePresentation.uninstallDeviceAnalytics") {
                SkikoInternals.awtRendererDeviceAnalyticsField?.set(renderer, origDev)
            }
        }
        if (origAnalytics != null) {
            runBestEffort("WindowFramePresentation.uninstallAnalytics") {
                SkikoInternals.awtRendererAnalyticsField?.set(renderer, origAnalytics)
            }
        }
    }

    private fun wrapDeviceAnalytics(delegate: SkiaLayerAnalytics.DeviceAnalytics): SkiaLayerAnalytics.DeviceAnalytics =
        object : SkiaLayerAnalytics.DeviceAnalytics by delegate {
            override fun afterFrameRender() {
                delegate.afterFrameRender()
                onAfterFrameRender()
            }
        }

    private fun install(): Boolean {
        installed?.let { return it }
        installed = runCatching {
            val deviceField = SkikoInternals.awtRendererDeviceAnalyticsField
                ?.takeIf { it.declaringClass.isInstance(renderer) }
                ?: error("AwtRenderer.deviceAnalytics unavailable")
            val analyticsField = SkikoInternals.awtRendererAnalyticsField
                ?.takeIf { it.declaringClass.isInstance(renderer) }
                ?: error("AwtRenderer.analytics unavailable")
            SkikoInternals.skiaLayerPictureField ?: error("SkiaLayer.picture unavailable")
            SkikoInternals.skiaLayerPictureLockField?.get(layer) ?: error("SkiaLayer.pictureLock unavailable")

            val existingDevice = deviceField.get(renderer) as? SkiaLayerAnalytics.DeviceAnalytics
            if (existingDevice != null) {
                originalDeviceAnalytics = existingDevice
                deviceField.set(renderer, wrapDeviceAnalytics(existingDevice))
            } else {
                val existingAnalytics = analyticsField.get(renderer) as? SkiaLayerAnalytics
                    ?: error("AwtRenderer.analytics is null")
                originalAnalytics = existingAnalytics
                analyticsField.set(
                    renderer,
                    object : SkiaLayerAnalytics by existingAnalytics {
                        override fun device(
                            skikoVersion: String,
                            os: OS,
                            api: GraphicsApi,
                            deviceName: String?,
                        ): SkiaLayerAnalytics.DeviceAnalytics {
                            val created = existingAnalytics.device(skikoVersion, os, api, deviceName)
                            originalDeviceAnalytics = created
                            return wrapDeviceAnalytics(created)
                        }
                    },
                )
            }
            true
        }.onFailure { System.err.println("Window presentation measurement unavailable: $it") }.getOrDefault(false)
        return installed == true
    }

    private fun onAfterFrameRender() {
        // Zero-lock fast path when no measured presentation is pending (normal production frames).
        if (recorded == null) return
        val pictureField = SkikoInternals.skiaLayerPictureField ?: return
        val pictureLock = runCatching { SkikoInternals.skiaLayerPictureLockField?.get(layer) }.getOrNull() ?: return
        var completion: WindowPresentationCompletion? = null
        var pixels: (() -> Unit)? = null
        val capture = {
            synchronized(pictureLock) {
                val batch = recorded
                val picture = pictureField.get(layer)
                if (batch != null && picture != null && picture !== batch.previousPicture &&
                    batch === recorded && picture === pictureField.get(layer) && valid()
                ) {
                    runCatching {
                        val skia = context() ?: return@runCatching
                        completion = prepareWindowPresentation(
                            batch.frames.mapNotNull { it.presentation },
                            stillCurrent = { stamp ->
                                valid() && batch === recorded &&
                                    batch.frames.any { it.presentation === stamp && current(it) }
                            },
                            submit = { skia.flush(); skia.submit(true) },
                        )
                        completion?.let { pixels = readWindowPixels(batch, it.completedAtNanos) }
                    }.onFailure { System.err.println("Window presentation receipt failed: $it") }
                    if (batch === recorded) recorded = null
                }
            }
        }
        val lock = drawLock
        if (lock != null) synchronized(lock) { capture() } else capture()
        // Only GPU submission/readback need the replay lock. Receipt observers, pixel validation and
        // PNG/report encoding run after releasing it. Delivery retains the original GPU timestamp.
        try {
            completion?.dispatch()
        } finally {
            pixels?.invoke()
        }
    }

    private fun readWindowPixels(batch: Recording, completedAt: Long): (() -> Unit)? {
        val callback = WindowPixelMeasurements.onReadback ?: return null
        val request = WindowPixelMeasurements.request ?: return null
        val origins = batch.origins ?: return null
        val offset = sceneOffset() ?: error("Window pixel measurement has no scene placement")
        val wanted = batch.frames.distinct().filter {
            it in origins && it.presentation?.camera != null && it.presentation.current && current(it) && request(it.presentation)
        }
        if (wanted.isEmpty()) return null
        val isOpenGl = SkikoInternals.abstractOpenGlRendererClass?.isInstance(renderer) == true
        val surface = SkikoInternals.surfaceOf(renderer)
        val bitmap = if (isOpenGl && surface != null) {
            // GLFrameBatch invokes afterFrameRender() before swapBuffers, so the window backbuffer is directly readable.
            org.jetbrains.skia.Bitmap().also { bmp ->
                try {
                    check(bmp.allocPixels(org.jetbrains.skia.ImageInfo.makeN32Premul(surface.width, surface.height)))
                    check(surface.readPixels(bmp, 0, 0)) { "Actual window surface readback failed" }
                } catch (error: Throwable) {
                    bmp.close()
                    throw error
                }
            }
        } else {
            // Direct3DRenderer / MetalRenderer invoke afterFrameRender() after swap/present, when the swapchain
            // backbuffer is no longer readable on FLIP_DISCARD / CAMetalDrawable. Replay the exact presented
            // SkiaLayer.picture onto a GPU render target on the same live DirectContext and read it back cleanly.
            val skia = context() ?: error("Skiko DirectContext unavailable for pixel readback")
            val holder = SkikoInternals.skiaLayerPictureField?.get(layer) ?: error("Skiko window picture unavailable")
            val picture = SkikoInternals.pictureOf(holder) ?: error("Skiko window picture instance unavailable")
            val w = surface?.width ?: (layer.width * layer.contentScale).toInt().coerceAtLeast(1)
            val h = surface?.height ?: (layer.height * layer.contentScale).toInt().coerceAtLeast(1)
            val info = org.jetbrains.skia.ImageInfo.makeN32Premul(w, h)
            val tempSurface = org.jetbrains.skia.Surface.makeRenderTarget(skia, false, info)
            val bmp = org.jetbrains.skia.Bitmap()
            try {
                tempSurface.canvas.clear(0)
                tempSurface.canvas.drawPicture(picture)
                skia.flush()
                skia.submit(true)
                check(bmp.allocPixels(info))
                check(tempSurface.readPixels(bmp, 0, 0)) { "Window GPU picture readback failed" }
                bmp
            } catch (error: Throwable) {
                bmp.close()
                throw error
            } finally {
                tempSurface.close()
            }
        }
        try {
            val readbacks = wanted.mapNotNull { frame ->
                if (!valid() || batch !== recorded || !current(frame) || frame.presentation?.current != true) return@mapNotNull null
                val origin = origins.getValue(frame)
                WindowSurfaceReadback(frame.presentation, origin.first + offset.first, origin.second + offset.second, completedAt, bitmap)
            }
            return {
                bitmap.use {
                    readbacks.forEach { readback ->
                        if (readback.frame.current) {
                            runCatching { callback(readback) }.onFailure { System.err.println("Window pixel observer failed: $it") }
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            bitmap.close()
            throw error
        }
    }

    companion object {
        private val active = ThreadLocal<WindowFramePresentation>()

        /** Called only after the viewport actually issues drawImage for this exact texture draw. */
        fun consume(frame: GpuFrame, left: Float? = null, top: Float? = null) {
            if (frame.presentation?.measured != true) return
            val batch = active.get()?.recording ?: return
            batch.frames.add(frame)
            if (WindowPixelMeasurements.onReadback != null && left != null && top != null) {
                val origins = batch.origins ?: java.util.IdentityHashMap<GpuFrame, Pair<Float, Float>>().also { batch.origins = it }
                origins[frame] = left to top
            }
        }
    }
}

/** The submission boundary is injectable so overwritten textures and failed GPU waits can be tested without GL. */
internal fun prepareWindowPresentation(
    frames: List<PresentationFrame>,
    stillCurrent: (PresentationFrame) -> Boolean,
    submit: () -> Unit,
    clock: () -> Long = System::nanoTime,
): WindowPresentationCompletion? {
    val consumed = frames.filter { it.measured && stillCurrent(it) }
    if (consumed.isEmpty()) return null
    submit()
    val completedAt = clock()
    return WindowPresentationCompletion(consumed.filter(stillCurrent), completedAt)
}

/** Captured under the replay lock; observers are dispatched only after leaving it. */
internal class WindowPresentationCompletion(private val frames: List<PresentationFrame>, val completedAtNanos: Long) {
    fun dispatch() { frames.forEach { it.gpuCompleted(completedAtNanos) } }
}
