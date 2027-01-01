/** Opt-in performance tool measuring workspace history reopen, snapshot, and identity lifecycle costs. */
package io.github.psd2live.tools

import io.github.psd2live.application.HeadlessPresentation
import io.github.psd2live.application.WorkspaceCloseReason
import io.github.psd2live.application.WorkspaceHost
import io.github.psd2live.application.WorkspaceHostPresentation
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.application.WorkspaceProjectStep
import io.github.psd2live.core.RigIrCompiler
import io.github.psd2live.format.compile.document.ContentHash
import io.github.psd2live.history.WorkspaceHistorySelection
import io.github.psd2live.history.WorkspaceHistoryTree
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.ProjectRepository
import io.github.psd2live.project.SyntheticProject
import io.github.psd2live.project.WorkspaceRevisions
import io.github.psd2live.ui.state.*
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

/** Opt-in workspace lifecycle measurements using synthetic fixtures. */
class WorkspaceLifecyclePerfTool {
    @Volatile private var sink: Any? = null
    @TempDir lateinit var temp: Path

    @Test fun profileFullHistoryReopen() = runBlocking<Unit> {
        requireTools()
        val out = output("workspace-lifecycle")
        val fixture = SyntheticProject(temp.resolve("fixture"), layers = 12, size = 64, revisions = 999)
        val sourceHistory = fixture.tree.selections()
        val root = sourceHistory.first()
        var nextId = 0
        val history = WorkspaceHistoryTree(root.snapshot, root.node.revisionId, root.node.snapshotHash,
            clock = { Instant.EPOCH }, newId = { "history-${(nextId++).toString().padStart(5, '0')}" })
        for (selection in sourceHistory.drop(1)) {
            val node = selection.node
            history.commit(history.head().node.id, selection.snapshot, node.revisionId, node.snapshotHash, node.summary, node.actor)
        }
        val mainTip = history.head()
        val fork = history.selections()[499]
        history.checkout(fork.node.id)
        repeat(100) { index ->
            val param = io.github.psd2live.document.scene.SceneParameterNode("HistoryBranch", "Branch parameter $index", 0f, 1f, 0f)
            val document = fork.snapshot.withScene(fork.snapshot.scene.copy(parameters = listOf(param)))
            val revision = WorkspaceRevisions.of(document)
            history.commit(history.head().node.id, document, revision, revision, "Branch edit $index", "user")
        }
        val branchTip = history.head()
        history.checkout(mainTip.node.id)
        val tree = history.state()
        val archive = out.resolve("full-history.psd2live").toPath().toAbsolutePath()
        val repository = ProjectRepository()
        if (setting("PSD2LIVE_HISTORY_REUSE_ARCHIVE", "0") == "1") check(Files.isRegularFile(archive))
        else repository.save(fixture.capture().copy(history = tree), archive)

        val expected = listOf(mainTip, fork, branchTip).associate { selection ->
            val model = WorkspacePreviewBuilder().build(selection.snapshot)
            selection.node.id to ContentHash.of(RigIrCompiler.compile(model))
        }
        val report = StringBuilder("sample,close_ms,retained_reader_ms,extract_ms,read_ms,build_and_install_ms,open_ms,verify_head_and_history_ms\n")
        val samples = setting("PSD2LIVE_HISTORY_SAMPLES", "9").toInt().also { require(it > 0) }
        HeadlessPresentation().use { presentation ->
            val stages = mutableMapOf<WorkspaceProjectStep, Long>()
            val observed = object : WorkspaceHostPresentation<HeadlessPresentation.View> by presentation {
                override fun projectProgress(step: WorkspaceProjectStep, path: Path, fraction: Float) {
                    stages.putIfAbsent(step, System.nanoTime())
                }
            }
            fun openHost(name: String) = WorkspaceHost(observed, temp.resolve(name)).also(presentation::attach)
            var host = openHost("initial")
            try {
                host.openProjectAt(archive, discardUnsaved = true)
                val expectedHistory = host.history()
                assertEquals(tree.selections.map { it.node.id }, expectedHistory.nodes.map { it.id })
                repeat(samples + 2) { index ->
                    val captured = host.captureQueries()
                    val (_, closeMs) = timed {
                        host.prepareClose(WorkspaceCloseReason.SAVED)
                        host.close()
                    }
                    val (_, retainedMs) = timed {
                        assertEquals(expectedHistory, captured.history())
                        assertEquals(mainTip.node.revisionId, captured.snapshot().revisionId)
                    }
                    host = openHost("reopen-$index")
                    stages.clear()
                    val start = System.nanoTime()
                    val opened = host.openProject(archive)
                    val end = System.nanoTime()
                    val (_, verifyMs) = timed {
                        assertEquals(expectedHistory, host.history())
                        assertEquals(mainTip.node.revisionId, opened.revision)
                        assertEquals(expected.getValue(mainTip.node.id), ContentHash.of(RigIrCompiler.compile(opened.model)))
                    }
                    val extracting = stages.getValue(WorkspaceProjectStep.EXTRACTING)
                    val reading = stages.getValue(WorkspaceProjectStep.READING)
                    val building = stages.getValue(WorkspaceProjectStep.BUILDING)
                    fun duration(from: Long, to: Long) = (to - from) / 1e6
                    report.appendLine(String.format(Locale.ROOT, "%d,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,%.3f", index - 1,
                        closeMs, retainedMs, duration(extracting, reading), duration(reading, building), duration(building, end),
                        duration(start, end), verifyMs))
                }
                for (selection in listOf(fork, branchTip, mainTip)) {
                    val result = host.checkoutHistory(selection.node.id, MutationAuthor.USER)
                    assertEquals(selection.node.revisionId, result.revisionId)
                    assertEquals(expected.getValue(selection.node.id), ContentHash.of(RigIrCompiler.compile(requireNotNull(host.captureQueries().hitAreaModel()))))
                }
            } finally {
                host.prepareClose(WorkspaceCloseReason.DISCARDED)
                host.close()
            }
        }
        repository.open(archive).use { reopened ->
            assertEquals(tree.headNodeId, reopened.history.head().node.id)
            val selections = reopened.history.selections()
            assertEquals(tree.selections.map { it.node }, selections.map { it.node })
            selections.forEach { assertEquals(it.node.revisionId, WorkspaceRevisions.of(it.snapshot), it.node.id) }
        }
        out.resolve("history-reopen.csv").writeText(report.toString())
        out.resolve("history-reopen-fixture.txt").writeText(buildString {
            appendLine("nodes=${tree.selections.size} bytes=${Files.size(archive)} warmups=2 samples=$samples")
            listOf(mainTip, fork, branchTip).forEachIndexed { index, selection ->
                appendLine("replay[$index] revision=${selection.node.revisionId} ir=${expected.getValue(selection.node.id)}")
            }
        })
    }

