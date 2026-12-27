package io.github.psd2live.project

import io.github.psd2live.document.*
import io.github.psd2live.application.WorkspaceDocumentCommands
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceModifierPlan
import io.github.psd2live.application.WorkspacePreviewBuilder
import io.github.psd2live.application.WorkspaceRuntime
import io.github.psd2live.rig.model.RigIrMapper
import io.github.psd2live.core.AtlasPagePng
import io.github.psd2live.core.IrGeometryEvaluator
import io.github.psd2live.document.PipelineConfig
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.core.RigGeometryTools
import io.github.psd2live.core.RigIrCompiler
import io.github.psd2live.document.RigParameterEdit
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.compile.Compiler
import io.github.psd2live.format.compile.ExportOptions
import io.github.psd2live.format.model.*
import io.github.psd2live.targets.cubism.Cmo3Target
import io.github.psd2live.targets.cubism.Moc3Target
import io.github.psd2live.targets.runtime.P2lrtTarget
import io.github.psd2live.targets.web.WebTarget
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.targets.cubism.cmo3.Cmo3Import
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.targets.cubism.moc3.format.Moc3
import io.github.psd2live.targets.cubism.moc3.import.Moc3Import
import io.github.psd2live.rig.model.RigDeformationEvaluator
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetModel
import java.awt.image.BufferedImage
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.UUID
import java.util.prefs.Preferences
import kotlin.test.*

class GeometryBendTest {
    @TempDir lateinit var temp: Path

    private val type = BendAlgorithmPlugin.TYPE
    private val parameter = "ParamInput"
    private val poses = listOf(-1f, -.5f, 0f, .5f, 1f)
    private val testTarget = ModifierTarget("mesh", "mesh")

    @Test fun laterBendsConsumeThePreviousGeometryInStackOrder() {
        val input = keyedRig()
        val stack = RigModifierStack().add(type, 1, listOf(testTarget), config(55), id = "first")
            .add(type, 1, listOf(testTarget), config(-25), id = "second")
        val evaluator = RigModifierAlgorithms.evaluator(stack = stack)
        val prefix = evaluator.evaluate(input, stack.prefix(1)).rig
        val suffix = RigModifierStack(instances = stack.instances.drop(1))
        val expected = evaluator.evaluate(prefix, suffix).rig
        val evaluated = evaluator.evaluate(input, stack)
        assertEquals(expected, evaluated.rig)
        for (entry in evaluated.entries) {
            assertEquals(ModifierStatus.ACTIVE, entry.status)
            assertEquals(listOf(ModifierContribution("mesh", "mesh", ModifierChange.MODIFIED)), entry.contributions)
        }
        assertNotEquals(expected, evaluator.evaluate(input, stack.move("second", 0)).rig)
    }

    @org.junit.jupiter.api.Tag("integration")
    @Test fun archivedWorkerMatchesTheInProcessBend() {
        val input = keyedRig()
        val artifact = assertNotNull(BundledAlgorithmArtifacts.find(type, 1))
        val stack = RigModifierStack().add(type, 1, listOf(testTarget), config(-25))
        val instance = stack.instances.single()
        val canonical = RigModifierAlgorithms.evaluator(stack = stack).evaluate(input, stack).rig
        val preferences = Preferences.userRoot().node("bend-worker/" + UUID.randomUUID())
        try {
            val store = ModifierPluginStore(temp.resolve("packages"), preferences)
            BundledAlgorithmArtifacts.retain(store, listOf(artifact))
            val installed = store.snapshot().single()
            val worker = ModifierPluginWorkers.evaluate(installed, BendAlgorithmPlugin.algorithm, input, instance, {}, store)
            assertEquals(canonical, worker)
        } finally {
            ModifierPluginWorkers.stop(artifact.reference)
            preferences.removeNode()
        }
    }

