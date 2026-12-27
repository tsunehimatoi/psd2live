package io.github.psd2live.application

import io.github.psd2live.agent.AgentCapabilityScope
import io.github.psd2live.agent.AgentMcpCredentials
import io.github.psd2live.agent.AgentMcpSettings
import io.github.psd2live.agent.AgentToolProfile
import io.github.psd2live.agent.AgentToolShape
import io.github.psd2live.agent.PreferencesAgentMcpSettingsStore
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceMutationResult
import io.github.psd2live.project.WorkspaceProjectSnapshot
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.prefs.Preferences
import kotlin.test.*

@org.junit.jupiter.api.Tag("integration")
class WorkspaceProjectParityOperationsTest {

    private val agentContext = WorkspaceOperationContext(MutationAuthor.AGENT)

    @Test
    fun registersStrictSchemasAndExpectedCapabilities() {
        val tempRoot = Files.createTempDirectory("parity-schemas-")
        val presentation = HeadlessPresentation()
        val host = WorkspaceHost(presentation, tempRoot)
        val requests = WorkspaceRequestExecutor(host)
        val registry = WorkspaceOperationRegistry(requests)
        val jobs = WorkspaceJobs()
        try {
            registerProjectParityOperations(registry, host, jobs)
            val expected = mapOf(
                "project_open_copy" to OperationCapability.CORE,
                "project_plugins_status" to OperationCapability.CORE,
                "project_plugins_trust" to OperationCapability.CORE,
                "object_clipboard_copy" to OperationCapability.CUBISM,
                "object_clipboard_paste" to OperationCapability.CUBISM,
            )
            for ((id, capability) in expected) {
                val def = registry.definition(id)
                assertEquals(capability, def.capability, "capability mismatch for $id")
                checkOperationSchema(def.requestSchema)
                checkOperationSchema(def.resultSchema)
                if (def.jobBacked) {
                    val jobSchema = assertNotNull(def.jobResultSchema, "$id should declare jobResultSchema")
                    checkOperationSchema(jobSchema)
                }
            }
            assertTrue(registry.definition("project_open_copy").jobBacked)
            assertFalse(registry.definition("project_plugins_status").jobBacked)
        } finally {
            jobs.close()
            requests.close()
            host.close()
            presentation.close()
            tempRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun headlessPluginsStatusAndTrustAreSafeNoOps() = runBlocking {
        val tempRoot = Files.createTempDirectory("parity-headless-")
        val presentation = HeadlessPresentation()
        val host = WorkspaceHost(presentation, tempRoot)
        val requests = WorkspaceRequestExecutor(host)
        val registry = WorkspaceOperationRegistry(requests)
        val jobs = WorkspaceJobs()
        try {
            registerProjectParityOperations(registry, host, jobs)

            val status = registry.invoke("project_plugins_status", JsonObject(emptyMap()), agentContext)
            assertEquals(JsonNull, status.data["project_id"])
            assertEquals(0, status.data.getValue("pending_untrusted").jsonArray.size)
            assertEquals(0, status.data.getValue("external_only").jsonArray.size)

            val trustAll = registry.invoke(
                "project_plugins_trust",
                buildJsonObject {
                    put("request_id", "req-trust-all")
                    put("action", "trust")
                    put("trust_all", true)
                },
                agentContext,
            )
            assertEquals("trust", trustAll.data.getValue("action").jsonPrimitive.content)
            assertEquals(0, trustAll.data.getValue("trusted_sha256s").jsonArray.size)
            assertEquals(0, trustAll.data.getValue("remaining_pending_count").jsonPrimitive.int)

            val keep = registry.invoke(
                "project_plugins_trust",
                buildJsonObject {
                    put("request_id", "req-keep")
                    put("action", "keep_materialized")
                },
                agentContext,
            )
            assertEquals("keep_materialized", keep.data.getValue("action").jsonPrimitive.content)
            assertEquals(0, keep.data.getValue("remaining_pending_count").jsonPrimitive.int)
        } finally {
            jobs.close()
            requests.close()
            host.close()
            presentation.close()
            tempRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun parityOperationsExecuteEndToEndAgainstBackendPort() = runBlocking {
        val tempDir = Files.createTempDirectory("parity-port-")
        val fakeArchive = Files.write(tempDir.resolve("sample.psd2live"), byteArrayOf(1, 2, 3))
        val pending = mutableListOf(
            ProjectUntrustedPluginInfo("acme.blur", "1.0.0", "a".repeat(64), 4096L),
            ProjectUntrustedPluginInfo("acme.glow", "2.1.0", "b".repeat(64), 8192L),
        )
        val external = listOf(
            ProjectExternalPluginInfo(
                pluginId = "acme.heavy",
                version = "3.0.0",
                sha256 = "c".repeat(64),
                sizeBytes = 50_000_000L,
                installedLocally = false,
                externalArtifacts = listOf(
                    ProjectExternalArtifactInfo("weights-v1", "d".repeat(64), "https://example.invalid/w.bin", 48_000_000L, "model"),
                ),
            ),
        )
        val trustedCalls = mutableListOf<List<String>>()
        var keepMaterializedCalls = 0
        var copiedTargets: List<String>? = null
        var pastedParent: String? = null
        var openedCopyPath: Path? = null
        var openedCopyDiscard: Boolean? = null

        val backend = fakeParityBackend(
            projectId = "proj-1",
            stateToken = "proj-1:1:1",
            onOpenCopy = { path, discard ->
                openedCopyPath = path
                openedCopyDiscard = discard
                WorkspaceMutationResult(
                    historyNodeId = "node-copy-1",
                    revisionId = "rev-copy-1",
                    summary = "Opened copy",
                    applied = true,
                    projectId = "proj-copy",
                    state = "proj-copy:1:1",
                )
            },
            onPluginsStatus = {
                ProjectEmbeddedPluginsStatus("proj-1", pending.toList(), external)
            },
            onTrustPlugins = { digests ->
                trustedCalls += digests
                pending.removeAll { it.sha256.lowercase() in digests.map(String::lowercase).toSet() }
            },
            onKeepMaterialized = {
                keepMaterializedCalls++
                pending.clear()
            },
            onClipboardCopy = { targets ->
                copiedTargets = targets
                CrossProjectClipboardCopyInfo("clip-42", "proj-1", 1700000000000L)
            },
            onClipboardPaste = { targetParent, _, _ ->
                pastedParent = targetParent
                CrossProjectClipboardPasteInfo(
                    result = WorkspaceMutationResult(
                        historyNodeId = "node-paste-2",
                        revisionId = "rev-paste-2",
                        summary = "Paste hair",
                        applied = true,
                        projectId = "proj-1",
                        state = "proj-1:2:2",
                    ),
                    pastedCount = 2,
                    createdParameterCount = 1,
                )
            },
        )
        val requests = WorkspaceRequestExecutor(backend)
        val registry = WorkspaceOperationRegistry(requests)
        val jobs = WorkspaceJobs()
        try {
            registerProjectParityOperations(registry, backend, jobs)

            // 1. project_plugins_status
            val statusRes = registry.invoke("project_plugins_status", JsonObject(emptyMap()), agentContext)
            assertEquals("proj-1", statusRes.data.getValue("project_id").jsonPrimitive.content)
            assertEquals(2, statusRes.data.getValue("pending_untrusted").jsonArray.size)
            assertEquals(1, statusRes.data.getValue("external_only").jsonArray.size)

            // 2. project_plugins_trust invalid request (neither sha256s nor trust_all)
            val invalidTrustErr = assertFailsWith<IllegalArgumentException> {
                registry.invoke(
                    "project_plugins_trust",
                    buildJsonObject {
                        put("request_id", "req-invalid-trust")
                        put("action", "trust")
                    },
                    agentContext,
                )
            }
            assertEquals("invalid_argument", WorkspaceFailure.from(invalidTrustErr).code)

            // 3. project_plugins_trust single digest
            val trustOne = registry.invoke(
                "project_plugins_trust",
                buildJsonObject {
                    put("request_id", "req-trust-one")
                    put("action", "trust")
                    putJsonArray("sha256s") { add("a".repeat(64)) }
                },
                agentContext,
            )
            assertEquals(1, trustOne.data.getValue("remaining_pending_count").jsonPrimitive.int)
            assertEquals(listOf(listOf("a".repeat(64))), trustedCalls)

            // 4. project_plugins_trust keep_materialized clears remaining
            val keep = registry.invoke(
                "project_plugins_trust",
                buildJsonObject {
                    put("request_id", "req-keep-mat")
                    put("action", "keep_materialized")
                },
                agentContext,
            )
            assertEquals(1, keepMaterializedCalls)
            assertEquals(0, keep.data.getValue("remaining_pending_count").jsonPrimitive.int)

            // 5. object_clipboard_copy
            val copyRes = registry.invoke(
                "object_clipboard_copy",
                buildJsonObject {
                    put("project_id", "proj-1")
                    put("request_id", "req-copy-1")
                    put("state", "proj-1:1:1")
                    putJsonArray("targets") { add("drawable:hair_front"); add("deformer:hair_warp") }
                },
                agentContext,
            )
            assertEquals(true, copyRes.data.getValue("copied").jsonPrimitive.boolean)
            assertEquals("clip-42", copyRes.data.getValue("clip_id").jsonPrimitive.content)
            assertEquals(listOf("drawable:hair_front", "deformer:hair_warp"), copiedTargets)

            // 6. object_clipboard_paste with state conflict
            val pasteConflictErr = assertFailsWith<WorkspaceConflict> {
                registry.invoke(
                    "object_clipboard_paste",
                    buildJsonObject {
                        put("project_id", "proj-1")
                        put("request_id", "req-paste-conflict")
                        put("state", "proj-1:99:99")
                    },
                    agentContext,
                )
            }
            assertEquals("state_conflict", WorkspaceFailure.from(pasteConflictErr).code)

            // 7. object_clipboard_paste succeeds with matching state
            val pasteRes = registry.invoke(
                "object_clipboard_paste",
                buildJsonObject {
                    put("project_id", "proj-1")
                    put("request_id", "req-paste-ok")
                    put("state", "proj-1:1:1")
                    put("target_parent", "part:head")
                    put("summary", "Paste hair")
                },
                agentContext,
            )
            assertEquals(2, pasteRes.data.getValue("pasted_count").jsonPrimitive.int)
            assertEquals(1, pasteRes.data.getValue("created_parameter_count").jsonPrimitive.int)
            assertEquals("part:head", pastedParent)

            // 8. project_open_copy rejects relative path
            val badPathErr = assertFailsWith<IllegalArgumentException> {
                registry.invoke(
                    "project_open_copy",
                    buildJsonObject {
                        put("project_id", "proj-1")
                        put("request_id", "req-open-bad")
                        put("state", "proj-1:1:1")
                        put("path", "relative/sample.psd2live")
                    },
                    agentContext,
                )
            }
            assertEquals("invalid_argument", WorkspaceFailure.from(badPathErr).code)

            // 9. project_open_copy runs as job and completes
            val openCopy = registry.invoke(
                "project_open_copy",
                buildJsonObject {
                    put("project_id", "proj-1")
                    put("request_id", "req-open-ok")
                    put("state", "proj-1:1:1")
                    put("path", fakeArchive.toAbsolutePath().toString())
                    put("discard_unsaved", true)
                },
                agentContext,
            )
            val jobId = openCopy.data.getValue("id").jsonPrimitive.content
            val terminal = jobs.wait(jobId, 5_000L)
            assertEquals(WorkspaceJobStatus.COMPLETED, terminal.status)
            assertEquals(fakeArchive.toAbsolutePath(), openedCopyPath)
            assertEquals(true, openedCopyDiscard)
            assertEquals("proj-copy", terminal.result?.data?.getValue("project_id")?.jsonPrimitive?.content)
        } finally {
            jobs.close()
            requests.close()
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun mcpSettingsStorePersistsOrthogonalShapeScopeAndStrictScope() {
        val node = Preferences.userRoot().node("psd2live-test/mcp-settings/${UUID.randomUUID()}")
        try {
            val store = PreferencesAgentMcpSettingsStore(node)
            val token = AgentMcpCredentials.generateToken()
            val saved = AgentMcpSettings(
                enabled = true,
                port = 18443,
                token = token,
                profile = AgentToolProfile.CORE,
                shape = AgentToolShape.MINIMAL,
                scope = AgentCapabilityScope.CUBISM,
                strictScope = true,
            )
            store.save(saved)
            val loaded = store.load()
            assertEquals(AgentToolShape.MINIMAL, loaded.shape)
            assertEquals(AgentCapabilityScope.CUBISM, loaded.scope)
            assertEquals(true, loaded.strictScope)
            assertEquals(AgentToolProfile.CORE, loaded.profile)

            val flatP2lrt = saved.copy(
                profile = AgentToolProfile.FULL,
                shape = AgentToolShape.FLAT,
                scope = AgentCapabilityScope.P2LRT,
                strictScope = false,
            )
            store.save(flatP2lrt)
            val loadedFlat = store.load()
            assertEquals(AgentToolShape.FLAT, loadedFlat.shape)
            assertEquals(AgentCapabilityScope.P2LRT, loadedFlat.scope)
            assertEquals(false, loadedFlat.strictScope)
            assertEquals(AgentToolProfile.FULL, loadedFlat.profile)
        } finally {
            node.removeNode()
        }
    }

    private fun fakeParityBackend(
        projectId: String,
        stateToken: String,
        onOpenCopy: (Path, Boolean) -> WorkspaceMutationResult,
        onPluginsStatus: () -> ProjectEmbeddedPluginsStatus,
        onTrustPlugins: (List<String>) -> Unit,
        onKeepMaterialized: () -> Unit,
        onClipboardCopy: (List<String>) -> CrossProjectClipboardCopyInfo?,
        onClipboardPaste: (String?, String, MutationAuthor) -> CrossProjectClipboardPasteInfo,
    ): WorkspaceBackend {
        val snapshot = WorkspaceProjectSnapshot(
            projectId = projectId,
            revisionId = "rev-1",
            historyHeadNodeId = "node-1",
            loaded = true,
            inputName = "sample.psd",
            canvasWidth = 1024,
            canvasHeight = 1024,
            busy = false,
            status = "ready",
            selectedLayerId = null,
            layers = emptyList(),
            parameters = emptyList(),
            state = stateToken,
        )
        return Proxy.newProxyInstance(
            WorkspaceBackend::class.java.classLoader,
            arrayOf(WorkspaceBackend::class.java),
        ) { _, method, args ->
            when (method.name) {
                "snapshot" -> snapshot
                "stateToken" -> stateToken
                "hasUnsavedChanges" -> false
                "openProjectCopyAt" -> onOpenCopy(args[0] as Path, args[1] as Boolean)
                "embeddedPluginsStatus" -> onPluginsStatus()
                "trustProjectEmbeddedPlugins" -> {
                    @Suppress("UNCHECKED_CAST")
                    onTrustPlugins(args[0] as List<String>)
                    Unit
                }
                "keepProjectUntrustedPluginsMaterialized" -> {
                    onKeepMaterialized()
                    Unit
                }
                "copyProjectObjectsToClipboard" -> {
                    @Suppress("UNCHECKED_CAST")
                    onClipboardCopy(args[0] as List<String>)
                }
                "pasteProjectObjectsFromClipboard" -> onClipboardPaste(
                    args[0] as String?,
                    args[1] as String,
                    args[2] as MutationAuthor,
                )
                "toString" -> "FakeParityWorkspaceBackend"
                "hashCode" -> System.identityHashCode(this)
                "equals" -> false
                else -> throw UnsupportedOperationException("Unexpected call in fake backend: ${method.name}")
            }
        } as WorkspaceBackend
    }
}
