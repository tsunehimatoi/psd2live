package io.github.psd2live.application

import io.github.psd2live.agent.AgentToolCatalog
import io.github.psd2live.agent.AgentToolProfile
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.awt.Color
import java.awt.image.BufferedImage
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.*

@org.junit.jupiter.api.Tag("integration")
class WorkspaceDocumentBatchTest {

    private fun writePng(dir: java.nio.file.Path, name: String, width: Int = 64, height: Int = 64, color: Color = Color(0x55, 0x88, 0xCC, 0xFF)): String {
        val file = dir.resolve(name)
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        g.color = color
        g.fillOval(8, 8, width - 16, height - 16)
        g.dispose()
        ImageIO.write(img, "png", file.toFile())
        return file.toAbsolutePath().toString()
    }

    private suspend fun createArtworkProject(host: WorkspaceHost<*>, catalog: AgentToolCatalog, dir: java.nio.file.Path): Pair<String, String> {
        val png = writePng(dir, "face.png")
        val created = catalog.tools.getValue("project").handler(
            buildJsonObject {
                put("op", "create_artwork")
                putJsonObject("request") {
                    put("state", host.snapshot().state)
                    put("width", 128)
                    put("height", 128)
                    putJsonArray("layers") {
                        addJsonObject {
                            put("name", "Face")
                            put("path", png)
                            put("x", 32)
                            put("y", 32)
                        }
                    }
                }
            },
        )
        assertNotEquals(true, created.isError, "project_create_artwork failed: ${created.structuredContent}")
        val result = created.structuredContent!!.getValue("data").jsonObject.getValue("result").jsonObject
        val state = result.getValue("state").jsonPrimitive.content
        val inspect = catalog.tools.getValue("workspace_inspect").handler(
            buildJsonObject {
                putJsonObject("request") {
                    put("scope", "objects")
                }
            },
        )
        assertNotEquals(true, inspect.isError, "workspace_inspect failed: ${inspect.structuredContent}")
        val items = inspect.structuredContent!!.getValue("data").jsonObject.getValue("items").jsonArray
        val meshHandle = items.first { it.jsonObject.getValue("target").jsonPrimitive.content.startsWith("mesh:") }
            .jsonObject.getValue("target").jsonPrimitive.content
        return state to meshHandle.removePrefix("mesh:")
    }