    @Test fun workspacePlansBendAndReplaysItAfterDisableApplyAndReopen(): Unit = runBlocking {
        val project = SyntheticProject(temp.resolve("source"), 1, 12, 1)
        val config = PipelineConfig(atlasSize = 64, meshSpacing = 8, rigEdits = RigEditOverlay(
            parameterEdits = listOf(RigParameterEdit(parameter, "Input", -1f, 1f, 0f, created = true)),
            modifierStack = RigModifierStack().toJson()))
        val document = project.tree.head().snapshot.copy(settings = WorkspaceSettingsCodec.encode(config), rigEdits = config.rigEdits)
        val builder = WorkspacePreviewBuilder()
        val original = builder.build(document)
        val runtime = WorkspaceRuntime<RigPreviewModel>({ builder.build(it) }, rebuildFrom = { doc, previous -> builder.build(doc, previous) })
        runtime.install(runtime.state.value.state, SyntheticProject.PROJECT, document, original)
        val commands = WorkspaceDocumentCommands(runtime)
        suspend fun edit(operation: String, request: JsonObject) {
            val now = runtime.capture()
            commands.execute(now.projectId, now.state, operation, listOf(WorkspaceDocumentOperation(operation, request)), MutationAuthor.USER)
        }

        val id = original.rig.puppet.drawables.single().id.raw
        val plan = WorkspaceModifierPlan.prepare(runtime.capture(), buildJsonObject {
            put("type", type)
            putJsonArray("targets") { addJsonObject { put("kind", "mesh"); put("id", id) } }
        })
        val entry = plan.getValue("entries").jsonArray.single().jsonObject
        val modifierId = entry.getValue("id").jsonPrimitive.content
        edit("modifier_add", entry)
        val generated = runtime.capture()
        assertNotEquals(RigIrCompiler.compile(original).meshes.single().geometry,
            RigIrCompiler.compile(generated.model).meshes.single().geometry)
        val points = RigGeometryTools.geometry(generated.model.rig.puppet, "mesh", id, emptyMap()).points
        val corrected = points.copyOf().apply { this[0] += .25f }
        val correction = buildJsonObject {
            put("op", "canvas_geometry")
            put("kind", "mesh")
            put("id", id)
            put("edit_stage", "modifier:$modifierId")
            put("correction_mode", "delta")
            put("preserve_image", false)
            putJsonObject("key") {}
            put("points", JsonArray(corrected.map(::JsonPrimitive)))
        }
        commands.executeJournal(generated.projectId, generated.state, "Correct Bend", JsonArray(listOf(correction)), MutationAuthor.USER)
        val bent = runtime.capture()
        val expected = RigIrCompiler.compile(bent.model)
        assertEquals(setOf(modifierId), RigModifierStack.fromJson(bent.document.rigEdits.modifierStack!!).overrides.keys)
        assertPositions(corrected, RigGeometryTools.geometry(bent.model.rig.puppet, "mesh", id, emptyMap()).points)
        assertEquals(document.source, bent.document.source)
        assertEquals(document.rigEdits.authoringJournal, bent.document.rigEdits.authoringJournal)

        edit("modifier_enable", buildJsonObject { put("id", modifierId); put("enabled", false) })
        assertEquals(RigIrCompiler.compile(original), RigIrCompiler.compile(runtime.capture().model))
        edit("modifier_enable", buildJsonObject { put("id", modifierId); put("enabled", true) })
        assertEquals(expected, RigIrCompiler.compile(runtime.capture().model))
        val beforeInvalid = runtime.capture().state
        assertFailsWith<IllegalArgumentException> {
            edit("modifier_update", buildJsonObject { put("id", modifierId); put("type", type); put("config", config(120)) })
        }
        assertEquals(beforeInvalid, runtime.capture().state)

        edit("modifier_apply", buildJsonObject { put("id", modifierId); put("scope", "selected") })
        val applied = runtime.capture()
        val appliedStack = RigModifierStack.fromJson(applied.document.rigEdits.modifierStack!!)
        // Clean Apply exit: applying an index-0 modifier with no unapplied upstream promotes to a clean prefix apply.
        assertTrue(appliedStack.instances.isEmpty())
        assertTrue(appliedStack.appliedNodes.isEmpty())
        assertTrue(appliedStack.retiredIds.isEmpty())
        assertTrue(appliedStack.appliedCapabilities.isEmpty())
        assertEquals(expected, RigIrCompiler.compile(applied.model))

        var parent = project.tree.head().node.id
        var liveNode = parent
        for ((label, snapshot) in listOf("Bend" to bent.document, "Apply Bend" to applied.document)) {
            val revision = WorkspaceRevisions.of(snapshot)
            project.tree.commit(parent, snapshot, revision, revision, label, "user")
            parent = project.tree.head().node.id
            if (snapshot === bent.document) liveNode = parent
        }
        project.store.persistHistory(SyntheticProject.PROJECT, project.tree.state())
        val saved = temp.resolve("bend.psd2live")
        ProjectRepository(writeHeadCache = false).save(project.capture().copy(persistFullHistory = true), saved)
        ProjectRepository().open(saved).use { reopened ->
            val reloaded = reopened.history.head().snapshot
            assertEquals(applied.document.rigEdits.modifierStack, reloaded.rigEdits.modifierStack)
            assertEquals(expected, RigIrCompiler.compile(WorkspacePreviewBuilder().build(reloaded)))
            val live = reopened.history.selectionAt(liveNode).snapshot
            assertEquals(bent.document.rigEdits.modifierStack, live.rigEdits.modifierStack)
            assertEquals(expected, RigIrCompiler.compile(WorkspacePreviewBuilder().build(live)))
        }
        assertTrue(RigModifierStack.fromJson(runtime.capture().document.rigEdits.modifierStack!!).instances.isEmpty())
        assertEquals(expected, RigIrCompiler.compile(WorkspacePreviewBuilder().build(runtime.capture().document)))
    }

