/** Integration tests for physics pendulum and PCM audio lip-sync motion baking, reopen, editing, and motion3 export. */
package io.github.psd2live.scenario

import io.github.psd2live.agent.AgentToolCatalog
import io.github.psd2live.agent.AgentToolProfile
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
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import javax.sound.sampled.*
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.*
import io.github.psd2live.rig.model.RigIrMapper

/**
 * End-to-end motion baking for both physics pendulum dynamics and PCM audio lip-sync + vowel cues:
 * MCP job execution, idempotency/validation, exact stepping & timing, undo/redo, save/reopen,
 * post-bake key editing, and `.motion3.json` export.
 */
@org.junit.jupiter.api.Tag("integration")
class PhysicsMotionBakeScenario {
    @TempDir lateinit var temp: Path

    @Test fun physicsAndAudioLipSyncBakeSurviveUndoReopenAndMotion3Export() = runBlocking {
        HeadlessPresentation().use { presentation ->
            val store = WorkspaceStore(temp.resolve("store"))
            WorkspaceHost(presentation, store.root).use { host ->
                presentation.attach(host)
                val psd = Characters.headPsd(temp)
                host.importPsd(psd.toString(), false, null, null)
                val input = "ParamBakeDrive"
                val output = "ParamBakeSway"
                val jaw = "ParamBakeJaw"
                val vowelA = "ParamBakeA"
                val vowelO = "ParamBakeO"
                val source = MotionClip("drive", "Drive", loop = true, duration = 0.49f, fadeIn = 0f, fadeOut = 0f,
                    curves = listOf(MotionCurveMath.linear(input, listOf(0f to 0f, 0.2f to 25f, 0.49f to 0f))),
                    events = listOf(MotionEvent(0.2f, "turn")))
                fun operation(id: String, vararg fields: Pair<String, Any?>) = WorkspaceDocumentOperation(id, req(*fields))
                host.applyDocumentEdits(host.snapshot().state, "Prepare driven pendulum and mouth bake axes",
                    listOf(input, output).map { id ->
                        operation("parameter_create", "parameter_id" to id, "name" to id, "min" to -30, "max" to 30, "default" to 0)
                    } + listOf(jaw, vowelA, vowelO).map { id ->
                        operation("parameter_create", "parameter_id" to id, "name" to id,
                            "min" to if (id == jaw) -0.25 else 0, "max" to 1, "default" to 0)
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

                WorkspaceOperations(host).use { operations ->
                    val registry = operations.registry
                    val context = WorkspaceOperationContext(MutationAuthor.AGENT)

                    // 1. Physics motion bake: exact 60Hz sub-stepping at 30fps keys + retry idempotency + undo/redo.
                    val beforePhysics = host.snapshot()
                    val physReq = req("project_id" to beforePhysics.projectId, "state" to beforePhysics.state, "request_id" to "physics-test",
                        "source_clip_id" to source.id, "tail_seconds" to 0.125, "fps" to 30)
                    val job = registry.invoke("motion_bake_physics", physReq, context).data
                    val completed = registry.invoke("job_wait", req("id" to job.getValue("id").jsonPrimitive.content,
                        "timeout_ms" to 30_000), context).data
                    assertEquals("completed", completed.getValue("status").jsonPrimitive.content, completed.toString())
                    val physicsClipId = completed.getValue("result").jsonObject.getValue("clip_id").jsonPrimitive.content
                    val bakedPhysics = host.motionClips().single { it.id == physicsClipId }
                    assertEquals(source, host.motionClips().single { it.id == source.id })
                    assertEquals(source.curves.single(), bakedPhysics.curve(input))
                    assertEquals(source.events, bakedPhysics.events)
                    assertFalse(bakedPhysics.loop)
                    val keys = assertNotNull(bakedPhysics.curve(output)).keys
                    assertEquals(0f, keys.first().time)
                    assertEquals(0.615f, keys.last().time, 1e-6f)
                    assertTrue(keys.any { abs(it.value) > 0.1f })
                    val engine = PhysicsEngine(host.activePhysics(), PhysicsEngine.ranges(RigIrMapper.parametersToIr(host.currentPuppet()!!)), host.physicsFps().toFloat())
                    assertEquals(engine.settle(mapOf(input to 0f)).getValue(output), keys[0].value, 1e-5f)
                    for ((a, b) in keys.zipWithNext()) {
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
                    assertEquals(job.getValue("id"), registry.invoke("motion_bake_physics", physReq, context).data.getValue("id"))
                    assertEquals(2, host.motionClips().size)

                    val bakedHead = host.history().headNodeId
                    host.checkoutHistory(requireNotNull(beforePhysics.historyHeadNodeId), MutationAuthor.USER)
                    assertEquals(listOf(source), host.motionClips())
                    host.checkoutHistory(bakedHead, MutationAuthor.USER)
                    assertEquals(bakedPhysics, host.motionClips().single { it.id == physicsClipId })

                    // 2. Audio PCM lip-sync bake + vowel cues + missing file refusal.
                    val wav = wave(temp.resolve("speech-envelope.wav"))
                    val agent = AgentToolCatalog(operations.registry, host, AgentToolProfile.CORE)
                    suspend fun bakeAudio(request: JsonObject): JsonObject = assertNotNull(
                        agent.tools.getValue("workspace_call").handler(buildJsonObject {
                            put("operation", "motion_bake_lip_sync"); put("request", request); put("wait_ms", 30_000)
                        }).structuredContent)
                    val beforeAudio = host.snapshot()
                    val audioFields = req("state" to beforeAudio.state, "audio_path" to wav.toString(),
                        "mouth_parameter_id" to jaw, "closed_value" to -0.25, "open_value" to 0.75,
                        "vowel_bindings" to mapOf("A" to vowelA, "O" to vowelO),
                        "vowel_cues" to listOf(mapOf("start" to 0.10, "end" to 0.34, "vowel" to "A"),
                            mapOf("start" to 0.54, "end" to 0.80, "vowel" to "O")))
                    val invalid = bakeAudio(JsonObject(audioFields + ("audio_path" to JsonPrimitive(temp.resolve("missing.wav").toString()))))
                    assertNotNull(invalid["error"] ?: invalid["data"]?.jsonObject?.get("error"), invalid.toString())
                    assertEquals(beforeAudio.state, host.snapshot().state)

                    val audioResponse = bakeAudio(audioFields)
                    assertEquals(JsonPrimitive(true), audioResponse["ok"], audioResponse.toString())
                    val audioClipId = audioResponse.getValue("data").jsonObject.getValue("result").jsonObject.getValue("clip_id").jsonPrimitive.content
                    val bakedAudio = host.motionClips().single { it.id == audioClipId }
                    assertEquals(setOf(jaw, vowelA, vowelO), bakedAudio.curves.map { it.parameterId }.toSet())
                    assertEquals(0.925f, bakedAudio.duration, 1e-6f)
                    assertEquals(30f, bakedAudio.fps)
                    val opening = assertNotNull(bakedAudio.curve(jaw))
                    fun sample(parameter: String, time: Float) = MotionClips.sample(bakedAudio.curve(parameter)!!, time)
                    for (silence in listOf(0f, 0.05f, 0.45f, 0.87f, bakedAudio.duration)) {
                        assertEquals(-0.25f, sample(jaw, silence), 1e-6f)
                        assertEquals(0f, sample(vowelA, silence), 1e-6f)
                        assertEquals(0f, sample(vowelO, silence), 1e-6f)
                    }
                    assertTrue(sample(jaw, 0.23f) > 0.15f && sample(jaw, 0.67f) > sample(jaw, 0.23f) + 0.25f)
                    assertTrue(sample(vowelA, 0.23f) > 0.5f && sample(vowelA, 0.67f) == 0f)
                    assertTrue(sample(vowelO, 0.67f) > 0.8f && sample(vowelO, 0.23f) == 0f)

                    // 3. Save/reopen preserves both baked clips; edit keys and verify .motion3.json exports.
                    val archive = temp.resolve("baked.psd2live")
                    host.saveProjectAt(archive)
                    host.openProjectAt(archive, false)
                    assertEquals(bakedPhysics, host.motionClips().single { it.id == physicsClipId })
                    assertEquals(bakedAudio, host.motionClips().single { it.id == audioClipId })

                    val physKey = keys[5].copy(value = 12f)
                    host.editMotion(host.snapshot().state, req("mode" to "set_key", "id" to physicsClipId, "parameter" to output,
                        "key" to mapOf("time" to physKey.time, "value" to physKey.value)))
                    val audioKey = opening.keys.first { it.time >= 0.23f }
                    host.editMotion(host.snapshot().state, req("mode" to "set_key", "id" to audioClipId, "parameter" to jaw,
                        "key" to mapOf("time" to audioKey.time, "value" to 0.42)))

                    val out = Files.createDirectory(temp.resolve("export"))
                    host.exportTarget(host.snapshot().state, "moc3", out.toString(), emptyMap())
                    val motions = Files.walk(out).use { files ->
                        files.filter { it.fileName.toString().endsWith(".motion3.json") }.map {
                            Json.parseToJsonElement(Files.readString(it)).jsonObject
                        }.toList()
                    }
                    val physMotion = motions.single { file -> file.getValue("Curves").jsonArray.any { it.jsonObject["Id"] == JsonPrimitive(output) } }
                    assertEquals(0.615f, physMotion.getValue("Meta").jsonObject.getValue("Duration").jsonPrimitive.float, 1e-6f)
                    val exportedCurves = physMotion.getValue("Curves").jsonArray.map { it.jsonObject }
                    assertTrue(exportedCurves.single { it["Id"] == JsonPrimitive(output) }.getValue("Segments").jsonArray.any { it.jsonPrimitive.float == physKey.value })
                    val drive = exportedCurves.single { it["Id"] == JsonPrimitive(input) }
                    assertEquals(driveCurve.fadeIn, drive.getValue("FadeInTime").jsonPrimitive.float)
                    assertEquals(driveCurve.fadeOut, drive.getValue("FadeOutTime").jsonPrimitive.float)
                    val modelOpacity = exportedCurves.single { it["Target"] == JsonPrimitive("Model") && it["Id"] == JsonPrimitive("Opacity") }
                    assertEquals(opacity.fadeOut, modelOpacity.getValue("FadeOutTime").jsonPrimitive.float)
                    assertEquals(.5f, modelOpacity.getValue("Segments").jsonArray.last().jsonPrimitive.float)
                    assertFalse("FadeInTime" in physMotion.getValue("Meta").jsonObject)

                    val audioMotion = motions.single { file -> file.getValue("Curves").jsonArray.any { it.jsonObject["Id"] == JsonPrimitive(jaw) } }
                    assertEquals(bakedAudio.duration, audioMotion.getValue("Meta").jsonObject.getValue("Duration").jsonPrimitive.float, 1e-6f)
                    assertTrue(audioMotion.getValue("Curves").jsonArray.single { it.jsonObject["Id"] == JsonPrimitive(jaw) }.jsonObject
                        .getValue("Segments").jsonArray.any { it.jsonPrimitive.float == 0.42f })
                }
            }
        }
    }

    /** Known-level bursts with opposite stereo polarity and exact silent intervals, including a partial final frame. */
    private fun wave(path: Path): Path {
        val rate = 8_000
        val frames = 7_400
        val data = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (frame in 0 until frames) {
            val amplitude = when (frame) {
                in 800 until 2720 -> 0.18
                in 4320 until 6400 -> 0.62
                else -> 0.0
            }
            val sample = (amplitude * Short.MAX_VALUE * sin(2 * PI * 200 * frame / rate)).toInt()
            data.putShort(sample.toShort()).putShort((-sample).toShort())
        }
        AudioInputStream(ByteArrayInputStream(data.array()), AudioFormat(rate.toFloat(), 16, 2, true, false), frames.toLong()).use {
            AudioSystem.write(it, AudioFileFormat.Type.WAVE, path.toFile())
        }
        return path
    }
}
