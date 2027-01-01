/**
 * Verifies headless simulation bake cancellation propagates cleanly from job context.
 */
package io.github.psd2live.application

import kotlinx.coroutines.*
import kotlin.test.*

/** A bake on the headless host reports to the process job running it and stops when that job is cancelled. */
class HeadlessSimulationBakeTest {
    private val presentation = HeadlessPresentation()
    private val work = object : WorkspaceSimulationWork {
        override fun <T> run(id: String, action: ((Float) -> Unit, () -> Boolean) -> T): T = presentation.simulationBake(id, action)
    }

    @Test fun cancellingTheJobStopsAHeadlessBake() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.Default + WorkspaceJobContext { _, _ -> }) {
            work.cancellable(coroutineContext).run("Hair") { progress, cancelled ->
                while (!cancelled()) {
                    progress(0.25f)
                    started.complete(Unit)
                    java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L)
                }
            }
        }
        started.await()
        withTimeout(5_000) { job.cancelAndJoin() }
        assertTrue(job.isCancelled)
    }
}
