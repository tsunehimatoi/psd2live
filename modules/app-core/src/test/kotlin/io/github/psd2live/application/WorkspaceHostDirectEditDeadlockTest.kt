/**
 * Verifies that `WorkspaceHost.submitDirectEdit`, `captureForMutation`,
 * and `discardEditorQueues` avoid AB-BA deadlocks and preserve queue ordering.
 */
package io.github.psd2live.application

import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.SyntheticProject
import io.github.psd2live.project.WorkspaceDocument
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WorkspaceHostDirectEditDeadlockTest {
    @TempDir
    lateinit var temp: Path

    companion object {
        private val sharedDocument: WorkspaceDocument by lazy {
            val root = Files.createTempDirectory("direct-edit-deadlock-shared-")
            root.toFile().deleteOnExit()
            SyntheticProject(root.resolve("source"), 1, 8, 1).tree.head().snapshot
        }
    }

    private fun withInstalledHost(
        storeName: String,
        body: suspend (WorkspaceHost<HeadlessPresentation.View>) -> Unit,
    ) = runBlocking {
        HeadlessPresentation().use { presentation ->
            WorkspaceHost(presentation, storeRoot = temp.resolve(storeName)).use { host ->
                presentation.attach(host)
                val model = host.previewBuilder.build(sharedDocument)
                host.runtime.install(
                    expectedState = host.runtime.state.value.state,
                    projectId = "direct-edit-test-proj",
                    document = sharedDocument,
                    model = model,
                    discardUnsaved = true,
                )
                body(host)
            }
        }
    }

    @Test
    fun submitDirectEditWhileEditMutexHeldDoesNotDeadlockCaptureForMutationOrAwaitEditorDrafts() =
        withInstalledHost("ab-ba-deadlock") { host ->
            val initial = host.runtime.capture()
            val executionOrder = Collections.synchronizedList(mutableListOf<Int>())

            withTimeout(10_000) {
                host.editMutex.withLock {
                    // Submit two direct edits while another host operation already owns editMutex.
                    // Previously, the background coroutine blocked on editMutex while captureForMutation()
                    // joined that coroutine while holding editMutex -> permanent AB-BA deadlock.
                    val edit1 = host.submitDirectEdit(
                        projectId = initial.projectId,
                        state = initial.state,
                        editorDraft = WorkspaceEditorDraft(initial.document),
                        summary = "Direct edit 1",
                        author = MutationAuthor.USER,
                    ) { before, _, _, _ ->
                        executionOrder.add(1)
                        before.copy(
                            document = before.document.copy(
                                settings = JsonObject(before.document.settings + ("texturePadding" to buildJsonObject { put("v", 7) }.getValue("v"))),
                            ),
                        )
                    }
                    val edit2 = host.submitDirectEdit(
                        projectId = initial.projectId,
                        state = initial.state,
                        editorDraft = WorkspaceEditorDraft(initial.document),
                        summary = "Direct edit 2",
                        author = MutationAuthor.USER,
                    ) { before, _, _, _ ->
                        executionOrder.add(2)
                        before.copy(
                            document = before.document.copy(
                                settings = JsonObject(before.document.settings + ("alphaThreshold" to buildJsonObject { put("v", 42) }.getValue("v"))),
                            ),
                        )
                    }

                    // Both captureForMutation() and awaitEditorDrafts() must settle pending direct edits
                    // without deadlocking when invoked while holding editMutex.
                    val settled = host.captureForMutation()
                    host.awaitEditorDrafts()

                    assertTrue(edit1.await().applied)
                    assertTrue(edit2.await().applied)
                    assertEquals(listOf(1, 2), executionOrder.toList())
                    assertEquals(7, settled.document.settings.getValue("texturePadding").jsonPrimitive.int)
                    assertEquals(42, settled.document.settings.getValue("alphaThreshold").jsonPrimitive.int)
                }
            }
        }

    @Test
    fun concurrentHostMutationAndDirectEditsCompleteWithoutDeadlockAndPreserveSubmissionOrder() =
        withInstalledHost("concurrent-race") { host ->
            val initial = host.runtime.capture()
            val edit1Entered = CompletableDeferred<Unit>()
            val releaseEdit1 = CompletableDeferred<Unit>()
            val executionOrder = Collections.synchronizedList(mutableListOf<Int>())

            withTimeout(10_000) {
                val edit1 = host.submitDirectEdit(
                    projectId = initial.projectId,
                    state = initial.state,
                    editorDraft = WorkspaceEditorDraft(initial.document),
                    summary = "Ordered edit 1",
                    author = MutationAuthor.USER,
                ) { before, _, _, _ ->
                    edit1Entered.complete(Unit)
                    releaseEdit1.await()
                    executionOrder.add(1)
                    before.copy(
                        document = before.document.copy(
                            settings = JsonObject(before.document.settings + ("texturePadding" to buildJsonObject { put("v", 11) }.getValue("v"))),
                        ),
                    )
                }

                // Wait deterministically until edit 1 is executing inside editMutex.
                edit1Entered.await()

                val edit2 = host.submitDirectEdit(
                    projectId = initial.projectId,
                    state = initial.state,
                    editorDraft = WorkspaceEditorDraft(initial.document),
                    summary = "Ordered edit 2",
                    author = MutationAuthor.USER,
                ) { before, _, _, _ ->
                    executionOrder.add(2)
                    before.copy(
                        document = before.document.copy(
                            settings = JsonObject(before.document.settings + ("texturePadding" to buildJsonObject { put("v", 13) }.getValue("v"))),
                        ),
                    )
                }

                // Queue a host mutation that acquires editMutex and calls captureForMutation()
                // concurrently with the pending direct-edit chain.
                val captureDeferred = async(Dispatchers.Default) {
                    host.captureProject("Capture after direct edits", "agent")
                }

                releaseEdit1.complete(Unit)

                assertTrue(edit1.await().applied)
                assertTrue(edit2.await().applied)
                val captured = captureDeferred.await()
                assertEquals(listOf(1, 2), executionOrder.toList())
                assertEquals(
                    13,
                    captured.history.selections.single { it.node.id == captured.history.headNodeId }
                        .snapshot.settings.getValue("texturePadding").jsonPrimitive.int,
                )
            }
        }

    @Test
    fun discardEditorQueuesCancelsInFlightAndAllChainedPendingDirectEdits() =
        withInstalledHost("discard-chain-inflight") { host ->
            val initial = host.runtime.capture()
            val edit1Entered = CompletableDeferred<Unit>()
            val edit1NeverReleased = CompletableDeferred<Unit>()
            val edit2Started = AtomicBoolean(false)
            val edit3Started = AtomicBoolean(false)

            withTimeout(10_000) {
                val edit1 = host.submitDirectEdit(
                    projectId = initial.projectId,
                    state = initial.state,
                    editorDraft = WorkspaceEditorDraft(initial.document),
                    summary = "In-flight edit 1",
                    author = MutationAuthor.USER,
                ) { before, _, _, _ ->
                    edit1Entered.complete(Unit)
                    edit1NeverReleased.await()
                    before.copy(
                        document = before.document.copy(
                            settings = JsonObject(before.document.settings + ("texturePadding" to buildJsonObject { put("v", 21) }.getValue("v"))),
                        ),
                    )
                }

                edit1Entered.await()

                val edit2 = host.submitDirectEdit(
                    projectId = initial.projectId,
                    state = initial.state,
                    editorDraft = WorkspaceEditorDraft(initial.document),
                    summary = "Queued edit 2",
                    author = MutationAuthor.USER,
                ) { before, _, _, _ ->
                    edit2Started.set(true)
                    before.copy(
                        document = before.document.copy(
                            settings = JsonObject(before.document.settings + ("texturePadding" to buildJsonObject { put("v", 22) }.getValue("v"))),
                        ),
                    )
                }

                val edit3 = host.submitDirectEdit(
                    projectId = initial.projectId,
                    state = initial.state,
                    editorDraft = WorkspaceEditorDraft(initial.document),
                    summary = "Queued edit 3",
                    author = MutationAuthor.USER,
                ) { before, _, _, _ ->
                    edit3Started.set(true)
                    before.copy(
                        document = before.document.copy(
                            settings = JsonObject(before.document.settings + ("texturePadding" to buildJsonObject { put("v", 23) }.getValue("v"))),
                        ),
                    )
                }

                // Must cancel edit 1 (in-flight), edit 2 (middle of chain), AND edit 3 (tail).
                host.discardEditorQueues()

                edit1.join()
                edit2.join()
                edit3.join()

                assertTrue(edit1.isCancelled, "In-flight head direct edit must be cancelled")
                assertTrue(edit2.isCancelled, "Middle queued direct edit must be cancelled")
                assertTrue(edit3.isCancelled, "Tail queued direct edit must be cancelled")
                assertFalse(edit2Started.get(), "Cancelled middle direct edit must never execute")
                assertFalse(edit3Started.get(), "Cancelled tail direct edit must never execute")
                assertEquals(initial.historyHead, host.runtime.capture().historyHead)

                // Queue remains healthy for fresh direct edits submitted after discard.
                val edit4 = host.submitDirectEdit(
                    projectId = initial.projectId,
                    state = host.runtime.capture().state,
                    editorDraft = WorkspaceEditorDraft(host.runtime.capture().document),
                    summary = "Post-discard edit 4",
                    author = MutationAuthor.USER,
                ) { before, _, _, _ ->
                    before.copy(
                        document = before.document.copy(
                            settings = JsonObject(before.document.settings + ("texturePadding" to buildJsonObject { put("v", 24) }.getValue("v"))),
                        ),
                    )
                }
                assertTrue(edit4.await().applied)
                assertEquals(24, host.runtime.capture().document.settings.getValue("texturePadding").jsonPrimitive.int)
            }
        }

    @Test
    fun discardEditorQueuesWhileEditMutexHeldCancelsAllQueuedDirectEdits() =
        withInstalledHost("discard-chain-locked") { host ->
            val initial = host.runtime.capture()
            val startedCount = Collections.synchronizedList(mutableListOf<Int>())

            withTimeout(10_000) {
                val edits = host.editMutex.withLock {
                    val list = (1..3).map { index ->
                        host.submitDirectEdit(
                            projectId = initial.projectId,
                            state = initial.state,
                            editorDraft = WorkspaceEditorDraft(initial.document),
                            summary = "Locked queued edit $index",
                            author = MutationAuthor.USER,
                        ) { before, _, _, _ ->
                            startedCount.add(index)
                            before.copy(
                                document = before.document.copy(
                                    settings = JsonObject(before.document.settings + ("texturePadding" to buildJsonObject { put("v", 30 + index) }.getValue("v"))),
                                ),
                            )
                        }
                    }
                    host.discardEditorQueues()
                    list
                }

                edits.forEach { it.join() }
                host.awaitEditorDrafts()

                assertTrue(edits.all { it.isCancelled }, "Every queued direct edit must be cancelled")
                assertEquals(emptyList(), startedCount.toList())
                assertEquals(initial.historyHead, host.runtime.capture().historyHead)
            }
        }

    @Test
    fun discardEditorQueuesDoesNotReleaseEditMutexBeforeCancellingInFlightRunnerCompletes() =
        withInstalledHost("discard-cancelling-mutex") { host ->
            val initial = host.runtime.capture()
            val edit1Entered = CompletableDeferred<Unit>()
            val releaseCpuWork = CountDownLatch(1)
            val runnerFinishedWork = AtomicBoolean(false)

            withTimeout(10_000) {
                val edit1 = host.submitDirectEdit(
                    projectId = initial.projectId,
                    state = initial.state,
                    editorDraft = WorkspaceEditorDraft(initial.document),
                    summary = "Non-cancellable in-flight edit",
                    author = MutationAuthor.USER,
                ) { before, _, _, _ ->
                    edit1Entered.complete(Unit)
                    // Simulate non-suspending CPU work (e.g. previewBuilder.build / commitPrepared)
                    // that keeps the runner in Cancelling state after cancellation.
                    check(releaseCpuWork.await(10, TimeUnit.SECONDS))
                    runnerFinishedWork.set(true)
                    before.copy(
                        document = before.document.copy(
                            settings = JsonObject(before.document.settings + ("texturePadding" to buildJsonObject { put("v", 51) }.getValue("v"))),
                        ),
                    )
                }

                edit1Entered.await()
                val drainer = assertNotNull(synchronized(host.directEditLock) { host.directEditDrainJob })
                val runner = assertNotNull(synchronized(host.directEditLock) { host.inFlightDirectEditJob })

                // Cancels both the in-flight runner (putting it into Cancelling: isActive=false,
                // isCompleted=false) and the background drainer holding editMutex.
                host.discardEditorQueues()

                val contenderStarted = CompletableDeferred<Unit>()
                val contenderObservedFinished = async(Dispatchers.Default) {
                    contenderStarted.complete(Unit)
                    host.editMutex.withLock {
                        runnerFinishedWork.get() && runner.isCompleted
                    }
                }
                contenderStarted.await()

                // While the runner is still in Cancelling state, editMutex must remain held and
                // neither the runner nor the drainer may have completed yet.
                assertFalse(runner.isCompleted, "Runner should still be executing non-cancellable work")
                assertFalse(drainer.isCompleted, "Drainer must not release editMutex while runner is Cancelling")
                assertTrue(host.editMutex.isLocked, "editMutex must remain locked until cancelled runner exits")

                releaseCpuWork.countDown()

                assertTrue(
                    contenderObservedFinished.await(),
                    "editMutex must not be acquired by another coroutine before the cancelled runner finishes",
                )
                drainer.join()
                edit1.join()
                assertTrue(edit1.isCancelled, "Cancelled in-flight edit must not commit after ensureActive()")
                assertEquals(initial.historyHead, host.runtime.capture().historyHead)
            }
        }

    @Test
    fun nestedWithContextAndWithTimeoutInsideEditMutexDoNotDeadlockCaptureForMutation() =
        withInstalledHost("nested-context-deadlock") { host ->
            val initial = host.runtime.capture()
            val executionOrder = Collections.synchronizedList(mutableListOf<Int>())

            withTimeout(10_000) {
                host.editMutex.withLock {
                    val edit1 = host.submitDirectEdit(
                        projectId = initial.projectId,
                        state = initial.state,
                        editorDraft = WorkspaceEditorDraft(initial.document),
                        summary = "Nested context edit 1",
                        author = MutationAuthor.USER,
                    ) { before, _, _, _ ->
                        executionOrder.add(1)
                        before.copy(
                            document = before.document.copy(
                                settings = JsonObject(before.document.settings + ("texturePadding" to buildJsonObject { put("v", 61) }.getValue("v"))),
                            ),
                        )
                    }
                    val edit2 = host.submitDirectEdit(
                        projectId = initial.projectId,
                        state = initial.state,
                        editorDraft = WorkspaceEditorDraft(initial.document),
                        summary = "Nested context edit 2",
                        author = MutationAuthor.USER,
                    ) { before, _, _, _ ->
                        executionOrder.add(2)
                        before.copy(
                            document = before.document.copy(
                                settings = JsonObject(before.document.settings + ("alphaThreshold" to buildJsonObject { put("v", 62) }.getValue("v"))),
                            ),
                        )
                    }

                    val settled = withContext(Dispatchers.Default) {
                        withTimeout(5_000) {
                            host.captureForMutation()
                        }
                    }

                    assertTrue(edit1.await().applied)
                    assertTrue(edit2.await().applied)
                    assertEquals(listOf(1, 2), executionOrder.toList())
                    assertEquals(61, settled.document.settings.getValue("texturePadding").jsonPrimitive.int)
                    assertEquals(62, settled.document.settings.getValue("alphaThreshold").jsonPrimitive.int)

                    val edit3 = host.submitDirectEdit(
                        projectId = initial.projectId,
                        state = settled.state,
                        editorDraft = WorkspaceEditorDraft(settled.document),
                        summary = "Nested coroutineScope edit 3",
                        author = MutationAuthor.USER,
                    ) { before, _, _, _ ->
                        executionOrder.add(3)
                        before.copy(
                            document = before.document.copy(
                                settings = JsonObject(before.document.settings + ("texturePadding" to buildJsonObject { put("v", 63) }.getValue("v"))),
                            ),
                        )
                    }

                    coroutineScope {
                        withContext(Dispatchers.IO) {
                            host.awaitEditorDrafts()
                        }
                    }

                    assertTrue(edit3.await().applied)
                    assertEquals(listOf(1, 2, 3), executionOrder.toList())
                    assertEquals(63, host.runtime.capture().document.settings.getValue("texturePadding").jsonPrimitive.int)
                }
            }
        }
}
