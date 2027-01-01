/**
 * Gated desktop window activation, GPU receipt, pixel readback, and document-edit latency acceptance tool.
 */
package io.github.psd2live.tools

import io.github.psd2live.document.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import io.github.psd2live.application.WorkspaceDocumentCommands
import io.github.psd2live.application.WorkspaceCloseReason
import io.github.psd2live.application.WorkspaceRenderCoordinator
import io.github.psd2live.application.WorkspaceEditObservation
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.application.WorkspaceRuntime
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.core.*
import io.github.psd2live.document.WorkspaceSourceArt
import io.github.psd2live.document.WorkspaceSourceLayer
import io.github.psd2live.document.atlas.AtlasIslandOverride
import io.github.psd2live.document.atlas.AtlasMode
import io.github.psd2live.document.atlas.AtlasPackConfig
import io.github.psd2live.document.atlas.AtlasState
import io.github.psd2live.format.compile.document.ContentHash
import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.ProjectRepository
import io.github.psd2live.project.ProjectSaveCapture
import io.github.psd2live.project.WorkspaceStore
import io.github.psd2live.targets.cubism.Moc3Target
import io.github.psd2live.render.SkiaGpu
import io.github.psd2live.render.WindowPixelMeasurements
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.views.LocalAwtWindow
import io.github.psd2live.ui.views.PSD2LiveApp
import io.github.psd2live.util.PresentationMeasurements
import io.github.psd2live.util.PresentationReceipt
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import io.github.psd2live.document.art.*
import java.io.File
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.ConcurrentHashMap
import javax.swing.SwingUtilities
import kotlin.test.Test

/** Real desktop/VM/viewport/Skiko acceptance, gated and never replaced by offscreen rendering. */
class WindowActivationTool {
    @Test fun smoke() { requireTools(); run(2, benchmark = false) }
    @Test fun verifyWindowPixels() { requireTools(); run(2, benchmark = false, pixels = true) }
    @Test fun verifyDocumentEdits() { requireTools(); run(2, benchmark = false, pixels = true, documentEdits = true) }
    @Test fun measureDocumentEdits() {
        requireTools()
        val samples = setting("PSD2LIVE_WINDOW_SAMPLES", "30").toInt()
        require(samples in 30..1000) { "Document edit measurement requires at least 30 edits" }
        run(samples, benchmark = true, pixels = true, documentEdits = true)
    }

    /** The existing four-layer fixture and desktop command path, with the committed atlas as the endpoint. */
    @Test fun measureDocumentEditsWithoutWindow() = runBlocking<Unit> {
        requireTools()
        val out = output("window-document-edits-without-window")
        val viewModel = edt { PSD2LiveViewModel() }
        val desktop = DesktopWorkspace(viewModel, out.resolve("workspace").toPath())
        try {
            edt { viewModel.attachWorkspace(desktop) }
            val (document, model) = fixture(0)
            edt { viewModel.applySourceImport(viewModel.state.value, document, model, null, "atlas-edit-baseline") }
            desktop.importedPsd(recoverLegacy = false)
            edt { viewModel.leaveStartPage(); viewModel.dismissMeshSplitBatch() }
            val events = mutableListOf<WorkspaceEditObservation.Event>()
            val report = StringBuilder("sample,publish_ms,build_count,build_ms,atlas_layout_ms,atlas_wait_ms\n")
            val warmups = 5
            val samples = 30
            WorkspaceEditObservation.subscribe(events::add).use {
                for (ordinal in 1..warmups + samples) {
                    val operations = replacementOperations(ordinal)
                    val before = desktop.captureTextures()
                    val result = desktop.applyDocumentEdits(before.state, "atlas-edit-$ordinal", operations, MutationAuthor.USER)
                    val publish = checkNotNull(events.last().publication)
                    check(result.applied && result.revisionId == publish.revision && result.state == publish.state)
                    check(publish.edit.startState == before.state && events.first().phase == WorkspaceEditObservation.Phase.STARTED)
                    val builds = events.mapNotNull { it.build }
                    check(builds.size == operations.size && events.none { it.failure != null })
                    val atlas = checkNotNull(desktop.captureQueries().hitAreaModel()).atlas
                    for (tile in 0..3) {
                        val placement = atlas.placementByLayerId.getValue("tile-$tile")
                        val pixel = atlas.pages[placement.page].image.getRGB(placement.x + placement.width / 2, placement.y + placement.height / 2)
                        check(pixel == WindowPixelAudit.color(ordinal, tile)) { "Incorrect committed atlas color at edit $ordinal, tile $tile" }
                    }
                    fun stage(name: String) = builds.sumOf { it.stages[name]?.first ?: 0.0 }
                    val buildMs = builds.sumOf { (it.finishedAtNanos - it.startedAtNanos) / 1e6 }
                    report.appendLine(String.format(Locale.ROOT, "%d,%.3f,%d,%.3f,%.3f,%.3f", ordinal - warmups,
                        (publish.publishedAtNanos - publish.edit.requestedAtNanos) / 1e6, builds.size, buildMs,
                        stage("pipeline: atlas layout"), stage("modifier author: wait for atlas pages")))
                    events.clear()
                }
            }
            check(desktop.history().nodes.size == 1 + warmups + samples)
            out.resolve("report.csv").writeText(report.toString())
        } finally {
            edt { viewModel.close(); desktop.prepareClose(WorkspaceCloseReason.DISCARDED); desktop.close() }
        }
    }

