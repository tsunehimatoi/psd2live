package io.github.psd2live.scenario

import io.github.psd2live.agent.AgentToolCatalog
import io.github.psd2live.agent.AgentToolProfile
import io.github.psd2live.application.*
import io.github.psd2live.core.MotionClips
import io.github.psd2live.project.MutationAuthor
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
import kotlin.math.sin
import kotlin.test.*

@org.junit.jupiter.api.Tag("integration")
class AudioLipSyncBakeScenario {
    @TempDir lateinit var temp: Path

    @Test fun pcmDrivesEditableMouthAndCueTracksWithOriginalTiming() = runBlocking {
        HeadlessPresentation().use { presentation ->
            WorkspaceHost(presentation, temp.resolve("store")).use { host ->
                presentation.attach(host)
                host.importPsd(Characters.headPsd(temp).toString(), false, null, null)
                val jaw = "ParamBakeJaw"
                val vowelA = "ParamBakeA"
                val vowelO = "ParamBakeO"
                host.applyDocumentEdits(host.snapshot().state, "Author custom mouth axes",
                    listOf(jaw, vowelA, vowelO).map { id ->
                        WorkspaceDocumentOperation("parameter_create", req("parameter_id" to id, "name" to id,
                            "min" to if (id == jaw) -0.25 else 0, "max" to 1, "default" to 0))
                    } + WorkspaceDocumentOperation("settings_update", req("changes" to mapOf("exportMoc3" to true, "exportMotions" to true))),
                    MutationAuthor.USER)
                val wav = wave(temp.resolve("speech-envelope.wav"))
                WorkspaceOperations(host).use { operations ->
                    val agent = AgentToolCatalog(operations.registry, host, AgentToolProfile.CORE)
                    suspend fun bake(request: JsonObject): JsonObject {
                        val reply = agent.tools.getValue("workspace_call").handler(buildJsonObject {
                            put("operation", "motion_bake_lip_sync"); put("request", request); put("wait_ms", 30_000)
                        })
                        return assertNotNull(reply.structuredContent)
                    }
                    val before = host.snapshot()
                    val fields = req("state" to before.state, "audio_path" to wav.toString(),
                        "mouth_parameter_id" to jaw, "closed_value" to -0.25, "open_value" to 0.75,
                        "vowel_bindings" to mapOf("A" to vowelA, "O" to vowelO),
                        "vowel_cues" to listOf(mapOf("start" to 0.10, "end" to 0.34, "vowel" to "A"),
                            mapOf("start" to 0.54, "end" to 0.80, "vowel" to "O")))
                    val invalid = bake(JsonObject(fields + ("audio_path" to JsonPrimitive(temp.resolve("missing.wav").toString()))))
                    assertNotNull(invalid["error"] ?: invalid["data"]?.jsonObject?.get("error"), invalid.toString())
                    assertEquals(before.state, host.snapshot().state)
                    assertTrue(host.motionClips().isEmpty())

                    val response = bake(fields)
                    assertEquals(JsonPrimitive(true), response["ok"], response.toString())
                    val result = response.getValue("data").jsonObject.getValue("result").jsonObject
                    val id = result.getValue("clip_id").jsonPrimitive.content
                    val clip = host.motionClips().single { it.id == id }
                    assertEquals(setOf(jaw, vowelA, vowelO), clip.curves.map { it.parameterId }.toSet())
                    assertEquals(0.925f, clip.duration, 1e-6f)
                    assertEquals(30f, clip.fps)
                    val opening = assertNotNull(clip.curve(jaw))
                    assertEquals(0f, opening.keys.first().time)
                    assertEquals(clip.duration, opening.keys.last().time)
                    fun sample(parameter: String, time: Float) = MotionClips.sample(clip.curve(parameter)!!, time)
                    for (silence in listOf(0f, 0.05f, 0.45f, 0.87f, clip.duration)) {
                        assertEquals(-0.25f, sample(jaw, silence), 1e-6f)
                        assertEquals(0f, sample(vowelA, silence), 1e-6f)
                        assertEquals(0f, sample(vowelO, silence), 1e-6f)
                    }
                    val quiet = sample(jaw, 0.23f)
                    val loud = sample(jaw, 0.67f)
                    assertTrue(quiet > 0.15f && loud > quiet + 0.25f, "quiet=$quiet, loud=$loud")
                    assertTrue(sample(vowelA, 0.23f) > 0.5f)
                    assertEquals(0f, sample(vowelA, 0.67f))
                    assertTrue(sample(vowelO, 0.67f) > 0.8f)
                    assertEquals(0f, sample(vowelO, 0.23f))

                    val archive = temp.resolve("lip-sync.psd2live")
                    host.saveProjectAt(archive)
                    host.openProjectAt(archive, false)
                    assertEquals(clip, host.motionClips().single { it.id == id })
                    val key = opening.keys.first { it.time >= 0.23f }
                    host.editMotion(host.snapshot().state, req("mode" to "set_key", "id" to id, "parameter" to jaw,
                        "key" to mapOf("time" to key.time, "value" to 0.42)))
                    val out = Files.createDirectory(temp.resolve("export"))
                    host.exportTarget(host.snapshot().state, "moc3", out.toString(), emptyMap())
                    val motion = Files.walk(out).use { files ->
                        files.filter { it.fileName.toString().endsWith(".motion3.json") }.map {
                            Json.parseToJsonElement(Files.readString(it)).jsonObject
                        }.toList()
                    }.single { file -> file.getValue("Curves").jsonArray.any { it.jsonObject["Id"] == JsonPrimitive(jaw) } }
                    assertEquals(clip.duration, motion.getValue("Meta").jsonObject.getValue("Duration").jsonPrimitive.float, 1e-6f)
                    val curve = motion.getValue("Curves").jsonArray.single { it.jsonObject["Id"] == JsonPrimitive(jaw) }.jsonObject
                    assertTrue(curve.getValue("Segments").jsonArray.any { it.jsonPrimitive.float == 0.42f })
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
