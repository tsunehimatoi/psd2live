/**
 * Verifies Cubism preview session lifecycle, GPU/native resource ownership,
 * context-loss fallback, and chunked async texture upload superseding.
 */
package io.github.psd2live.core

import io.github.psd2live.document.*
import java.lang.foreign.MemorySegment
import io.github.psd2live.ui.RenderPreviewBridge
import io.github.psd2live.render.GlBinding
import io.github.psd2live.render.GpuResources
import io.github.psd2live.render.WindowGpu
import io.github.psd2live.scenario.Characters
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.jetbrains.skiko.SkiaLayer
import java.lang.reflect.Proxy
import java.util.concurrent.CompletionException
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CubismResourceOwnershipTest {
    @Test fun sameSessionReloadKeepsTheRuntimeAndCloseDrainsBeforeWindowDisposal() = runBlocking {
        val gpu = QueuedGpu()
        val native = FakeNative(gpu)
        val session = native.session()
        session.load(bundle(1), emptyList())
        session.startMotion("Idle", viewId = "first")
        session.startMotion("Idle", viewId = "second")
        gpu.drain()

        session.load(bundle(2), emptyList())
        gpu.drain()
        assertEquals(CubismPreviewReload.Recreate, session.lastAppliedReload)
        assertEquals(listOf(1L, 2L), native.destroyed)
        assertEquals(1, native.initializations)

        val closing = async(start = CoroutineStart.UNDISPATCHED) { session.closeBeforeWindowDisposal() }
        assertFalse(closing.isCompleted)
        session.close()
        gpu.drain()
        closing.await()
        assertEquals(listOf(1L, 2L, 3L, 4L), native.destroyed)
        assertEquals(1, native.shutdowns)
        assertTrue(native.live.isEmpty())
    }

    @Test fun unusedSessionClosesWithoutWaitingForARenderTurn() = runBlocking {
        val gpu = QueuedGpu()
        val native = FakeNative(gpu)
        val session = native.session()
        val sample = session.sampleMotion(bundle(1), emptyList(), "Idle", 1, 30)
        val closing = async(start = CoroutineStart.UNDISPATCHED) { session.closeBeforeWindowDisposal() }
        assertTrue(closing.isCompleted)
        closing.await()
        assertTrue(sample.isCompletedExceptionally, "A queued sample must settle even when its window never renders again")
        gpu.drain()
        assertEquals(0, native.initializations)
        assertEquals(0, native.shutdowns)
    }

    @Test fun plannedWindowReplacementLoadsTheNextLiveModelOnTheNewOwner() = runBlocking {
        val oldGpu = QueuedGpu()
        val replacementGpu = QueuedGpu()
        val native = FakeNative(oldGpu)
        val executors = ArrayDeque(listOf(oldGpu, replacementGpu))
        val statuses = mutableListOf<String?>()
        val sessions = PreviewSessions({}, statuses::add, cubismFactory = { _, status -> native.session(status, executors.removeFirst()) },
            p2lrtAvailable = { false })
        val document = Characters.head(physics = false)
        val model = PSD2LivePipeline().buildPreview(document.source, PipelineConfig(meshOnly = true, generatePhysics = false))
        val initial = sessions.cubism
        sessions.load(model)
        oldGpu.drain()
        SwingUtilities.invokeAndWait {}
        assertEquals(setOf(1L), native.live, statuses.toString())

        val handoff = async(start = CoroutineStart.UNDISPATCHED) {
            initial.closeBeforeWindowDisposal()
            sessions.reopenCubismAfterWindowReplacement()
        }
        assertFalse(handoff.isCompleted)
        assertEquals(initial, sessions.cubism)
        oldGpu.drain()
        handoff.await()

        assertEquals(1, native.shutdowns)
        assertTrue(native.live.isEmpty())
        replacementGpu.drain()
        assertEquals(1, native.initializations, "The new window must wait for the current live model")
        sessions.load(model)
        replacementGpu.drain()
        assertEquals(2, native.initializations)
        assertEquals(setOf(2L), native.live)
        assertEquals(PreviewBackend.CUBISM, sessions.active)

        sessions.close()
        replacementGpu.drain()
        assertEquals(listOf(1L, 2L), native.destroyed)
        assertEquals(2, native.shutdowns)
    }

    @Test fun replacementContextRejectsQueuedSamplesAndFallsBackWithoutTouchingNativeHandles() {
        val gpu = QueuedGpu()
        val native = FakeNative(gpu)
        val sessions = PreviewSessions({}, {}, cubismFactory = { _, status -> native.session(status) },
            p2lrtAvailable = { true })
        sessions.cubism.load(bundle(1), emptyList())
        gpu.drain()

        val queued = sessions.cubism.sampleMotion(bundle(1), emptyList(), "Idle", 1, 30)
        gpu.owner = owner()
        gpu.drain()
        assertTrue(queued.isDone, "A rejected sample must complete")
        assertFailsWith<CompletionException> { queued.join() }.also {
            assertTrue(it.cause?.message.orEmpty().contains("lost its OpenGL context"))
        }
        SwingUtilities.invokeAndWait {}
        assertEquals(PreviewBackend.P2LRT, sessions.active)
        assertEquals(null, sessions.cubism.renderPath)

        sessions.cubism.load(bundle(2), emptyList())
        sessions.close()
        gpu.drain()
        assertEquals(1, native.initializations)
        assertEquals(emptyList(), native.destroyed)
        assertEquals(0, native.shutdowns)
    }

    @Test fun afterContextLossANewSessionCannotClaimTheSameBridge() {
        val gpu = QueuedGpu()
        val native = FakeNative(gpu)
        val first = native.session()
        first.load(bundle(1), emptyList())
        gpu.drain()
        gpu.owner = owner()
        first.close()
        gpu.drain()

        val secondGpu = QueuedGpu()
        val statuses = mutableListOf<String?>()
        val second = native.session(statuses::add, executor = secondGpu)
        second.load(bundle(2), emptyList())
        secondGpu.drain()
        SwingUtilities.invokeAndWait {}
        assertTrue(statuses.any { it.orEmpty().contains("already has an owner") })
        second.close()
        secondGpu.drain()
        assertEquals(1, native.initializations)
        assertEquals(0, native.shutdowns)
        assertEquals(emptyList(), native.destroyed)
    }

    @Test fun bridgeCanBeClaimedAgainOnlyAfterOwnerShutdown() {
        val gpu = QueuedGpu()
        val native = FakeNative(gpu)
        val first = native.session()
        first.load(bundle(1), emptyList())
        gpu.drain()

        val contender = QueuedGpu(gpu.owner)
        val second = native.session(executor = contender)
        second.load(bundle(2), emptyList())
        contender.drain()
        assertEquals(1, native.initializationAttempts)
        assertEquals(1, native.initializations)

        first.close()
        gpu.drain()
        second.load(bundle(2), emptyList())
        contender.drain()
        second.close()
        contender.drain()
        assertEquals(2, native.initializations)
        assertEquals(listOf(1L, 2L), native.destroyed)
        assertEquals(2, native.shutdowns)
    }

    @Test fun destroyFailureDuringRecreateNeverRetriesOldHandlesOrOrphansReplacements() {
        val gpu = QueuedGpu()
        val native = FakeNative(gpu)
        val session = native.session()
        session.load(bundle(1), emptyList())
        session.startMotion("Idle", viewId = "first")
        session.startMotion("Idle", viewId = "second")
        gpu.drain()
        native.throwAfterDestroy = 1L

        session.load(bundle(2), emptyList())
        gpu.drain()
        session.close()
        gpu.drain()
        assertEquals(listOf(1L, 2L, 3L, 4L), native.destroyed)
        assertTrue(native.live.isEmpty())
        assertEquals(1, native.shutdowns)
    }

    @Test fun removedAndRemainingFrameTargetsAreReleasedOnTheirOwnerOnce() {
        val gpu = QueuedGpu()
        val native = FakeNative(gpu)
        val session = native.session()
        session.load(bundle(1), emptyList())
        gpu.drain()
        // There is no real Skia context. The target is registered before the draw fails, with zero GL handles.
        session.render(request)
        session.render(request.copy(viewId = "second"))
        gpu.drain()
        assertEquals(setOf("view", "second"), targets(gpu.owner))
        session.removeView("view")
        session.removeView("view")
        gpu.drain()
        assertEquals(setOf("second"), targets(gpu.owner))
        assertEquals(listOf(1L), native.destroyed)
        session.close()
        session.close()
        gpu.drain()
        assertTrue(targets(gpu.owner).isEmpty())
        assertEquals(listOf(1L, 2L), native.destroyed)
        assertEquals(1, native.shutdowns)
    }

    @Test fun failedOwnerCleanupStillReleasesOtherModelsAndDoesNotHandOffTheRuntime() {
        val gpu = QueuedGpu()
        val native = FakeNative(gpu)
        val session = native.session()
        session.load(bundle(1), emptyList())
        session.startMotion("Idle", viewId = "first")
        session.startMotion("Idle", viewId = "second")
        gpu.drain()
        native.throwAfterDestroy = 1L
        session.close()
        gpu.drain()

        assertEquals(listOf(1L, 2L), native.destroyed)
        assertEquals(1, native.shutdowns)
        val otherGpu = QueuedGpu(gpu.owner)
        val other = native.session(executor = otherGpu)
        other.load(bundle(2), emptyList())
        otherGpu.drain()
        assertEquals(1, native.initializationAttempts)
        other.close()
        otherGpu.drain()
    }

    @Test fun closeInReplacementContextLeavesItsSameNamedFrameTargetAlone() {
        val gpu = QueuedGpu()
        val native = FakeNative(gpu)
        val session = native.session()
        session.load(bundle(1), emptyList())
        gpu.drain()
        session.render(request)
        gpu.drain()
        val previous = gpu.owner
        gpu.owner = owner()
        assertFailsWith<IllegalStateException> {
            gpu.owner.render("view", 16, 16, bottomUp = true) {}
        }

        session.close()
        gpu.drain()
        assertEquals(setOf("view"), targets(previous))
        assertEquals(setOf("view"), targets(gpu.owner))
        assertEquals(emptyList(), native.destroyed)
        assertEquals(0, native.shutdowns)
    }

    @Test fun asyncPrepareStubsTexturesInCreateModelAndChunksRgbaUploadsAcrossTurns() {
        val gpu = QueuedGpu()
        var createBundleSize = 0
        val uploadedPages = mutableListOf<Triple<Int, Int, ByteArray>>()
        val destroyed = mutableListOf<Long>()
        var nextHandle = 0L
        val api = Proxy.newProxyInstance(
            CubismNativeApi::class.java.classLoader, arrayOf(CubismNativeApi::class.java),
        ) { _, method, args ->
            when (method.name) {
                "Live2D_Init" -> 1
                "Live2D_CreateModelFromMemory" -> {
                    createBundleSize = (args[0] as ByteArray).size
                    MemorySegment.ofAddress(++nextHandle)
                }
                "Live2D_ReplaceTexture" -> {
                    val page = args[1] as Int
                    val data = (args[2] as ByteArray).copyOf()
                    val width = args[4] as Int
                    val height = args[5] as Int
                    assertTrue(width > 0 && height > 0, "Expected raw RGBA upload, got PNG ($width x $height)")
                    uploadedPages += Triple(page, width * height * 4, data)
                    1
                }
                "Live2D_DestroyModel" -> { destroyed += (args[0] as MemorySegment).address(); null }
                "Live2D_StartMotion" -> 1
                "Live2D_Shutdown" -> null
                "Live2D_GetParameterCount", "Live2D_CopyParameterValues" -> 0
                else -> null
            }
        } as CubismNativeApi
        val binding = CubismNativeBinding(api, memoryModels = true, textureReplace = true, drawCurrent = true, callerContextModels = true)
        val statuses = java.util.Collections.synchronizedList(mutableListOf<String?>())
        val session = CubismSdkPreviewSession({}, statuses::add, null, { binding }, gpu, asyncPrepare = true)
        try {
            val img0 = java.awt.image.BufferedImage(2, 1, java.awt.image.BufferedImage.TYPE_INT_ARGB).apply {
                setRGB(0, 0, 0x80112233.toInt())
                setRGB(1, 0, 0xFF445566.toInt())
            }
            val img1 = java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_ARGB).apply {
                setRGB(0, 0, 0xCC778899.toInt())
            }
            val fakeLargePng = ByteArray(16_384) { 0x42 }
            val manifest = """{"FileReferences":{"Moc":"model.moc3","Textures":["tex0.png","tex1.png"]}}"""
            val texturedBundle = CubismRuntimeBundle("model.model3.json", listOf(
                CubismRuntimeAsset("model.model3.json", manifest.encodeToByteArray()),
                CubismRuntimeAsset("model.moc3", byteArrayOf(1)),
                CubismRuntimeAsset("tex0.png", fakeLargePng),
                CubismRuntimeAsset("tex1.png", fakeLargePng),
            ))
            session.load(texturedBundle, emptyList(), atlasPages = listOf(img0, img1))
            // Wait deterministically for background prepareExecutor to queue the first GL turn.
            val deadline = System.nanoTime() + 5_000_000_000L
            assertTrue(gpu.awaitPending(5_000L), "Expected background preparation to schedule a GL turn")

            // The initial GL turn may first defer for background RGBA decoding; wait for the turn that creates
            // the model with 1x1 stub PNGs (much smaller than the 32KB real PNGs). It yields before page 0.
            while (createBundleSize == 0 && System.nanoTime() < deadline) {
                if (gpu.pendingCount() > 0) gpu.drainTurnOnEdt() else gpu.awaitPending(50L)
            }
            assertTrue(createBundleSize in 1 until 4_096, "Expected stubbed bundle (<4KB), got $createBundleSize bytes")
            assertEquals(0, uploadedPages.size, "Expected EDT yield between model creation and first texture page")

            // Turn 2: SwingUtilities.invokeLater schedules page 0 upload.
            SwingUtilities.invokeAndWait {}
            gpu.drainTurnOnEdt()
            assertEquals(1, uploadedPages.size, "Expected exactly 1 texture page uploaded per EDT turn")
            assertEquals(0, uploadedPages[0].first)
            assertEquals(listOf(0x11.toByte(), 0x22.toByte(), 0x33.toByte(), 0x80.toByte(),
                0x44.toByte(), 0x55.toByte(), 0x66.toByte(), 0xFF.toByte()), uploadedPages[0].third.toList())

            // Turn 3: page 1 upload completes and marks session ready.
            SwingUtilities.invokeAndWait {}
            gpu.drainTurnOnEdt()
            assertEquals(2, uploadedPages.size)
            assertEquals(1, uploadedPages[1].first)
            assertEquals(listOf(0x77.toByte(), 0x88.toByte(), 0x99.toByte(), 0xCC.toByte()), uploadedPages[1].third.toList())
            SwingUtilities.invokeAndWait {}
            assertEquals("ready", statuses.lastOrNull())
        } finally {
            session.close()
            gpu.drainTurnOnEdt()
        }
        assertEquals(listOf(1L), destroyed)
    }

    @Test fun asyncUploadSupersededAtLastChunkDestroysUncommittedReplacements() {
        val gpu = QueuedGpu()
        val destroyed = java.util.Collections.synchronizedList(mutableListOf<Long>())
        var nextHandle = 0L
        var onReplaceTexture: (() -> Unit)? = null
        val api = Proxy.newProxyInstance(
            CubismNativeApi::class.java.classLoader, arrayOf(CubismNativeApi::class.java),
        ) { _, method, args ->
            when (method.name) {
                "Live2D_Init" -> 1
                "Live2D_CreateModelFromMemory" -> MemorySegment.ofAddress(++nextHandle)
                "Live2D_ReplaceTexture" -> {
                    val trigger = onReplaceTexture
                    onReplaceTexture = null
                    trigger?.invoke()
                    1
                }
                "Live2D_DestroyModel" -> { destroyed += (args[0] as MemorySegment).address(); null }
                "Live2D_StartMotion" -> 1
                "Live2D_Shutdown" -> null
                "Live2D_GetParameterCount", "Live2D_CopyParameterValues" -> 0
                else -> null
            }
        } as CubismNativeApi
        val binding = CubismNativeBinding(api, memoryModels = true, textureReplace = true, drawCurrent = true, callerContextModels = true)
        val created = CubismSdkPreviewSession({}, {}, null, { binding }, gpu, asyncPrepare = true)
        fun bundle(version: Int) = CubismRuntimeBundle("model.model3.json", listOf(
            CubismRuntimeAsset("model.model3.json", """{"FileReferences":{"Moc":"model.moc3","Textures":["tex0.png"]}}""".encodeToByteArray()),
            CubismRuntimeAsset("model.moc3", byteArrayOf(version.toByte())),
            CubismRuntimeAsset("tex0.png", byteArrayOf(1, 2, 3)),
        ))
        fun pump(condition: () -> Boolean) {
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!condition() && System.nanoTime() < deadline) {
                if (gpu.pendingCount() > 0) gpu.drainTurnOnEdt() else gpu.awaitPending(20L)
                SwingUtilities.invokeAndWait {}
            }
            assertTrue(condition(), "Timed out waiting for the async Cubism preview")
        }
        val image = java.awt.image.BufferedImage(2, 2, java.awt.image.BufferedImage.TYPE_INT_ARGB).apply {
            setRGB(0, 0, 0x80112233.toInt())
            setRGB(1, 1, 0xFF445566.toInt())
        }
        try {
            created.load(bundle(1), emptyList(), atlasPages = listOf(image))
            pump { created.lastAppliedReload == CubismPreviewReload.Full }
            assertEquals(1L, nextHandle)
            // Rebuild the live model for a changed moc; supersede that load during its final texture chunk.
            onReplaceTexture = { created.load(bundle(3), emptyList(), atlasPages = listOf(image)) }
            created.load(bundle(2), emptyList(), atlasPages = listOf(image))
            pump { destroyed.contains(2L) }
            assertTrue(2L in destroyed, "The uncommitted replacement model must be destroyed when its upload is superseded")
        } finally {
            created.close()
            val deadline = System.nanoTime() + 5_000_000_000L
            while (gpu.pendingCount() > 0 && System.nanoTime() < deadline) gpu.drain()
        }
    }

    private class QueuedGpu(var owner: GpuResources = owner()) : PreviewGpuExecutor {
        override val providesContext = true
        private val tasks = java.util.concurrent.ConcurrentLinkedDeque<(PreviewGpuResources?) -> Unit>()
        private val arrived = java.util.concurrent.Semaphore(0)
        private var closed = false
        fun pendingCount(): Int = tasks.size
        fun awaitPending(timeoutMs: Long): Boolean =
            tasks.isNotEmpty() || arrived.tryAcquire(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        override fun execute(task: (PreviewGpuResources?) -> Unit): Boolean {
            if (closed) return false
            tasks.addLast(task)
            arrived.release()
            return true
        }
        fun drain() {
            while (tasks.isNotEmpty()) tasks.removeFirst()(RenderPreviewBridge.wrapResources(owner))
        }
        fun drainTurnOnEdt() {
            val turn = Runnable {
                val snapshotCount = tasks.size
                val resources = RenderPreviewBridge.wrapResources(owner)
                repeat(snapshotCount) {
                    val next = tasks.pollFirst() ?: return@Runnable
                    next(resources)
                }
            }
            if (SwingUtilities.isEventDispatchThread()) turn.run()
            else SwingUtilities.invokeAndWait(turn)
        }
        override fun close() { closed = true }
    }

    private class FakeNative(private val gpu: QueuedGpu) {
        val live = linkedSetOf<Long>()
        val destroyed = mutableListOf<Long>()
        var initializationAttempts = 0
        var initializations = 0
        var shutdowns = 0
        var throwAfterDestroy: Long? = null
        private var next = 0L
        private var currentOwner: GpuResources? = null
        private var caller = gpu
        private val api = Proxy.newProxyInstance(
            CubismNativeApi::class.java.classLoader, arrayOf(CubismNativeApi::class.java),
        ) { _, method, arguments ->
            if (method.name != "Live2D_Init") check(currentOwner === caller.owner) { "Native call on the wrong owner" }
            when (method.name) {
                "Live2D_Init" -> {
                    initializationAttempts++
                    check(currentOwner == null)
                    currentOwner = caller.owner
                    initializations++
                    1
                }
                "Live2D_CreateModelFromMemory" -> MemorySegment.ofAddress(++next).also { live += next }
                "Live2D_DestroyModel" -> {
                    val id = (arguments[0] as MemorySegment).address()
                    destroyed += id
                    check(live.remove(id)) { "Model $id destroyed twice" }
                    check(id != throwAfterDestroy) { "Native failure after destroy" }
                }
                "Live2D_StartMotion" -> 1
                "Live2D_Shutdown" -> {
                    check(live.isEmpty())
                    shutdowns++
                    currentOwner = null
                }
                "Live2D_GetParameterCount", "Live2D_CopyParameterValues" -> 0
                else -> null
            }
        } as CubismNativeApi

        private val binding = CubismNativeBinding(api, memoryModels = true, textureReplace = false,
            drawCurrent = true, callerContextModels = true)

        fun session(status: (String?) -> Unit = {}, executor: QueuedGpu = gpu) =
            CubismSdkPreviewSession({}, status, null, { caller = executor; binding }, executor)
    }

    private companion object {
        private class ContextHandlerStub { @Suppress("unused") val context: Any? = null }

        fun owner(): GpuResources {
            val handler = ContextHandlerStub()
            // Never shows an AWT window or makes a context current. It supplies identity and empty target storage.
            return WindowGpu(SkiaLayer(), Any(), GlBinding.Glfw(0L, Thread("test-gl-owner")), handler,
                handler.javaClass.getDeclaredField("context").apply { isAccessible = true }).resources
        }

        fun targets(owner: GpuResources): Set<*> {
            val field = GpuResources::class.java.getDeclaredField("targets").apply { isAccessible = true }
            return (field.get(owner) as Map<*, *>).keys.toSet()
        }

        fun bundle(version: Int) = CubismRuntimeBundle("model.model3.json", listOf(
            CubismRuntimeAsset("model.model3.json", "{}".encodeToByteArray()),
            CubismRuntimeAsset("model.moc3", byteArrayOf(version.toByte())),
        ))

        val request = PreviewRenderRequest(16, 16, 1f, 0f, 0f, 0f, 0f, 0f,
            animationEnabled = false, nativeClock = false, parameterOverrides = emptyMap(), viewId = "view")
    }
}