    @Test fun measureSnapshotsAndPresentationIdentity() {
        requireTools()
        val allocation = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
        val report = StringBuilder("Synthetic workspace lifecycle measurements. Baselines reproduce eager snapshot/identity rebuilding.\n")
        fun measure(name: String, repetitions: Int, action: () -> Any?) {
            repeat(20) { sink = action() }
            val thread = Thread.currentThread().threadId()
            val beforeBytes = allocation?.getThreadAllocatedBytes(thread) ?: 0
            val start = System.nanoTime()
            repeat(repetitions) { sink = action() }
            val elapsed = (System.nanoTime() - start) / 1_000_000.0
            val bytes = (allocation?.getThreadAllocatedBytes(thread) ?: beforeBytes) - beforeBytes
            report.appendLine("$name: repetitions=$repetitions milliseconds=$elapsed allocated_bytes=$bytes")
        }
        var id = 0
        val history = WorkspaceHistoryTree(0, "root", "root", newId = { "history-${id++}" })
        repeat(20_000) { history.commit(history.head().node.id, it, "r$it", "r$it", "Edit") }
        measure("history eager baseline", 200) { history.selections().map { WorkspaceHistorySelection(it.node, it.snapshot) } }
        measure("history shared pages", 200) { history.state() }
        val state = PSD2LiveState().let { base -> base.copy(workspaces = (0 until 20).map { index ->
            base.activeWorkspace.copy(id = "workspace-$index", canvases = (0 until 4).map {
                base.activeCanvas.copy(id = "canvas-$it")
            })
        }, activeWorkspaceId = "workspace-0") }
        val identity = state.saveIdentity
        measure("presentation eager identity baseline", 2_000) { WorkspaceDurableProjection.of(state.copy(historyZoom = 2f)) }
        measure("presentation shared identity", 2_000) { state.copy(historyZoom = 2f).also { it.inheritSaveIdentity(state) }.saveIdentity }
        check(sink === identity)
        output("workspace-lifecycle").resolve("performance.txt").writeText(report.toString())
        println(report)
    }
}
