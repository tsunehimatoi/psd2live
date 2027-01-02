/** Verifies WindowFramePresentation receipt capture, deferred dispatch clock handling, and invalidation guards. */
package io.github.psd2live.render

import io.github.psd2live.util.PresentationReceipt
import io.github.psd2live.util.PresentationToken
import kotlin.test.*

class WindowFramePresentationTest {
    @Test fun replayOnlyCapturesCompletionAndDispatchPreservesItsClockOutsideTheLock() {
        val lock = Any()
        var held: Boolean? = null
        var receipt: PresentationReceipt? = null
        val token = PresentationToken("r", "s", 10) { held = Thread.holdsLock(lock); receipt = it }.apply { retain("view") }
        val frame = assertNotNull(token.frame("view")).apply { publish() }
        val completion = synchronized(lock) {
            prepareWindowPresentation(listOf(frame), { true }, {}, { 30 }).also { assertNull(receipt) }
        }
        assertNotNull(completion).dispatch()
        assertEquals(false, held)
        assertEquals(30L, assertNotNull(receipt).gpuCompletedAtNanos)
    }

    @Test fun invalidatedCandidateCannotCompleteWhileDeliveryIsDeferred() {
        val receipts = ArrayList<PresentationReceipt>()
        val token = PresentationToken("r", "s", 10, completed = receipts::add).apply { retain("view") }
        val frame = assertNotNull(token.frame("view")).apply { publish() }
        val completion = assertNotNull(prepareWindowPresentation(listOf(frame), { true }, {}, { 30 }))
        token.invalidate()
        completion.dispatch()
        assertTrue(receipts.isEmpty())
    }

    @Test fun overwrittenTextureCannotReceiveTheReplayReceipt() {
        val receipts = ArrayList<PresentationReceipt>()
        val token = PresentationToken("r", "s", 10, completed = receipts::add).apply { retain("view") }
        val first = assertNotNull(token.frame("view")).apply { publish() }
        val second = assertNotNull(token.frame("view")).apply { publish() }
        var submitted = false
        prepareWindowPresentation(listOf(first), { it === second }, { submitted = true }, { 20 })?.dispatch()
        assertFalse(submitted)
        assertTrue(receipts.isEmpty())
        prepareWindowPresentation(listOf(second), { it === second }, { submitted = true }, { 30 })?.dispatch()
        assertTrue(submitted)
        assertEquals(30L, receipts.single().gpuCompletedAtNanos)
    }

    @Test fun failureOrCandidateReplacementDuringGpuWaitCannotComplete() {
        val receipts = ArrayList<PresentationReceipt>()
        val token = PresentationToken("r", "s", 10, completed = receipts::add).apply { retain("view") }
        val frame = assertNotNull(token.frame("view")).apply { publish() }
        assertFailsWith<IllegalStateException> {
            prepareWindowPresentation(listOf(frame), { true }, { error("GPU lost") }, { 20 })?.dispatch()
        }
        assertTrue(receipts.isEmpty())
        prepareWindowPresentation(listOf(frame), { true }, { token.invalidate() }, { 30 })?.dispatch()
        assertTrue(receipts.isEmpty())
    }

    @Test fun textureReplacedWhileWaitingCannotCompleteEvenIfCandidateIsUnchanged() {
        val receipts = ArrayList<PresentationReceipt>()
        val token = PresentationToken("r", "s", 10, completed = receipts::add).apply { retain("view") }
        val frame = assertNotNull(token.frame("view")).apply { publish() }
        var current = frame
        prepareWindowPresentation(listOf(frame), { it === current }, { current = assertNotNull(token.frame("view")) }, { 20 })?.dispatch()
        assertTrue(receipts.isEmpty())
    }

    @Test fun installWrapsAwtRendererAnalyticsAndUninstallRestoresOriginal() {
        val layer = org.jetbrains.skiko.SkiaLayer()
        val renderer = attachTestSkikoRenderer(layer)
        val analyticsField = assertNotNull(SkikoInternals.awtRendererAnalyticsField)
        val deviceField = assertNotNull(SkikoInternals.awtRendererDeviceAnalyticsField)
        val originalAnalytics = analyticsField.get(renderer)
        val originalDeviceAnalytics = assertNotNull(deviceField.get(renderer))
        val prevObserver = io.github.psd2live.util.PresentationMeasurements.onCompleted
        try {
            io.github.psd2live.util.PresentationMeasurements.onCompleted = {}
            // Case 1: deviceAnalytics already initialized (e.g. SoftwareRenderer / Direct3DRenderer).
            val p1 = WindowFramePresentation(
                layer = layer,
                renderer = renderer,
                drawLock = null,
                context = { null },
                valid = { true },
                current = { true },
                sceneOffset = { 0f to 0f },
            )
            p1.begin()
            p1.end(false)
            assertNotSame(originalDeviceAnalytics, deviceField.get(renderer), "install() must wrap AwtRenderer.deviceAnalytics when initialized")
            p1.uninstall()
            assertSame(originalDeviceAnalytics, deviceField.get(renderer), "uninstall() must restore original AwtRenderer.deviceAnalytics")

            // Case 2: deviceAnalytics not yet initialized before first device selection.
            deviceField.set(renderer, null)
            val p2 = WindowFramePresentation(
                layer = layer,
                renderer = renderer,
                drawLock = null,
                context = { null },
                valid = { true },
                current = { true },
                sceneOffset = { 0f to 0f },
            )
            p2.begin()
            p2.end(false)
            assertNotSame(originalAnalytics, analyticsField.get(renderer), "install() must wrap AwtRenderer.analytics when deviceAnalytics is null")
            p2.uninstall()
            assertSame(originalAnalytics, analyticsField.get(renderer), "uninstall() must restore original AwtRenderer.analytics")
        } finally {
            deviceField.set(renderer, originalDeviceAnalytics)
            analyticsField.set(renderer, originalAnalytics)
            io.github.psd2live.util.PresentationMeasurements.onCompleted = prevObserver
        }
    }
}