    @Test
    fun batchVariableAliasAndStepsRefResolveToLiteralJournalEntries() = runBlocking {
        val temp = Files.createTempDirectory("batch-vars-")
        try {
            HeadlessPresentation().use { presentation ->
                WorkspaceHost(presentation, temp.resolve("store")).use { host ->
                    presentation.attach(host)
                    WorkspaceOperations(host, captureDirectory = temp.resolve("captures")).use { operations ->
                        val catalog = AgentToolCatalog(operations.registry, host, AgentToolProfile.CORE)
                        val (initialState, layerId) = createArtworkProject(host, catalog, temp)

                        val batchCall = catalog.tools.getValue("workspace_apply_edits").handler(
                            buildJsonObject {
                                putJsonObject("request") {
                                    put("state", initialState)
                                    put("summary", "Create parameter, warp, and reference both")
                                    putJsonArray("edits") {
                                        addJsonObject {
                                            put("as", "p")
                                            put("operation", "parameter_create")
                                            putJsonObject("request") {
                                                put("parameter_id", "ParamBatchVar")
                                                put("name", "Batch Var")
                                                put("min", -1.0)
                                                put("max", 1.0)
                                                put("default", 0.0)
                                            }
                                        }
                                        addJsonObject {
                                            put("as", "w")
                                            put("operation", "canvas_warp")
                                            putJsonObject("request") {
                                                put("name", "BatchWarp")
                                                putJsonArray("meshes") { add(JsonPrimitive(layerId)) }
                                            }
                                        }
                                        addJsonObject {
                                            put("as", "p_upd")
                                            put("operation", "parameter_update")
                                            putJsonObject("request") {
                                                put("parameter_id", "\$p.id")
                                                put("name", "Batch Var Updated")
                                            }
                                        }
                                        addJsonObject {
                                            put("as", "rot")
                                            put("operation", "canvas_rotation")
                                            putJsonObject("request") {
                                                put("name", "ParentRot")
                                                put("add_to", "parent_of_deformer")
                                                put("deformer_id", "\$w.id")
                                            }
                                        }
                                        addJsonObject {
                                            put("operation", "parameter_update")
                                            putJsonObject("request") {
                                                put("parameter_id", "\$steps[0].id")
                                                put("max", 2.0)
                                            }
                                        }
                                        addJsonObject {
                                            put("operation", "keyform_apply")
                                            putJsonObject("request") {
                                                putJsonArray("changes") {
                                                    addJsonObject {
                                                        put("op", "seed")
                                                        put("target", "\$w.target")
                                                        putJsonObject("key") { put("\$p.id", 1.0) }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            },
                        )

                        assertNotEquals(true, batchCall.isError, "Batch failed: ${batchCall.structuredContent}")
                        val job = batchCall.structuredContent!!.getValue("data").jsonObject
                        assertEquals("completed", job.getValue("status").jsonPrimitive.content, "Job failed: $job")
                        val result = job.getValue("result").jsonObject

                        assertEquals(initialState, result.getValue("previous_state").jsonPrimitive.content)
                        assertNotEquals(initialState, result.getValue("state").jsonPrimitive.content)
                        assertTrue(result.getValue("applied").jsonPrimitive.boolean)
                        assertEquals(6, result.getValue("edit_count").jsonPrimitive.int)

                        val created = result.getValue("created").jsonArray.map { it.jsonPrimitive.content }
                        assertTrue("parameter:ParamBatchVar" in created, "Expected created parameter in $created")
                        val warpHandle = created.firstOrNull { it.startsWith("warp:") }
                        val rotHandle = created.firstOrNull { it.startsWith("rotation:") }
                        assertNotNull(warpHandle, "Expected created warp in $created")
                        assertNotNull(rotHandle, "Expected created rotation in $created")

                        val stepResults = result.getValue("step_results").jsonArray
                        assertEquals(6, stepResults.size)
                        assertEquals("p", stepResults[0].jsonObject["as"]?.jsonPrimitive?.content)
                        assertEquals("parameter_create", stepResults[0].jsonObject.getValue("operation").jsonPrimitive.content)
                        assertTrue(stepResults[0].jsonObject.getValue("applied").jsonPrimitive.boolean)
                        assertTrue("parameter:ParamBatchVar" in stepResults[0].jsonObject.getValue("created").jsonArray.map { it.jsonPrimitive.content })

                        assertEquals("w", stepResults[1].jsonObject["as"]?.jsonPrimitive?.content)
                        assertTrue(warpHandle in stepResults[1].jsonObject.getValue("created").jsonArray.map { it.jsonPrimitive.content })

                        assertEquals("p_upd", stepResults[2].jsonObject["as"]?.jsonPrimitive?.content)
                        assertEquals("rot", stepResults[3].jsonObject["as"]?.jsonPrimitive?.content)
                        assertNull(stepResults[4].jsonObject["as"])

                        // Rebuild + Replay determinism check: save -> reopen replays authoringJournal with resolved literal IDs only.
                        val savedArchive = temp.resolve("batch-vars-saved.psd2live")
                        host.saveProjectAt(savedArchive)
                        host.openProjectAt(savedArchive, discardUnsaved = true)

                        val reopenedObjects = catalog.tools.getValue("workspace_inspect").handler(
                            buildJsonObject { putJsonObject("request") { put("scope", "objects") } },
                        ).structuredContent!!.getValue("data").jsonObject.getValue("items").jsonArray
                            .map { it.jsonObject.getValue("target").jsonPrimitive.content }
                        assertTrue(warpHandle in reopenedObjects, "Expected literal warp $warpHandle after save+reopen replay: $reopenedObjects")
                        assertTrue(rotHandle in reopenedObjects, "Expected literal rotation $rotHandle after save+reopen replay: $reopenedObjects")

                        val updatedParam = host.snapshot().parameters.firstOrNull { it.id == "ParamBatchVar" }
                        assertNotNull(updatedParam)
                        assertEquals("Batch Var Updated", updatedParam.name)
                        assertEquals(2.0f, updatedParam.max)
                    }
                }
            }
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    @Test
    fun batchDryRunValidatesAndReportsStepResultsWithoutCommitting() = runBlocking {
        val temp = Files.createTempDirectory("batch-dryrun-")
        try {
            HeadlessPresentation().use { presentation ->
                WorkspaceHost(presentation, temp.resolve("store")).use { host ->
                    presentation.attach(host)
                    WorkspaceOperations(host, captureDirectory = temp.resolve("captures")).use { operations ->
                        val catalog = AgentToolCatalog(operations.registry, host, AgentToolProfile.CORE)
                        val (initialState, _) = createArtworkProject(host, catalog, temp)
                        val headBefore = host.snapshot().historyHeadNodeId

                        val dryCall = catalog.tools.getValue("workspace_apply_edits").handler(
                            buildJsonObject {
                                putJsonObject("request") {
                                    put("state", initialState)
                                    put("dry_run", true)
                                    putJsonArray("edits") {
                                        addJsonObject {
                                            put("as", "p")
                                            put("operation", "parameter_create")
                                            putJsonObject("request") {
                                                put("parameter_id", "ParamDryRunOnly")
                                                put("name", "Dry Run")
                                                put("min", 0.0)
                                                put("max", 1.0)
                                                put("default", 0.0)
                                            }
                                        }
                                        addJsonObject {
                                            put("operation", "parameter_update")
                                            putJsonObject("request") {
                                                put("parameter_id", "\$p.id")
                                                put("name", "Dry Run Updated")
                                            }
                                        }
                                    }
                                }
                            },
                        )

                        assertNotEquals(true, dryCall.isError, "Dry run failed: ${dryCall.structuredContent}")
                        val job = dryCall.structuredContent!!.getValue("data").jsonObject
                        assertEquals("completed", job.getValue("status").jsonPrimitive.content, "Job failed: $job")
                        val result = job.getValue("result").jsonObject

                        assertEquals(true, result.getValue("dry_run").jsonPrimitive.boolean)
                        assertEquals(false, result.getValue("applied").jsonPrimitive.boolean)
                        assertEquals(true, result.getValue("would_change").jsonPrimitive.boolean)
                        assertEquals(initialState, result.getValue("state").jsonPrimitive.content)
                        assertEquals(initialState, result.getValue("previous_state").jsonPrimitive.content)
                        assertTrue("parameter:ParamDryRunOnly" in result.getValue("created").jsonArray.map { it.jsonPrimitive.content })
                        assertEquals(2, result.getValue("step_results").jsonArray.size)

                        // Workspace state and history head must remain completely unchanged.
                        assertEquals(initialState, host.snapshot().state)
                        assertEquals(headBefore, host.snapshot().historyHeadNodeId)
                        assertTrue(host.snapshot().parameters.none { it.id == "ParamDryRunOnly" })
                    }
                }
            }
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    @Test
    fun batchFailureReportsFailedStepAndRollsBackAtomically() = runBlocking {
        val temp = Files.createTempDirectory("batch-rollback-")
        try {
            HeadlessPresentation().use { presentation ->
                WorkspaceHost(presentation, temp.resolve("store")).use { host ->
                    presentation.attach(host)
                    WorkspaceOperations(host, captureDirectory = temp.resolve("captures")).use { operations ->
                        val catalog = AgentToolCatalog(operations.registry, host, AgentToolProfile.CORE)
                        val (initialState, _) = createArtworkProject(host, catalog, temp)
                        val headBefore = host.snapshot().historyHeadNodeId

                        // Case 1: Forward / unknown alias reference in step 1 rolls back step 0.
                        val refFailure = catalog.tools.getValue("workspace_apply_edits").handler(
                            buildJsonObject {
                                putJsonObject("request") {
                                    put("state", initialState)
                                    putJsonArray("edits") {
                                        addJsonObject {
                                            put("as", "p1")
                                            put("operation", "parameter_create")
                                            putJsonObject("request") {
                                                put("parameter_id", "ParamShouldRollback1")
                                                put("name", "Rollback 1")
                                                put("min", -1.0)
                                                put("max", 1.0)
                                                put("default", 0.0)
                                            }
                                        }
                                        addJsonObject {
                                            put("as", "bad_ref")
                                            put("operation", "parameter_update")
                                            putJsonObject("request") {
                                                put("parameter_id", "\$missing.id")
                                                put("name", "Never")
                                            }
                                        }
                                    }
                                }
                            },
                        )
                        val refJob = refFailure.structuredContent!!.getValue("data").jsonObject
                        assertEquals("failed", refJob.getValue("status").jsonPrimitive.content)
                        val refError = refJob.getValue("error").jsonObject
                        assertEquals(true, refError.getValue("rolled_back").jsonPrimitive.boolean)
                        val failedStep1 = refError.getValue("failed_step").jsonObject
                        assertEquals(1, failedStep1.getValue("index").jsonPrimitive.int)
                        assertEquals("bad_ref", failedStep1.getValue("as").jsonPrimitive.content)
                        assertEquals("parameter_update", failedStep1.getValue("operation").jsonPrimitive.content)
                        assertEquals("parameter_id", failedStep1.getValue("field").jsonPrimitive.content)

                        // State and history must be untouched.
                        assertEquals(initialState, host.snapshot().state)
                        assertEquals(headBefore, host.snapshot().historyHeadNodeId)
                        assertTrue(host.snapshot().parameters.none { it.id == "ParamShouldRollback1" })

                        // Case 2: Domain refusal (missing parameter delete) in step 1 rolls back step 0.
                        val domainFailure = catalog.tools.getValue("workspace_apply_edits").handler(
                            buildJsonObject {
                                putJsonObject("request") {
                                    put("state", initialState)
                                    putJsonArray("edits") {
                                        addJsonObject {
                                            put("as", "p2")
                                            put("operation", "parameter_create")
                                            putJsonObject("request") {
                                                put("parameter_id", "ParamShouldRollback2")
                                                put("name", "Rollback 2")
                                                put("min", -1.0)
                                                put("max", 1.0)
                                                put("default", 0.0)
                                            }
                                        }
                                        addJsonObject {
                                            put("as", "del_missing")
                                            put("operation", "parameter_delete")
                                            putJsonObject("request") {
                                                put("parameter_id", "ParamDoesNotExist")
                                            }
                                        }
                                    }
                                }
                            },
                        )
                        val domainJob = domainFailure.structuredContent!!.getValue("data").jsonObject
                        assertEquals("failed", domainJob.getValue("status").jsonPrimitive.content)
                        val domainError = domainJob.getValue("error").jsonObject
                        assertEquals(true, domainError.getValue("rolled_back").jsonPrimitive.boolean)
                        val failedStep2 = domainError.getValue("failed_step").jsonObject
                        assertEquals(1, failedStep2.getValue("index").jsonPrimitive.int)
                        assertEquals("del_missing", failedStep2.getValue("as").jsonPrimitive.content)
                        assertEquals("parameter_delete", failedStep2.getValue("operation").jsonPrimitive.content)

                        assertEquals(initialState, host.snapshot().state)
                        assertEquals(headBefore, host.snapshot().historyHeadNodeId)
                        assertTrue(host.snapshot().parameters.none { it.id == "ParamShouldRollback2" })
                    }
                }
            }
        } finally {
            temp.toFile().deleteRecursively()
        }
    }
}