    @Test fun cubismReadbackMatchesPosedBendAtKeysAndIntermediateValues() {
        val ir = bakedRig()
        val output = mutableMapOf<String, ByteArray>()
        Compiler.export(Cmo3Target(), ir, ExportOptions("bend")) { name, bytes -> output[name] = bytes }
        Compiler.export(Moc3Target, ir, ExportOptions("bend")) { name, bytes -> output[name] = bytes }
        val cmo3 = Cmo3.read(output.getValue("bend.cmo3"))
        val moc3 = Moc3.read(output.getValue("bend.moc3"))
        val expected = RigIrMapper.fromIr(ir)
        val editable = RigIrMapper.fromIr(Cmo3Import.fromModelSource(cmo3.root as CModelSource))
        val runtime = RigIrMapper.fromIr(Moc3Import.fromMocDocument(moc3, null))
        for (pose in poses) {
            assertPositions(world(expected, pose), world(editable, pose))
            assertPositions(world(expected, pose), world(runtime, pose))
        }
    }

    @Test fun runtimeExportWritesBakedGeometry() {
        val output = mutableMapOf<String, ByteArray>()
        val bent = bakedRig()
        Compiler.export(P2lrtTarget, bent, ExportOptions("bend")) { name, bytes -> output[name] = bytes }
        val bytes = output.getValue("bend.p2lrt")
        assertContentEquals("P2LRT".encodeToByteArray(), bytes.copyOf(5))
        val original = mutableMapOf<String, ByteArray>()
        Compiler.export(P2lrtTarget, keyedRig(), ExportOptions("bend")) { name, data -> original[name] = data }
        assertFalse(bytes.contentEquals(original.getValue("bend.p2lrt")))
    }

