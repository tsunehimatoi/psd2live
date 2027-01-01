/** Verifies that legacy conversion preview survives tab switches and dismisses on context changes. */
package io.github.psd2live.ui.state

import io.github.psd2live.application.WorkspaceQueries
import io.github.psd2live.application.WorkspaceReadPort
import io.github.psd2live.project.WorkspaceHistorySnapshot
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*

class ModifierControllerLegacyPreviewTest {
    private fun stubReadPort(
        stateToken: String,
        historyHead: String,
        onPreview: (mode: String) -> JsonObject,
    ): WorkspaceReadPort {
        val queries = Proxy.newProxyInstance(
            WorkspaceQueries::class.java.classLoader,
            arrayOf(WorkspaceQueries::class.java),
        ) { _, method, args ->
            when (method.name) {
                "modifierStack" -> buildJsonObject {
                    put("state", stateToken)
                    put("history_node_id", historyHead)
                    put("legacy", true)
                    putJsonArray("entries") {}
                }
                "modifierConvertPreview" -> onPreview(args[0] as String)
                else -> error("Unexpected WorkspaceQueries call in test: ${method.name}")
            }
        } as WorkspaceQueries
        return Proxy.newProxyInstance(
            WorkspaceReadPort::class.java.classLoader,
            arrayOf(WorkspaceReadPort::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "captureQueries" -> queries
                else -> error("Unexpected WorkspaceReadPort call in test: ${method.name}")
            }
        } as WorkspaceReadPort
    }

    @Test
    fun tabSwitchRecompositionPreservesActivePreviewWhileContextChangeDismissesIt(): Unit = runBlocking {
        var currentState = PSD2LiveState(
            projectId = "proj-1",
            projectOpenGeneration = 3L,
            historySnapshot = WorkspaceHistorySnapshot(headNodeId = "head-A", nodes = emptyList()),
        )
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val port = stubReadPort("tok-1", "head-A") { mode ->
            entered.complete(Unit)
            check(release.await(10, TimeUnit.SECONDS))
            buildJsonObject {
                put("state", "tok-1")
                put("mode", mode)
                put("exact_match", false)
                put("modifier_count", 4)
                putJsonArray("fields") { add("clips") }
                putJsonObject("objects") {}
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val errors = mutableListOf<String?>()
        val submitted = mutableListOf<String>()
        val controller = ModifierController(
            state = { currentState },
            readPort = { port },
            stateToken = { "tok-1" },
            selectedObjectTargets = { emptyList() },
            scope = scope,
            submit = { _, summary, _, _ -> submitted += summary },
            reportError = { errors += it },
        )
        try {
            controller.requestLegacyConversion("stack")
            withTimeout(10_000) { entered.await() }

            // 1. While loading, simulating InspectorView re-entering composition on tab return must keep preview intact.
            val loadingPreview = assertNotNull(controller.legacyConversionPreview)
            assertTrue(loadingPreview.loading)
            assertTrue(loadingPreview.matches("proj-1", 3L, "head-A"))
            controller.dismissLegacyConversionPreviewIfStale("proj-1", 3L, "head-A")
            assertNotNull(controller.legacyConversionPreview, "Loading preview must survive tab switch & return")
            assertTrue(controller.legacyConversionPreview!!.loading)

            // Let preview finish with diff result.
            release.countDown()
            withTimeout(10_000) {
                while (controller.legacyConversionPreview?.loading == true) delay(10)
            }
            val diffPreview = assertNotNull(controller.legacyConversionPreview)
            assertFalse(diffPreview.loading)
            assertFalse(diffPreview.exactMatch)
            assertEquals(listOf("clips"), diffPreview.fields)

            // 2. Returning to tab with unchanged (projectId, generation, historyHead) must keep diff banner intact.
            controller.dismissLegacyConversionPreviewIfStale("proj-1", 3L, "head-A")
            assertEquals(diffPreview, controller.legacyConversionPreview)

            // 3. Changing historyHead must dismiss the preview.
            controller.dismissLegacyConversionPreviewIfStale("proj-1", 3L, "head-B")
            assertNull(controller.legacyConversionPreview, "Changing historyHead must dismiss preview")

            // 4. Re-request and verify projectId and projectOpenGeneration changes also dismiss.
            controller.requestLegacyConversion("bake")
            withTimeout(10_000) {
                while (controller.legacyConversionPreview?.loading == true) delay(10)
            }
            assertNotNull(controller.legacyConversionPreview)
            controller.dismissLegacyConversionPreviewIfStale("proj-1", 4L, "head-A")
            assertNull(controller.legacyConversionPreview, "Changing projectOpenGeneration must dismiss preview")

            controller.requestLegacyConversion("bake")
            withTimeout(10_000) {
                while (controller.legacyConversionPreview?.loading == true) delay(10)
            }
            assertNotNull(controller.legacyConversionPreview)
            controller.dismissLegacyConversionPreviewIfStale("proj-2", 3L, "head-A")
            assertNull(controller.legacyConversionPreview, "Changing projectId must dismiss preview")

            // 5. Attempting commitLegacyConversion after state moved without LaunchedEffect yet must reject as stale.
            controller.requestLegacyConversion("stack")
            withTimeout(10_000) {
                while (controller.legacyConversionPreview?.loading == true) delay(10)
            }
            assertNotNull(controller.legacyConversionPreview)
            currentState = currentState.copy(historySnapshot = WorkspaceHistorySnapshot(headNodeId = "head-C", nodes = emptyList()))
            controller.commitLegacyConversion("stack", acceptDifferences = true)
            assertNull(controller.legacyConversionPreview)
            assertTrue(submitted.isEmpty(), "Stale preview commit must be refused")
            assertTrue(errors.isNotEmpty(), "Stale preview commit must report stale error")
        } finally {
            release.countDown()
            controller.close()
            scope.cancel()
        }
    }
}