    @Test fun auditBatchAtlasPages() = runBlocking<Unit> {
        requireTools()
        val (document, model) = fixture(0)
        val builder = WorkspacePreviewBuilder()
        val rows = mutableListOf("batch,member,page,canonical_png_sha256")
        var batch = 0
        var member = 0
        val runtime = WorkspaceRuntime<RigPreviewModel>({ builder.build(it) }, rebuildFrom = { next, previous ->
            builder.build(next, previous).also { candidate ->
                member++
                requireNotNull(candidate.modifierAuthorAtlas).pages.forEachIndexed { index, page ->
                    rows += "$batch,$member,$index,${digest(page.png)}"
                }
            }
        })
        try {
            runtime.install(runtime.state.value.state, "atlas-audit", document, model)
            val commands = WorkspaceDocumentCommands(runtime)
            for (ordinal in 1..35) {
                batch = ordinal
                member = 0
                val before = runtime.capture()
                val edits = replacementOperations(ordinal)
                val commit = commands.execute(before.projectId, before.state, "Atlas audit $ordinal", edits, MutationAuthor.USER)
                check(commit.applied && member == edits.size)
            }
            val out = output("atlas-page-audit")
            out.resolve("batch-pages.csv").writeText(rows.joinToString("\n", postfix = "\n"))
            val last = runtime.capture()
            val exported = exportDigests(last.model)
            out.resolve("batch-export.txt").writeText(exported)
            val repository = ProjectRepository()
            val archive = out.resolve("batch.psd2live").toPath().toAbsolutePath()
            repository.save(ProjectSaveCapture(last.projectId, runtime.history(), JsonObject(emptyMap()), null,
                WorkspaceStore(out.resolve("store").toPath()), auxiliary = last.auxiliary), archive)
            runtime.releaseBuildCaches()
            repository.open(archive).use { reopened ->
                val head = reopened.history.head()
                check(head.node.revisionId == last.revision && reopened.history.nodes().size == 36)
                val rebuilt = WorkspacePreviewBuilder().build(head.snapshot)
                try { check(exportDigests(rebuilt) == exported) }
                finally { rebuilt.modifierBuildOwner?.close() }
            }
        } finally { runtime.releaseBuildCaches() }
    }

    @Test fun measureIdenticalAtlasPages() = runBlocking<Unit> {
        requireTools()
        val (document, _) = fixture(0)
        val rows = mutableListOf("sample,build_ms,atlas_layout_ms,atlas_wait_ms,page_slots,page_objects,canonical_png_objects")
        val owners = linkedSetOf<ModifierBuildCacheOwner>()
        val builder = WorkspacePreviewBuilder()
        val out = output("atlas-page-audit")
        val wasRecording = RigBuildProfile.recording
        RigBuildProfile.recording = true
        try {
            for (ordinal in 1..35) {
                val next = document.copy(
                    source = fixtureSource(ordinal, identicalTiles = true),
                    settings = JsonObject(document.settings + ("atlasSize" to JsonPrimitive(2048))),
                    atlas = AtlasState(
                        mode = AtlasMode.AUTO,
                        config = AtlasPackConfig(pageSize = 2048, maxPages = 4),
                        overrides = (0..3).associate { "tile-$it" to AtlasIslandOverride(locked = true) },
                    ),
                ).withIngestedAssets()
                val measurement = RigBuildProfile.measureSuspending(RigBuildProfile.Operation("atlas", "", "", "identical pages", 4, 0)) {
                    builder.build(next)
                }
                val model = measurement.value
                model.modifierBuildOwner?.let(owners::add)
                val pages = requireNotNull(model.modifierAuthorAtlas).pages
                check(pages.size == 4 && pages.all { it.hasCanonicalPng && it.image.width == 2048 })
                check(pages.all { it.png.contentEquals(pages.first().png) })
                val pngs = pages.map { it.png }.distinct()
                rows += String.format(Locale.ROOT, "%d,%.3f,%.3f,%.3f,%d,%d,%d", ordinal - 5, measurement.elapsedMillis,
                    measurement.stages["pipeline: atlas layout"]?.first ?: 0.0,
                    measurement.stages["modifier author: wait for atlas pages"]?.first ?: 0.0,
                    pages.size, pages.distinct().size, pngs.size)
                if (ordinal == 35) out.resolve("identical-export.txt").writeText(exportDigests(model))
            }
            out.resolve("identical-pages.csv").writeText(rows.joinToString("\n", postfix = "\n"))
        } finally {
            RigBuildProfile.recording = wasRecording
            owners.forEach { it.close() }
        }
    }