    @org.junit.jupiter.api.Tag("integration")
    @Test fun wasmRuntimeReadsTheBakedP2lrtAtKeysAndIntermediateValues() {
        val ir = bakedRig()
        val output = mutableMapOf<String, ByteArray>()
        Compiler.export(P2lrtTarget, ir, ExportOptions("bend")) { name, bytes -> output[name] = bytes }
        Compiler.export(WebTarget, ir, ExportOptions("web")) { name, bytes -> output[name] = bytes }
        val rig = Files.write(temp.resolve("bend.p2lrt"), output.getValue("bend.p2lrt"))
        val wasm = Files.write(temp.resolve("p2l_runtime.wasm"), output.getValue("p2l_runtime.wasm"))
        val script = Files.writeString(temp.resolve("read-bend.cjs"), """
            const fs = require("node:fs");
            const [wasmPath, rigPath, ...poses] = process.argv.slice(2);
            const rt = new WebAssembly.Instance(new WebAssembly.Module(fs.readFileSync(wasmPath))).exports;
            const bytes = fs.readFileSync(rigPath);
            const input = rt.p2l_alloc(bytes.length);
            new Uint8Array(rt.memory.buffer, input, bytes.length).set(bytes);
            const error = rt.p2l_alloc(512);
            const rig = rt.p2l_rig_load(input, bytes.length, error, 512);
            if (!rig) throw new Error(new TextDecoder().decode(new Uint8Array(rt.memory.buffer, error, 512)));
            const count = rt.p2l_mesh_vertex_count(rig, 0);
            const frames = poses.map(pose => {
                new Float32Array(rt.memory.buffer, rt.p2l_parameter_values(rig), 1)[0] = Number(pose);
                rt.p2l_evaluate(rig);
                return Array.from(new Float32Array(rt.memory.buffer, rt.p2l_mesh_vertices(rig, 0), count * 2));
            });
            console.log(JSON.stringify(frames));
            rt.p2l_rig_free(rig);
        """.trimIndent())
        val command = listOf("node", script.toString(), wasm.toString(), rig.toString()) + poses.map(Float::toString)
        val process = try {
            ProcessBuilder(command).redirectErrorStream(true).start()
        } catch (_: IOException) {
            assumeTrue(false, "Node.js is required for WebAssembly roundtrip")
            return
        }
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), "WebAssembly roundtrip timed out")
            val result = process.inputStream.bufferedReader().use { it.readText() }
            assertEquals(0, process.exitValue(), result)
            val frames = Json.parseToJsonElement(result).jsonArray
            assertEquals(poses.size, frames.size)
            IrGeometryEvaluator.open(ir).use { editor ->
                for ((index, pose) in poses.withIndex()) {
                    val expected = editor.evaluate(mapOf(parameter to pose)).positions.getValue(testTarget.id)
                    val actual = frames[index].jsonArray.map { it.jsonPrimitive.float }.toFloatArray()
                    assertPositions(expected, actual)
                }
            }
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private fun keyedRig(): RigIR = sharedKeyedRig

    private fun bakedRig(): RigIR = sharedBakedRig

    companion object {
        private val sharedKeyedRig: RigIR by lazy {
            val positions = Floats.values(0f, 0f, 2f, 0f, 1f, 4f)
            val keys = listOf(-1f, 0f, 1f)
            val offsets = KeyGrid(listOf(KeyAxis("ParamInput", Floats.values(*keys.toFloatArray()))), keys.mapIndexed { i, value ->
                KeyCell(Ints.values(i), MeshOffsets(Floats.values(0f, 0f, 0f, 0f, value, value * .4f)))
            })
            val mesh = Mesh("mesh", "Mesh", null,
                geometry = MeshGeometry(positions, Floats.values(0f, 0f, 1f, 0f, .5f, 1f), Ints.values(0, 1, 2)),
                offsets = offsets, page = 0)
            val texture = Bytes.wrap(AtlasPagePng.canonical(BufferedImage(8, 8, BufferedImage.TYPE_INT_ARGB)))
            RigIR(Canvas(8f, 8f), listOf(Parameter("ParamInput", "Input", -1f, 1f, 0f)),
                rootChildren = listOf(ChildRef.MeshRef(mesh.id)), meshes = listOf(mesh),
                renderRoot = RenderGroup(null, RigIR.DEFAULT_DRAW_ORDER, listOf(RenderMesh(mesh.id))),
                textures = Textures(listOf(TexturePage(8, 8, texture)), mapOf(mesh.id to 0)))
        }

        private val sharedBakedRig: RigIR by lazy {
            val stack = RigModifierStack().add(BendAlgorithmPlugin.TYPE, 1, listOf(ModifierTarget("mesh", "mesh")), buildJsonObject { put("angleDegrees", 35) })
            RigModifierAlgorithms.evaluator(stack = stack).evaluate(sharedKeyedRig, stack).rig
        }
    }

    private fun world(model: PuppetModel, pose: Float): FloatArray =
        RigDeformationEvaluator().evaluate(model, mapOf(ParameterId(parameter) to pose)).worldPositions.values.single()

    private fun assertPositions(expected: FloatArray, actual: FloatArray) {
        assertEquals(expected.size, actual.size)
        expected.indices.forEach { assertEquals(expected[it], actual[it], .0001f, "vertex component $it") }
    }

    private fun config(angle: Int) = buildJsonObject { put("angleDegrees", angle) }
}
