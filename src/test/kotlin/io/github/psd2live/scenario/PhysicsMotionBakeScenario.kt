package io.github.psd2live.scenario

import io.github.psd2live.algorithms.motion.*
import io.github.psd2live.application.HeadlessPresentation
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceHost
import io.github.psd2live.application.WorkspaceOperationContext
import io.github.psd2live.application.WorkspaceOperations
import io.github.psd2live.application.WorkspaceReadSession
import io.github.psd2live.core.*
import io.github.psd2live.format.model.Clip
import io.github.psd2live.format.model.ClipEvent
import io.github.psd2live.format.model.CurveSegment
import io.github.psd2live.format.model.CurveTarget
import io.github.psd2live.format.model.TargetCurve
import io.github.psd2live.history.WorkspaceHistoryTree
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceRevisions
import io.github.psd2live.project.WorkspaceStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.*
import io.github.psd2live.rig.model.RigIrMapper

@org.junit.jupiter.api.Tag("integration")
class PhysicsMotionBakeScenario {
    @TempDir lateinit var temp: Path

    @Test fun physicsKeysAreEditableAndSurviveReopenAndExport() = runBlocking {
        HeadlessPresentation().use { presentation ->
            val store = WorkspaceStore(temp.resolve("store"))
            WorkspaceHost(presentation, store.root).use { host ->
                presentation.attach(host)
                val psd = Characters.headPsd(temp)
                host.importPsd(psd.toString(), false, null, null)
                val input = "ParamBakeDrive"
                val output = "ParamBakeSway"
                val source = MotionClip("drive", "Drive", loop = true, duration = 0.49f, fadeIn = 0f, fadeOut = 0f,
                    curves = listOf(MotionCurveMath.linear(input, listOf(0f to 0f, 0.2f to 25f, 0.49f to 0f))),
                    events = listOf(MotionEvent(0.2f, "turn")))
                fun operation(id: String, vararg fields: Pair<String, Any?>) = WorkspaceDocumentOperation(id, req(*fields))
                host.applyDocumentEdits(host.snapshot().state, "Prepare a driven pendulum",
                    listOf(input, output).map { id ->
                        operation("parameter_create", "parameter_id" to id, "name" to id, "min" to -30, "max" to 30, "default" to 0)
                    } + listOf(
                        operation("settings_update", "changes" to mapOf("generatePhysics" to true, "exportMoc3" to true, "exportMotions" to true)),
                        operation("physics_config", "fps" to 60),
                        operation("physics_put", "id" to "BakePendulum", "name" to "Bake pendulum",
                            "inputs" to listOf(mapOf("parameter" to input, "weight" to 100, "type" to "x")),
                            "outputs" to listOf(mapOf("parameter" to output, "vertex" to 1, "scale" to 25)),
                            "segment_count" to 2, "length" to 20),
                        WorkspaceDocumentOperation("motion_put", buildJsonObject { put("clip", MotionClips.toJson(source)) }),
                    ), MutationAuthor.USER)
                val driveCurve = MotionGenerator.curve(source.curves.single()).copy(fadeIn = .3f, fadeOut = .4f)
                val opacity = TargetCurve(CurveTarget.ModelOpacity, 0f, 1f,
                    listOf(CurveSegment.Linear(source.duration, .5f)), fadeOut = .2f)
                val materialized = Clip(source.id, source.name, "Idle", "drive", source.duration, source.fps,
                    source.loop, fadeOut = source.fadeOut, curves = listOf(driveCurve), targetCurves = listOf(opacity),
                    events = source.events.map { ClipEvent(it.time, it.value) })
                val captured = (host.captureQueries() as WorkspaceReadSession).captureSnapshot()
                val document = captured.document.copy(rigEdits = captured.document.rigEdits.copy(
                    motionSources = mapOf(source.id to AppliedMotionRecords.source(source, materialized))))
                val revision = WorkspaceRevisions.of(document)
                val expectation = host.captureProjectOpen(discardUnsaved = true)
                host.installProject(captured.projectId, null, psd, expectation.view, WorkspaceHistoryTree(document, revision, revision),
                    store, expectation, discardUnsaved = true, auxiliary = captured.auxiliary, dirty = true)
                assertEquals(materialized, RigIrCompiler.compile((host.captureQueries() as WorkspaceReadSession).captureSnapshot().model)
                    .clips.single { it.id == source.id })
                val before = host.snapshot()
                WorkspaceOperations(host).use { operations ->
                    val registry = operations.registry
                    val context = WorkspaceOperationContext(MutationAuthor.AGENT)
                    val request = req("project_id" to before.projectId, "state" to before.state, "request_id" to "physics-test",
                        "source_clip_id" to source.id, "tail_seconds" to 0.125, "fps" to 30)
                    val job = registry.invoke("motion_bake_physics", request, context).data
                    val completed = registry.invoke("job_wait", req("id" to job.getValue("id").jsonPrimitive.content,
                        "timeout_ms" to 30_000), context).data
                    assertEquals("completed", completed.getValue("status").jsonPrimitive.content, completed.toString())
                    val id = completed.getValue("result").jsonObject.getValue("clip_id").jsonPrimitive.content
                    val baked = host.motionClips().single { it.id == id }
                    assertEquals(source, host.motionClips().single { it.id == source.id })
                    assertEquals(source.curves.single(), baked.curve(input))
                    assertEquals(source.events, baked.events)
                    assertFalse(baked.loop)
                    val keys = assertNotNull(baked.curve(output)).keys
                    assertEquals(0f, keys.first().time)
                    assertEquals(0.615f, keys.last().time, 1e-6f)
                    assertTrue(keys.any { abs(it.value) > 0.1f })
                    val engine = PhysicsEngine(host.activePhysics(), PhysicsEngine.ranges(RigIrMapper.parametersToIr(host.currentPuppet()!!)), host.physicsFps().toFloat())
                    assertEquals(engine.settle(mapOf(input to 0f)).getValue(output), keys[0].value, 1e-5f)
                    for ((a, b) in keys.zipWithNext()) {
                        // At a 30 FPS key rate, the pendulum still sees the driver's intervening 60 Hz pose.
                        val dt = if (b == keys.last()) b.time - a.time else 1f / 60f
                        val steps = if (b == keys.last()) 1 else 2
                        var expected = 0f
                        for (step in 1..steps) {
                            val time = if (step == steps) b.time else a.time + dt
                            val value = MotionClips.sample(source.curves.single(), time)
                            expected = engine.step(mapOf(input to value), dt).getValue(output)
                        }
                        assertEquals(expected, b.value, 1e-5f)
                    }
                    val retry = registry.invoke("motion_bake_physics", request, context).data
                    assertEquals(job.getValue("id"), retry.getValue("id"))
                    assertEquals(2, host.motionClips().size)

                    val bakedHead = host.history().headNodeId
                    host.checkoutHistory(requireNotNull(before.historyHeadNodeId), MutationAuthor.USER)
                    assertEquals(listOf(source), host.motionClips())
                    host.checkoutHistory(bakedHead, MutationAuthor.USER)
                    assertEquals(baked, host.motionClips().single { it.id == id })
                    val archive = temp.resolve("physics.psd2live")
                    host.saveProjectAt(archive)
                    host.openProjectAt(archive, false)
                    assertEquals(baked, host.motionClips().single { it.id == id })

                    val key = keys[5].copy(value = 12f)
                    host.editMotion(host.snapshot().state, req("mode" to "set_key", "id" to id, "parameter" to output,
                        "key" to mapOf("time" to key.time, "value" to key.value)))
                    assertEquals(key.value, host.motionClips().single { it.id == id }.curve(output)!!.keys[5].value)
                    val out = Files.createDirectory(temp.resolve("export"))
                    host.exportTarget(host.snapshot().state, "moc3", out.toString(), emptyMap())
                    val motion = Files.walk(out).use { files ->
                        files.filter { it.fileName.toString().endsWith(".motion3.json") }.map {
                            Json.parseToJsonElement(Files.readString(it)).jsonObject
                        }.toList()
                    }.single { file -> file.getValue("Curves").jsonArray.any { it.jsonObject["Id"] == JsonPrimitive(output) } }
                    assertEquals(0.615f, motion.getValue("Meta").jsonObject.getValue("Duration").jsonPrimitive.float, 1e-6f)
                    val exportedCurves = motion.getValue("Curves").jsonArray.map { it.jsonObject }
                    val curve = exportedCurves.single { it["Id"] == JsonPrimitive(output) }
                    assertTrue(curve.getValue("Segments").jsonArray.any { it.jsonPrimitive.float == key.value })
                    val drive = exportedCurves.single { it["Id"] == JsonPrimitive(input) }
                    assertEquals(driveCurve.fadeIn, drive.getValue("FadeInTime").jsonPrimitive.float)
                    assertEquals(driveCurve.fadeOut, drive.getValue("FadeOutTime").jsonPrimitive.float)
                    val modelOpacity = exportedCurves.single { it["Target"] == JsonPrimitive("Model") && it["Id"] == JsonPrimitive("Opacity") }
                    assertEquals(opacity.fadeOut, modelOpacity.getValue("FadeOutTime").jsonPrimitive.float)
                    assertEquals(.5f, modelOpacity.getValue("Segments").jsonArray.last().jsonPrimitive.float)
                    assertFalse("FadeInTime" in motion.getValue("Meta").jsonObject)
                }
            }
        }
    }
}
