/**
 * Verifies PSD reloading over MCP and UI preserves rig edits, handles errors safely, and updates geometry/layers cleanly.
 */
package io.github.psd2live.scenario

import io.github.psd2live.document.*
import io.github.psd2live.agent.AgentToolCatalog
import io.github.psd2live.agent.AgentToolProfile
import io.github.psd2live.application.*
import io.github.psd2live.core.MeshCoverage
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.project.*
import io.github.psd2live.ui.state.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.document.art.*
import io.github.psd2live.codec.psd.PsdReader
import io.github.psd2live.codec.psd.PsdWriter
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import io.github.psd2live.application.atlas.WorkspaceTextureEdit
import io.github.psd2live.application.atlas.WorkspaceTextureImage

@org.junit.jupiter.api.Tag("integration")
class PsdReloadScenario {
    @TempDir lateinit var temp: Path

    private fun editor(body: suspend (PSD2LiveViewModel, DesktopWorkspace, Path) -> Unit) = runBlocking {
        PSD2LiveViewModel().use { vm ->
            vm.setStateForTest(vm.state.value.copy(atlasSize = 256, exportMoc3 = false, generatePhysics = false))
            DesktopWorkspace(vm, temp.resolve("store")).use { workspace ->
                vm.attachWorkspace(workspace)
                val psd = Characters.headPsd(temp)
                workspace.importPsd(psd.toString(), true)
                body(vm, workspace, psd)
            }
        }
    }

    private fun read(path: Path) = PsdReader.read(Files.readAllBytes(path))
    private fun write(path: Path, art: SourceArt) { Files.write(path, PsdWriter.write(art.widthPx, art.heightPx, art.layers, art.groups)) }
    private suspend fun DesktopWorkspace.reload(psd: Path) = reloadPsd(snapshot().state, psd.toString())

    private fun SourceLayer.with(change: WorkspaceSourceLayer.() -> WorkspaceSourceLayer) =
        (WorkspaceSourceLayer.copyOf(this, order) as WorkspaceSourceLayer).change()
    private fun SourceLayer.withPixels(change: (ByteArray) -> Unit) =
        with { copy(raster = LayerRaster(raster.width, raster.height, raster.rgba.copyOf().also(change))) }
    private fun SourceLayer.painted(y: Int) = (0 until raster.width).any { x -> raster.rgba[(y * raster.width + x) * 4 + 3].toInt() != 0 }
    private fun SourceArt.with(replaced: List<SourceLayer> = emptyList(), added: List<SourceLayer> = emptyList(),
                               groups: List<SourceGroup> = this.groups) =
        WorkspaceSourceArt(widthPx, heightPx, layers.map { layer -> replaced.firstOrNull { it.id == layer.id } ?: layer } + added, groups)

    private fun recolor(art: SourceArt) = art.with(art.layers.map { layer ->
        layer.withPixels { rgba -> for (i in rgba.indices step 4) { rgba[i] = 17; rgba[i + 1] = 33; rgba[i + 2] = 49 } }
    })

    private fun assertRecolored(vm: PSD2LiveViewModel) {
        val rgba = vm.state.value.analysis!!.source.layers.first().raster.rgba
        val i = (3 until rgba.size step 4).first { rgba[it].toInt() != 0 } - 3
        assertEquals(listOf(17, 33, 49), (i..i + 2).map { rgba[it].toInt() and 255 })
    }

    private suspend fun nameTheTurn(workspace: DesktopWorkspace) = workspace.applyDocumentEdits(workspace.snapshot().state, "Name the turn",
        listOf(WorkspaceDocumentOperation("parameter_update", buildJsonObject { put("parameter_id", "ParamAngleX"); put("name", "My turn") })),
        MutationAuthor.USER)