    private fun digest(bytes: ByteArray) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun exportDigests(model: RigPreviewModel): String {
        val ir = RigIrCompiler.compile(model)
        val bundle = Moc3Target.bundle(ir, PSD2LivePipeline().moc3ExportOptions("atlas-audit", model.config))
        return buildString {
            appendLine("rig-ir ${ContentHash.of(ir)}")
            bundle.files.sortedBy { it.name }.forEach { appendLine("${it.name} ${digest(it.bytes)}") }
        }
    }

    @Test fun measure() {
        requireTools()
        val samples = setting("PSD2LIVE_WINDOW_SAMPLES", "30").toInt()
        require(samples in 30..1000) { "Window measurement requires at least 30 activations" }
        run(samples, benchmark = true)
    }

    private fun run(samples: Int, benchmark: Boolean, pixels: Boolean = false, documentEdits: Boolean = false) = runBlocking {
        val warmups = if (benchmark) 5 else 1
        val out = output(if (documentEdits) { if (benchmark) "window-document-edits-measure" else "window-document-edits" }
            else if (pixels) "window-activation-pixels" else if (benchmark) "window-activation" else "window-activation-smoke")
        val rows = ArrayList<JsonObject>()
        val receipts = WindowReceiptInbox()
        val beforeActivation = ArrayList<JsonObject>()
        val exit = AtomicReference<(() -> Unit)?>()
        val stopped = CompletableDeferred<Unit>()
        val windowReady = CompletableDeferred<java.awt.Window>()
        val environment = linkedMapOf("java" to System.getProperty("java.version"), "os" to System.getProperty("os.name"))
        var vm: PSD2LiveViewModel? = null
        var workspace: DesktopWorkspace? = null
        var failure: String? = null
        var phase = "native_preflight"
        var successful = 0
        var warmedUp = 0
        val timeoutMs = setting("PSD2LIVE_WINDOW_TIMEOUT_SECONDS", "30").toLong().also { require(it in 5..120) } * 1000
        val previousObserver = PresentationMeasurements.onCompleted
        check(previousObserver == null) { "Another presentation measurement is already active" }
        check(WindowPixelMeasurements.request == null && WindowPixelMeasurements.onReadback == null) { "Another window pixel measurement is active" }
        val pixelRequests = ConcurrentHashMap<Long, Int>()
        val editPixelRequests = ConcurrentHashMap<String, Int>()
        val editEvents = java.util.concurrent.ConcurrentLinkedQueue<WorkspaceEditObservation.Event>()
        var editSubscription: AutoCloseable? = null
        val editsEvidence = ArrayList<JsonObject>()
        val pixelResults = Channel<Result<JsonObject>>(Channel.UNLIMITED)
        val pixelEvidence = ArrayList<JsonObject>()
        val observerLocks = AtomicReference<List<Pair<String, Any>>>(emptyList())
        val observerLockChecks = java.util.concurrent.atomic.AtomicInteger()
        val observerLockFailures = java.util.concurrent.ConcurrentLinkedQueue<String>()
        fun observeLocks(callback: String) {
            observerLockChecks.incrementAndGet()
            observerLocks.get().forEach { (name, lock) ->
                if (Thread.holdsLock(lock)) observerLockFailures.add("$callback held $name")
            }
        }
        val audit = WindowActivationAudit()
        val durations = ArrayList<Long>()
        val activationDurations = ArrayList<Long>()
        fun report() {
            out.resolve("report.json").writeText(buildJsonObject {
                put("metric", if (documentEdits) "document_edit_request_to_correct_window_gpu_frame" else "model_activation_capture_to_window_gpu_completion")
                put("benchmark", benchmark); put("requestedSamples", samples); put("successfulSamples", successful)
                put("requestedWarmups", warmups); put("successfulWarmups", warmedUp)
                put("complete", failure == null && warmedUp == warmups && successful == samples)
                put("phase", phase); put("failure", failure?.let(::JsonPrimitive) ?: JsonNull)
                put("backend", "P2LRT")
                put("pixelCorrectnessValidated", pixels && failure == null && pixelEvidence.size == warmups + samples)
                put("pixelReadbackEnabled", pixels); put("screenPresentationMeasured", false)
                put("windowPixelEvidence", JsonArray(pixelEvidence))
                put("documentEditEvidence", JsonArray(editsEvidence))
                putJsonArray("rawEditEvents") { editEvents.forEach { event -> add(buildJsonObject {
                    put("editId", event.editId); put("phase", event.phase.name); put("atNanos", event.atNanos)
                    put("failure", event.failure?.let(::JsonPrimitive) ?: JsonNull)
                    event.publication?.let { put("publication", observationJson(it)) }
                    event.build?.let { put("buildOrdinal", it.operation.correlation!!.ordinal); put("buildCandidateRevision", it.operation.correlation!!.candidateRevision) }
                }) } }
                put("observerLockChecks", observerLockChecks.get())
                putJsonArray("observerLockFailures") { observerLockFailures.forEach { add(it) } }
                if (pixels) put("pixelEndpoint", "actual Skiko window Surface after picture replay and GPU completion, before swap; four 3x3 patches inside the preview viewport")
                put("workload", "four synthetic colored tiles; changing raster revision; no masks, physics or playback")
                put("cacheMode", if (documentEdits) "warm JVM/window; one mounted preview; real public layer_replace_image batches" else "warm JVM/window context; new model and remounted preview view per activation")
                put("fullEditLatencyMeasured", documentEdits && failure == null && editsEvidence.size == warmups + samples)
                put("editStartedAtNanos", JsonNull)
                if (!documentEdits) put("editStartUnavailableReason", "Synthetic prepared-model installation; no end-to-end edit command is measured")
                else put("editStartSource", "per edit: WorkspaceHost.applyDocumentEdits observation before editMutex")
                if (documentEdits) put("measurementInterference", "GPU synchronization is included; pixel readback, validation and PNG encoding follow the GPU endpoint but may perturb subsequent samples")
                put("timeoutMs", timeoutMs)
                putJsonObject("environment") { environment.forEach { (key, value) -> put(key, value) } }
                put("samples", JsonArray(rows))
                put("preActivationReceipts", JsonArray(beforeActivation))
                putJsonArray("rawReceipts") { receipts.raw().forEach { received -> add(buildJsonObject {
                    receiptJson(received.receipt).forEach { (key, value) -> put(key, value) }; put("sequence", received.sequence); put("receivedAtNanos", received.receivedAtNanos)
                }) } }
                if (benchmark && failure == null && successful == samples) {
                    val stats = firstFrameDistribution(durations)
                    putJsonObject("summary") { put("medianMs", stats.medianMs); put("p95Ms", stats.p95Ms); put("maxMs", stats.maxMs) }
                    if (documentEdits) {
                        put("summaryMetric", "document_edit_request_to_correct_window_gpu_frame")
                        val activation = firstFrameDistribution(activationDurations)
                        putJsonObject("activationToGpuSummary") {
                            put("medianMs", activation.medianMs); put("p95Ms", activation.p95Ms); put("maxMs", activation.maxMs)
                        }
                    }
                }
            }.toString())
        }
        try {
            // A local prepared copy avoids coupling a run to another checkout's in-progress native build.
            if (P2lRuntime.locate() == null) {
                val prepared = File("build/tools/window-activation/native/${System.mapLibraryName("p2l_runtime")}")
                if (prepared.isFile) System.setProperty("psd2live.runtime.library", prepared.absolutePath)
            }
            val library = checkNotNull(P2lRuntime.locate()) { "P2LRT native library missing; set PSD2LIVE_RUNTIME (not a skipped acceptance)" }
            environment["nativeLibrary"] = library.canonicalPath
            environment["nativeSha256"] = MessageDigest.getInstance("SHA-256").digest(library.readBytes()).joinToString("") { "%02x".format(it) }
            val runtime = checkNotNull(P2lRuntime.load(library)) { "P2LRT native library ABI is incompatible" }
            environment["nativeAbi"] = runtime.abiVersion.let { "${it ushr 16}.${it and 0xffff}" }
            environment["nativeAbiRequired"] = "${P2lRuntime.ABI_MAJOR}.${P2lRuntime.ABI_MINOR}"
            // These are separate runs: set PSD2LIVE_COMPOSITOR=0 for the non-composited viewport path.
            // GraphicsSettings captures this property on first access, including requestOpenGl().
            System.setProperty("psd2live.compositor", setting("PSD2LIVE_COMPOSITOR", "1").let { (it != "0").toString() })
            environment["compositorRequested"] = System.getProperty("psd2live.compositor")
            SkiaGpu.requestOpenGl()
            val viewModel = edt { PSD2LiveViewModel() }.also { vm = it }
            val desktop = DesktopWorkspace(viewModel, out.resolve("workspace").toPath()).also { workspace = it }
            edt { viewModel.attachWorkspace(desktop); viewModel.selectPreviewBackend(PreviewBackend.P2LRT) }
            PresentationMeasurements.onCompleted = { observeLocks("receipt"); receipts.record(it) }
            if (documentEdits) editSubscription = WorkspaceEditObservation.subscribe { editEvents.add(it) }
            if (pixels) {
                WindowPixelMeasurements.request = { if (documentEdits)
                    it.token.observation?.edit?.startState?.let(editPixelRequests::containsKey) == true
                    else pixelRequests.containsKey(it.token.candidate) }
                WindowPixelMeasurements.onReadback = { readback ->
                    observeLocks("pixels")
                    val stamp = readback.frame
                    val ordinal = if (documentEdits) stamp.token.observation?.edit?.startState?.let(editPixelRequests::remove)
                        else pixelRequests.remove(stamp.token.candidate)
                    ordinal?.let {
                        pixelResults.trySend(runCatching {
                            val imageFile = out.resolve("window-$ordinal.png")
                            org.jetbrains.skia.Image.makeFromBitmap(readback.bitmap).use { image ->
                                checkNotNull(image.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)).use { imageFile.writeBytes(it.bytes) }
                            }
                            val camera = checkNotNull(stamp.camera)
                            val patches = WindowPixelAudit.verify(ordinal, camera, readback.viewportLeft, readback.viewportTop,
                                readback.bitmap.width, readback.bitmap.height, readback.bitmap::getColor)
                            buildJsonObject {
                                put("ordinal", ordinal); put("revision", stamp.token.revision); put("state", stamp.token.state)
                                put("candidate", stamp.token.candidate); put("viewId", stamp.viewId)
                                stamp.token.observation?.let { put("editObservation", observationJson(it)) }
                                put("gpuCompletedAtNanos", readback.gpuCompletedAtNanos); put("image", imageFile.canonicalPath)
                                put("windowWidth", readback.bitmap.width); put("windowHeight", readback.bitmap.height)
                                put("viewportLeft", readback.viewportLeft); put("viewportTop", readback.viewportTop)
                                put("viewportWidth", camera.width); put("viewportHeight", camera.height)
                                put("scale", camera.scale); put("offsetX", camera.offsetX); put("offsetY", camera.offsetY)
                                put("patches", patches)
                            }
                        })
                    }
                }
            }
            phase = "window_startup"
            Thread({
                try {
                    application(exitProcessOnExit = false) {
                        exit.set { exitApplication() }
                        Window(onCloseRequest = ::exitApplication,
                            state = rememberWindowState(size = DpSize(1200.dp, 800.dp)), title = "Window activation acceptance") {
                            LaunchedEffect(Unit) { windowReady.complete(window) }
                            CompositionLocalProvider(LocalAwtWindow provides window) { PSD2LiveApp(viewModel, window = window) }
                        }
                    }
                    stopped.complete(Unit)
                } catch (error: Throwable) { windowReady.completeExceptionally(error); stopped.completeExceptionally(error) }
            }, "window-activation-tool").apply { isDaemon = true; start() }
            val window = withTimeout(60_000) { windowReady.await() }
            val gpu = withTimeout(30_000) { SkiaGpu.status.first { it !is SkiaGpu.Status.Starting } }
            check(gpu is SkiaGpu.Status.Ready) { "Window has no usable OpenGL context: $gpu" }
            environment["gpu"] = gpu.description
            environment["display"] = edt { window.graphicsConfiguration.device.displayMode.let { "${it.width}x${it.height}@${it.refreshRate}" } }
            // No private method drives rendering. This reflection only reads the production activation token and
            // exercises its public coordinator rejection; changing its shape makes the tool fail closed.
            val coordinator = PSD2LiveViewModel::class.java.getDeclaredField("renderCoordinator").run {
                isAccessible = true; get(viewModel) as WorkspaceRenderCoordinator
            }
            val coordinatorLock = WorkspaceRenderCoordinator::class.java.getDeclaredField("lock").run { isAccessible = true; get(coordinator) }
            val windowGpu = checkNotNull(SkiaGpu.primary)
            val layer = windowGpu.javaClass.getDeclaredField("layer").run { isAccessible = true; get(windowGpu) }
            val pictureLock = org.jetbrains.skiko.SkiaLayer::class.java.getDeclaredField("pictureLock").run { isAccessible = true; get(layer) }
            observerLocks.set(listOf("coordinator" to coordinatorLock, "picture" to pictureLock))
            val revisions = HashSet<String>()
            val states = HashSet<String>()
            var previousFrame: PreviewFrame? = null
            if (documentEdits) {
                // Install/warm the fixture before the measured edit entry. Only this setup explicitly activates it.
                val (document, model) = fixture(0)
                val started = System.nanoTime()
                edt { viewModel.applySourceImport(viewModel.state.value, document, model, null, "window-edit-baseline") }
                withTimeout(60_000) { desktop.importedPsd(recoverLegacy = false) }
                val baseline = edt {
                    viewModel.leaveStartPage(); viewModel.dismissMeshSplitBatch()
                    val canvasId = viewModel.state.value.activeCanvas.id
                    viewModel.state.value.activeWorkspace.canvases.filter { it.id != canvasId }
                        .forEach { viewModel.setCanvasMode(it.id, CanvasMode.EDIT) }
                    viewModel.setCanvasMode(canvasId, CanvasMode.PREVIEW); viewModel.setAnimationEnabled(false)
                    val captured = desktop.captureTextures()
                    viewModel.refreshWorkspaceRenderer(model)
                    val token = checkNotNull(coordinator.presentation)
                    check(token.observation == null)
                    audit.expect(token, captured.revision, captured.state,
                        viewModel.canvasRenderKey(canvasId, CanvasMode.PREVIEW), started)
                }
                audit.accept(baseline, withTimeout(timeoutMs) { receipts.receive().receipt })
                previousFrame = withTimeout(timeoutMs) { viewModel.sdkFrameFor(baseline.viewId).first { it?.presentation?.token?.candidate == baseline.candidate } }
            }
            for (ordinal in 1..warmups + samples) {
                val index = ordinal - warmups
                phase = if (index <= 0) "warmup_$ordinal" else "sample_$index"
                var publication: io.github.psd2live.util.WorkspacePublishedObservation? = null
                val activation = if (documentEdits) {
                    val operations = replacementOperations(ordinal) // Encode known inputs before the real request.
                    val before = desktop.captureTextures()
                    check(receipts.extra() == null) { "Unexpected receipt before public edit" }
                    val retired = edt { checkNotNull(coordinator.presentation).also(audit::supersede) }
                    editPixelRequests[before.state] = ordinal
                    val requested = System.nanoTime()
                    val result = withTimeout(60_000) { desktop.applyDocumentEdits(before.state, "window-pixels-$ordinal", operations, MutationAuthor.USER) }
                    check(result.applied)
                    // No tool refresh/load here: WorkspaceHost.modelPublished activates the committed model.
                    edt {
                        val captured = desktop.captureTextures()
                        check(result.revisionId == captured.revision && result.state == captured.state)
                        check(revisions.add(captured.revision) && states.add(captured.state))
                        val wanted = checkNotNull(coordinator.presentation)
                        publication = checkNotNull(wanted.observation) { "Published edit lost its renderer observation" }
                        check(publication!!.edit.startState == before.state && publication!!.edit.startRevision == before.revision)
                        check(publication!!.edit.requestedAtNanos >= requested)
                        val key = viewModel.canvasRenderKey(viewModel.state.value.activeCanvas.id, CanvasMode.PREVIEW)
                        val old = checkNotNull(previousFrame).copy(viewId = key)
                        val streamBefore = coordinator.frameFor(key).value
                        check(!coordinator.publish(old)); viewModel.acceptSdkFrame(old)
                        check(coordinator.frameFor(key).value === streamBefore)
                        Triple(audit.expect(wanted, captured.revision, captured.state, key, requested), retired.candidate, true)
                    }
                } else {
                    val (document, model) = fixture(ordinal) // Preparation is outside activation timing.
                    val installStarted = System.nanoTime()
                    edt { viewModel.applySourceImport(viewModel.state.value, document, model, null, "window-activation-$ordinal") }
                    withTimeout(60_000) { desktop.importedPsd(recoverLegacy = false) }
                    edt {
                        viewModel.leaveStartPage()
                        viewModel.dismissMeshSplitBatch()
                        val canvasId = viewModel.state.value.activeCanvas.id
                        viewModel.state.value.activeWorkspace.canvases.filter { it.id != canvasId }
                            .forEach { viewModel.setCanvasMode(it.id, CanvasMode.EDIT) }
                        viewModel.setCanvasMode(canvasId, CanvasMode.PREVIEW)
                        viewModel.setAnimationEnabled(false)
                        val captured = desktop.captureTextures()
                        check(revisions.add(captured.revision) && states.add(captured.state)) { "Synthetic installation did not create a distinct revision/state" }
                        val boundary = receipts.beforeActivation()
                        boundary.received.forEach { received ->
                            // Never archive a known superseded candidate, even if it arrived before this later cut.
                            audit.archiveBeforeActivation(received, boundary.atNanos)
                            beforeActivation += buildJsonObject {
                                receiptJson(received.receipt).forEach { (key, value) -> put(key, value) }; put("sequence", received.sequence)
                                put("receivedAtNanos", received.receivedAtNanos); put("boundaryAtNanos", boundary.atNanos)
                                put("beforeOrdinal", ordinal)
                            }
                        }
                        // Retire the previously active token too, not only the throwaway token below. Its later
                        // deliveries must not be archived at a subsequent sample's boundary under another view ID.
                        coordinator.presentation?.let(audit::supersede)
                        viewModel.refreshWorkspaceRenderer(model)
                        val superseded = checkNotNull(coordinator.presentation)
                        audit.supersede(superseded)
                        // Same EDT turn: queued native work may coalesce, but an obsolete activation must never complete.
                        viewModel.refreshWorkspaceRenderer(model)
                        val wanted = checkNotNull(coordinator.presentation)
                        check(wanted !== superseded)
                        if (pixels) pixelRequests[wanted.candidate] = ordinal
                        val key = viewModel.canvasRenderKey(viewModel.state.value.activeCanvas.id, CanvasMode.PREVIEW)
                        val rejected = previousFrame?.let { old ->
                            val stale = old.copy(viewId = key)
                            val before = coordinator.frameFor(key).value
                            check(!coordinator.publish(stale)) { "Coordinator accepted an obsolete candidate" }
                            viewModel.acceptSdkFrame(stale)
                            check(coordinator.frameFor(key).value === before) { "VM accepted an obsolete frame" }
                            true
                        } ?: false
                        Triple(audit.expect(wanted, captured.revision, captured.state, key, installStarted), superseded.candidate, rejected)
                    }
                }
                val expected = activation.first
                val receipt = withTimeoutOrNull(timeoutMs) { receipts.receive().receipt }
                if (receipt == null) {
                    if (index > 0) rows += row(index, expected, activation.second, activation.third, "timeout_no_window_receipt", null)
                    report()
                    error("No window GPU receipt for candidate ${expected.candidate} within ${timeoutMs}ms; status=${viewModel.state.value.sdkStatus}")
                }
                val nanos = try { audit.accept(expected, receipt) } catch (error: Throwable) {
                    rows += row(index, expected, activation.second, activation.third, "identity_rejected", receipt)
                    throw error
                }
                if (pixels) {
                    val evidence = withTimeout(timeoutMs) { pixelResults.receive() }.getOrThrow()
                    for ((key, value) in mapOf("revision" to receipt.revision, "state" to receipt.state,
                        "candidate" to receipt.candidate.toString(), "viewId" to receipt.viewId,
                        "gpuCompletedAtNanos" to receipt.gpuCompletedAtNanos.toString())) {
                        check(evidence.getValue(key).jsonPrimitive.content == value) { "Window pixels and receipt differ: $key" }
                    }
                    pixelEvidence += evidence
                }
                publication?.let { adopted ->
                    check(receipt.observation == adopted) { "Receipt lost or replaced committed edit identity" }
                    check(pixelEvidence.last().getValue("editObservation") == observationJson(adopted))
                    editsEvidence += verifyEditEvents(adopted, receipt, editEvents.filter { it.editId == adopted.edit.editId })
                }
                previousFrame = withTimeout(timeoutMs) { viewModel.sdkFrameFor(expected.viewId).first { it?.presentation?.token?.candidate == expected.candidate } }
                check(previousFrame?.backend == PreviewBackend.P2LRT) { "Requested P2LRT but another backend delivered the frame" }
                environment["gpu"] = SkiaGpu.primary?.description ?: gpu.description
                val compositor = edt {
                    val windowGpu = checkNotNull(SkiaGpu.primary)
                    windowGpu.composited.value to windowGpu.compositorFrames
                }
                val requestedCompositor = environment["compositorRequested"] == "true"
                check(compositor.first == requestedCompositor && (!requestedCompositor || compositor.second.first > 0)) {
                    "Requested compositor=$requestedCompositor but observed active=${compositor.first}, frames=${compositor.second}"
                }
                environment["compositorActive"] = compositor.first.toString()
                environment["composedFrames"] = compositor.second.first.toString()
                environment["pictureReplayFrames"] = compositor.second.second.toString()
                if (index > 0) {
                    check(activation.third) { "Missing stale-frame rejection evidence" }
                    rows += row(index, expected, activation.second, activation.third, "accepted", receipt)
                    activationDurations += nanos
                    durations += if (documentEdits) windowDocumentEditDuration(receipt) else nanos
                    successful++
                    report()
                } else { warmedUp++; report() }
            }
            // Drain already delivered extras: duplicates/late obsolete callbacks cannot silently pass.
            check(receipts.extra() == null) { "Unexpected extra window receipt" }
            check(observerLockChecks.get() >= warmups + samples && observerLockFailures.isEmpty()) {
                "Observers ran under rendering/publication locks: $observerLockFailures"
            }
            phase = "complete"
        } catch (error: Throwable) {
            failure = "${error.javaClass.name}: ${error.message}"
            throw error
        } finally {
            PresentationMeasurements.onCompleted = previousObserver
            editSubscription?.close()
            if (pixels) { WindowPixelMeasurements.request = null; WindowPixelMeasurements.onReadback = null }
            // Coroutine timeouts and event delivery replace polling/sleeps. Closing still runs if the EDT is busy.
            SwingUtilities.invokeLater {
                runCatching { vm?.close() }
                runCatching { workspace?.prepareClose(WorkspaceCloseReason.DISCARDED); workspace?.close() }
                exit.get()?.invoke()
            }
            if (exit.get() != null) withContext(NonCancellable) {
                if (withTimeoutOrNull(10_000) { stopped.await(); true } != true) failure = failure ?: "Window shutdown timed out"
            }
            if (failure == null && receipts.extra() != null) failure = "Unexpected late window receipt during shutdown"
            report()
        }
        check(failure == null && warmedUp == warmups && successful == samples) { failure ?: "Incomplete window acceptance" }
    }

    private suspend fun <T> edt(action: () -> T): T = withTimeout(30_000) {
        suspendCancellableCoroutine { continuation ->
            SwingUtilities.invokeLater { if (continuation.isActive) continuation.resumeWith(runCatching(action)) }
        }
    }

    private fun fixtureSource(index: Int, identicalTiles: Boolean = false) = WorkspaceSourceArt(64, 64, List(4) { tile ->
            val color = WindowPixelAudit.color(index, if (identicalTiles) 0 else tile)
            val rgba = ByteArray(24 * 24 * 4) { offset -> (color ushr when (offset % 4) { 0 -> 16; 1 -> 8; 2 -> 0; else -> 24 }).toByte() }
            WorkspaceSourceLayer(LayerId("tile-$tile"), "Tile $tile", "", SourceLayerKind.Raster, true, tile,
                LayerBounds(tile % 2 * 32 + 4, tile / 2 * 32 + 4, 24, 24), 1f, false, LayerBlend.Normal,
                ChannelMask.ALL, LayerRaster(24, 24, rgba), null, null, false)
        }, emptyList())

    private fun fixture(index: Int): Pair<WorkspaceDocument, RigPreviewModel> {
        val source = fixtureSource(index)
        val model = PSD2LivePipeline().apply { deferRuntimeBundles = true }.buildRawMeshExport(source,
            PipelineConfig(meshOnly = true, generatePhysics = false, exportMotions = false, exportMoc3 = false, atlasSize = 512))
        check(model.rig.puppet.drawables.isNotEmpty())
        return WorkspaceDocument(source, emptyMap(), emptyMap(), emptyMap(), model.config.rigEdits,
            settings = buildJsonObject { put("meshOnly", true); put("generatePhysics", false) }).withIngestedAssets() to model
    }

    private fun row(index: Int, expected: WindowActivationAudit.Expected, superseded: Long, rejected: Boolean,
                    status: String, receipt: PresentationReceipt?) = buildJsonObject {
        put("index", index); put("status", status); put("revision", expected.revision); put("state", expected.state)
        put("candidate", expected.candidate); put("viewId", expected.viewId); put("supersededCandidate", superseded)
        put("staleFrameRejected", rejected)
        put(if (receipt?.observation == null) "syntheticInstallStartedAtNanos" else "toolInvokedAtNanos", expected.installStartedAtNanos)
        put("activationCapturedAtNanos", expected.capturedAtNanos); put("editStartedAtNanos", JsonNull)
        put("gpuCompletedAtNanos", receipt?.gpuCompletedAtNanos?.let(::JsonPrimitive) ?: JsonNull)
        receipt?.observation?.let {
            put("editObservation", observationJson(it)); put("editStartedAtNanos", it.edit.requestedAtNanos)
            put("editToCorrectWindowGpuNs", windowDocumentEditDuration(receipt))
        }
        put("activationToGpuNs", receipt?.let { JsonPrimitive(it.gpuCompletedAtNanos - expected.capturedAtNanos) } ?: JsonNull)
    }

    private fun receiptJson(receipt: PresentationReceipt) = buildJsonObject {
        put("revision", receipt.revision); put("state", receipt.state); put("candidate", receipt.candidate)
        put("viewId", receipt.viewId); put("capturedAtNanos", receipt.capturedAtNanos); put("gpuCompletedAtNanos", receipt.gpuCompletedAtNanos)
        receipt.observation?.let { put("editObservation", observationJson(it)) }
    }

    private fun replacementOperations(ordinal: Int) = (0..3).map { tile ->
        val image = java.awt.image.BufferedImage(24, 24, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until 24) for (x in 0 until 24) image.setRGB(x, y, WindowPixelAudit.color(ordinal, tile))
        val bytes = java.io.ByteArrayOutputStream().use { out -> check(javax.imageio.ImageIO.write(image, "png", out)); out.toByteArray() }
        WorkspaceDocumentOperation("layer_replace_image", buildJsonObject {
            put("layer_id", "tile-$tile"); put("png_base64", java.util.Base64.getEncoder().encodeToString(bytes)); put("rebuild_mesh", false)
        })
    }

    private fun observationJson(stamp: io.github.psd2live.util.WorkspacePublishedObservation) = buildJsonObject {
        put("editId", stamp.edit.editId); put("operation", stamp.edit.operation); put("projectId", stamp.edit.projectId)
        put("loadingIdentity", stamp.edit.loadingIdentity); put("startState", stamp.edit.startState); put("startRevision", stamp.edit.startRevision)
        put("requestedAtNanos", stamp.edit.requestedAtNanos); put("publishedAtNanos", stamp.publishedAtNanos)
        put("publishedState", stamp.state); put("publishedRevision", stamp.revision)
        put("buildOrdinal", stamp.build?.ordinal?.let(::JsonPrimitive) ?: JsonNull)
        put("buildCandidateRevision", stamp.build?.candidateRevision?.let(::JsonPrimitive) ?: JsonNull)
    }

    private fun verifyEditEvents(stamp: io.github.psd2live.util.WorkspacePublishedObservation, receipt: PresentationReceipt,
                                 events: List<WorkspaceEditObservation.Event>) = buildJsonObject {
        val builds = events.mapNotNull { it.build }
        check(events.first().phase == WorkspaceEditObservation.Phase.STARTED && events.last().phase == WorkspaceEditObservation.Phase.PUBLISHED)
        check(events.last().publication == stamp && events.all { it.failure == null && it.edit == stamp.edit })
        check(builds.isNotEmpty() && builds.last().operation.correlation == stamp.build)
        // Candidate preparation may adopt a normalized document at CAS; keep both revisions, never equate them.
        check(stamp.publishedAtNanos <= receipt.capturedAtNanos && receipt.capturedAtNanos <= receipt.gpuCompletedAtNanos)
        put("observation", observationJson(stamp)); put("activationCandidate", receipt.candidate)
        put("gpuCompletedAtNanos", receipt.gpuCompletedAtNanos); put("editToCorrectWindowGpuNs", windowDocumentEditDuration(receipt))
        putJsonArray("builds") { builds.forEachIndexed { index, build ->
            check(build.operation.correlation?.ordinal == index + 1)
            check(stamp.edit.requestedAtNanos <= build.startedAtNanos && build.startedAtNanos <= build.finishedAtNanos && build.finishedAtNanos <= stamp.publishedAtNanos)
            add(buildJsonObject {
                put("ordinal", index + 1); put("candidateRevision", build.operation.correlation!!.candidateRevision)
                put("startedAtNanos", build.startedAtNanos); put("finishedAtNanos", build.finishedAtNanos)
                putJsonObject("stages") { build.stages.forEach { (name, stage) -> putJsonObject(name) { put("millis", stage.first); put("calls", stage.second) } } }
            })
        } }
    }
}