    @Test fun recoloringOverMcpKeepsRigHistoryAlphaAndSurvivesSaveReopen() = editor { vm, workspace, psd ->
        nameTheTurn(workspace)
        val archive = temp.resolve("authored.psd2live")
        vm.saveProjectNow(archive)
        val saved = Files.readAllBytes(archive)
        val before = workspace.snapshot()
        val nodes = workspace.history().nodes.size
        val oldRig = vm.state.value.previewModel!!.rig.puppet
        WorkspaceOperations(workspace).use { operations ->
            val project = AgentToolCatalog(operations.registry, workspace, AgentToolProfile.CORE).tools.getValue("project")
            suspend fun call(requestId: String, state: String = before.state) = project.handler(buildJsonObject {
                put("op", "reload_psd")
                putJsonObject("request") { put("state", state); put("path", psd.toString()); put("request_id", requestId) }
            }).structuredContent!!
            fun applied(content: JsonObject): Boolean {
                val job = content.getValue("data").jsonObject
                assertEquals("completed", job.getValue("status").jsonPrimitive.content, content.toString())
                return job.getValue("result").jsonObject.getValue("applied").jsonPrimitive.boolean
            }
            assertFalse(applied(call("first")))
            write(psd, recolor(read(psd)))
            assertFalse(applied(call("first")))
            val recolored = call("recolor")
            assertTrue(applied(recolored))
            assertEquals(recolored, call("recolor"))
            assertEquals("state_conflict", call("stale").getValue("error").jsonObject.getValue("code").jsonPrimitive.content)
            assertFalse(applied(call("again", workspace.snapshot().state)))
        }
        assertRecolored(vm)
        val afterRig = vm.state.value.previewModel!!.rig.puppet
        assertEquals(Oracles.hash(oldRig.copy(atlas = afterRig.atlas, sources = afterRig.sources)), Oracles.hash(afterRig))
        assertEquals("My turn", afterRig.parameters.single { it.id.raw == "ParamAngleX" }.name)
        assertEquals(before.projectId, workspace.snapshot().projectId)
        assertEquals(archive.toString(), vm.state.value.projectFile)
        assertTrue(vm.state.value.projectDirty)
        assertContentEquals(saved, Files.readAllBytes(archive), "a reload saves nothing")
        assertEquals(nodes + 1, workspace.history().nodes.size)
        val refreshed = workspace.snapshot().historyHeadNodeId!!
        workspace.checkoutHistory(before.historyHeadNodeId!!, MutationAuthor.USER)
        assertEquals(Oracles.hash(oldRig), Oracles.hash(vm.state.value.previewModel!!.rig.puppet))
        workspace.checkoutHistory(refreshed, MutationAuthor.USER)
        assertRecolored(vm)

        // Changing alpha inside the mesh keeps authored geometry; linked PSD survives save/reopen.
        val source = read(psd)
        val changedAlpha = source.layers.first().withPixels { rgba -> rgba[(3 until rgba.size step 4).first { rgba[it].toInt() != 0 }] = 64 }
        write(psd, source.with(listOf(changedAlpha)))
        assertTrue(workspace.reload(psd).applied)
        val afterAlpha = vm.state.value.previewModel!!.rig.puppet
        assertEquals(Oracles.hash(afterRig.copy(atlas = afterAlpha.atlas, sources = afterAlpha.sources)), Oracles.hash(afterAlpha))
        vm.saveProjectNow(archive)
        workspace.open(archive)
        assertRecolored(vm)
        assertEquals(psd.toString(), vm.state.value.externalPsdPath)
        assertEquals(psd.toString(), WorkspaceStateCodec.encode(vm.state.value)["externalPsdPath"]?.jsonPrimitive?.content)
    }

    @Test fun invalidIncompatiblePsdsFailSafelyAndUnchangedPsdPreservesLocalPaint() = editor { vm, workspace, psd ->
        val source = read(psd)
        val before = workspace.snapshot()
        val preview = vm.state.value.previewModel
        WorkspaceOperations(workspace).use { operations ->
            val definition = operations.registry.definition("project_reload_psd")
            assertEquals(WorkspaceOperationKind.DOCUMENT, definition.kind)
            assertTrue(definition.jobBacked)
            val tool = assertNotNull(AgentToolCatalog(operations.registry, workspace, AgentToolProfile.FULL).tools["project_reload_psd"])
            suspend fun call(path: String, requestId: String) = tool.handler(buildJsonObject {
                putJsonObject("request") {
                    put("state", before.state); put("project_id", before.projectId); put("request_id", requestId); put("path", path)
                }
            })
            assertTrue(call("relative.psd", "relative-path").isError == true)
            val broken = temp.resolve("broken.psd")
            Files.writeString(broken, "invalid PSD")
            val pending = call(broken.toString(), "invalid-psd").structuredContent!!.getValue("data").jsonObject
            val job = operations.registry.invoke("job_wait", buildJsonObject { put("id", pending.getValue("id")) },
                WorkspaceOperationContext(MutationAuthor.AGENT)).data
            assertEquals("failed", job.getValue("status").jsonPrimitive.content)
        }
        val first = source.layers.first()
        listOf(WorkspaceSourceArt(source.widthPx + 1, source.heightPx, source.layers, source.groups),
            WorkspaceSourceArt(source.widthPx, source.heightPx, source.layers.drop(1), source.groups),
            source.with(listOf(first.with { copy(name = "renamed") }))).forEach { changed ->
            write(psd, changed)
            assertFailsWith<IllegalArgumentException> { workspace.reload(psd) }
            assertEquals(before.state, workspace.snapshot().state)
            assertSame(preview, vm.state.value.previewModel)
        }
        write(psd, source)

        // Unchanged PSD preserves local texture paint.
        val painted = recolor(source).layers.first()
        workspace.editTexture(workspace.snapshot().state,
            WorkspaceTextureEdit.ReplaceImage(painted.id.raw, WorkspaceTextureImage.Raster(painted.raster)))
        assertFalse(workspace.reload(psd).applied)
        assertRecolored(vm)

        // A deleted layer stays deleted while its PSD image is unchanged; a changed one is refused.
        workspace.applyDocumentEdits(workspace.snapshot().state, "delete it",
            listOf(WorkspaceDocumentOperation("layer_delete", buildJsonObject { put("layer_id", first.id.raw) })), MutationAuthor.USER)
        val deleted = workspace.snapshot().state
        assertFalse(workspace.reload(psd).applied)
        write(psd, recolor(source))
        assertFailsWith<IllegalArgumentException> { workspace.reload(psd) }
        assertEquals(deleted, workspace.snapshot().state)
    }

    @Test fun geometryGrowthBoundsMoveAddedMiddleAndClearedLayersReloadCleanly() = editor { vm, workspace, psd ->
        nameTheTurn(workspace)
        val source = read(psd)
        // Grow pixels inside rectangle -> rebuilds mesh & preserves authored params.
        val grown = source.layers.take(2).map { layer -> layer.withPixels { it[3] = 1 } }
        write(psd, source.with(grown))
        val nodes = workspace.history().nodes.size
        assertTrue(workspace.reload(psd).applied)
        val afterGrow = vm.state.value.previewModel!!
        grown.forEach {
            assertContentEquals(it.raster.rgba, afterGrow.analysis.source.layers.single { next -> next.id == it.id }.raster.rgba)
            assertEquals(0f, MeshCoverage.uncovered(afterGrow, it.id.raw), it.id.raw)
        }
        assertEquals("My turn", afterGrow.rig.puppet.parameters.single { it.id.raw == "ParamAngleX" }.name)
        assertEquals(nodes + 1, workspace.history().nodes.size)
        assertFalse(workspace.reload(psd).applied)

        // Crop and move rectangle with same pixels -> moves mesh.
        val shift = 6
        val full = read(psd)
        fun rows(l: SourceLayer) = (0 until l.raster.height).filter { l.painted(it) }
        val original = full.layers.last { rows(it).isNotEmpty() && rows(it).last() + shift < full.heightPx - it.bounds.top }
        val top = rows(original).first(); val height = rows(original).last() - top + 1; val width = original.raster.width
        val cropped = original.with { copy(bounds = bounds.copy(top = bounds.top + top, height = height),
            raster = LayerRaster(width, height, raster.rgba.copyOfRange(top * width * 4, (top + height) * width * 4))) }
        write(psd, full.with(listOf(cropped)))
        assertTrue(workspace.reload(psd).applied)
        val moved = cropped.with { copy(bounds = bounds.copy(top = bounds.top + shift)) }
        write(psd, full.with(listOf(moved)))
        fun mesh(model: RigPreviewModel) = model.rig.puppet.drawables.first { model.rig.layerIdByDrawableId[it.id.raw] == moved.id.raw }.mesh!!.positions
        val oldMesh = mesh(vm.state.value.previewModel!!)
        assertTrue(workspace.reload(psd).applied)
        assertEquals(moved.bounds, vm.state.value.previewModel!!.analysis.source.layers.single { it.id == moved.id }.bounds)
        assertFalse(oldMesh.contentEquals(mesh(vm.state.value.previewModel!!)))

        // Added layer in middle sits strictly between neighboring draw orders.
        val cur = read(psd)
        val below = cur.layers[0]; val above = cur.layers[1]
        val added = below.with { copy(id = LayerId("lyid:9998"), name = "mid accessory") }
        write(psd, WorkspaceSourceArt(cur.widthPx, cur.heightPx, listOf(below, added, above), cur.groups))
        assertTrue(workspace.reload(psd).applied)
        val rig = vm.state.value.previewModel!!.rig
        fun drawOrderOf(layerId: String) = rig.puppet.drawables.first { rig.layerIdByDrawableId[it.id.raw] == layerId }.drawOrder
        val belowOrder = drawOrderOf(below.id.raw); val addedOrder = drawOrderOf(added.id.raw); val aboveOrder = drawOrderOf(above.id.raw)
        assertTrue(addedOrder in minOf(belowOrder, aboveOrder)..maxOf(belowOrder, aboveOrder) && addedOrder != belowOrder && addedOrder != aboveOrder)

        // Cleared PSD layer drops stale pixels.
        val cleared = added.with { copy(bounds = LayerBounds(bounds.left, bounds.top, 0, 0), raster = LayerRaster(0, 0, ByteArray(0))) }
        write(psd, read(psd).with(replaced = listOf(cleared)))
        assertTrue(workspace.reload(psd).applied)
        val actual = vm.state.value.previewModel!!.analysis.source.layers.single { it.id == added.id }.raster.rgba
        assertFalse((3 until actual.size step 4).any { actual[it].toInt() != 0 }, "Reload retained old art")

        val archive = temp.resolve("grown.psd2live")
        vm.saveProjectNow(archive)
        workspace.open(archive)
        assertEquals(0f, MeshCoverage.uncovered(vm.state.value.previewModel!!, moved.id.raw))
    }

    @Test fun hiddenEmptyFolderedLayersAndMenuLinkingWorkCleanly() = editor { vm, workspace, psd ->
        val source = read(psd)
        val (hidden, empty) = source.layers.take(2)
        write(psd, source.with(listOf(hidden.with { copy(visible = false) },
            empty.with { copy(raster = LayerRaster(raster.width, raster.height, ByteArray(raster.rgba.size))) })))
        workspace.importPsd(psd.toString(), true)
        assertFalse(vm.state.value.previewModel!!.rig.layerIdByDrawableId.values.contains(empty.id.raw))
        write(psd, source)
        workspace.reload(psd)
        val shown = vm.state.value.previewModel!!
        assertTrue(shown.rig.layerIdByDrawableId.values.containsAll(listOf(hidden.id.raw, empty.id.raw)))

        // Moving into a renamed/hidden folder keeps rig positions and toggles visibility (re-import full source so hidden layer starts visible).
        write(psd, source)
        workspace.importPsd(psd.toString(), true)
        val current = read(psd)
        fun foldered(name: String, visible: Boolean = true) = current.with(current.layers.map { it.with { copy(groupPath = name) } },
            groups = current.groups + WorkspaceSourceGroup(name, name, visible, 1f, false, LayerBlend.Normal, true))
        fun meshes() = vm.state.value.previewModel!!.rig.puppet.drawables
        val before = meshes().map { it.id.raw to it.mesh!!.positions.toList() }
        write(psd, foldered("Arms", visible = true))
        assertTrue(workspace.reload(psd).applied)
        assertEquals(before, meshes().map { it.id.raw to it.mesh!!.positions.toList() })
        assertTrue(meshes().all { it.isVisible })
        write(psd, foldered("Crossed arms", visible = false))
        assertTrue(workspace.reload(psd).applied)
        assertTrue(meshes().none { it.isVisible })
        write(psd, foldered("Crossed arms", visible = true))
        assertTrue(workspace.reload(psd).applied)
        assertEquals(before, meshes().map { it.id.raw to it.mesh!!.positions.toList() })
        assertTrue(meshes().all { it.isVisible })

        // Menu links a project without an external PSD path without adding history, then reloads colors.
        vm.setStateForTest(vm.state.value.copy(externalPsdPath = null))
        val archive = temp.resolve("legacy.psd2live")
        vm.saveProjectNow(archive)
        workspace.open(archive)
        assertNull(vm.state.value.externalPsdPath)
        val nodes = workspace.history().nodes.size
        vm.confirmUnsavedChanges = { error("A texture refresh must not ask to discard the current project") }
        suspend fun reloadFromTheMenu(done: (PSD2LiveState) -> Boolean) {
            withContext(Dispatchers.Main) { vm.reloadPsd(psd) }
            withTimeout(20_000) { vm.state.first { done(it) || it.errorMessage != null } }
            withTimeout(20_000) { vm.state.first { !it.isAnalyzing } }
            assertNull(vm.state.value.errorMessage)
        }
        reloadFromTheMenu { it.externalPsdPath != null }
        assertTrue(vm.state.value.projectDirty)
        assertEquals(nodes, workspace.history().nodes.size)
        write(psd, recolor(read(psd)))
        reloadFromTheMenu { vm.state.value.analysis!!.source.layers.first().raster.rgba.any { it == 17.toByte() } }
        assertRecolored(vm)
    }
}
