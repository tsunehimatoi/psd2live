/** Headless CLI for listing, recording, templating, and baking animation clips. */
package io.github.psd2live

import io.github.psd2live.algorithms.motion.*
import io.github.psd2live.application.AUDIO_LIP_SYNC_BAKE
import io.github.psd2live.application.PHYSICS_MOTION_BAKE
import io.github.psd2live.application.HeadlessPresentation
import io.github.psd2live.application.WorkspaceBackend
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceOperationContext
import io.github.psd2live.application.WorkspaceOperations
import io.github.psd2live.application.WorkspaceHost
import io.github.psd2live.application.WorkspaceInitialModifiers
import io.github.psd2live.core.*
import io.github.psd2live.project.MutationAuthor
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID
import kotlin.io.path.createTempDirectory

/** Headless access to the same editable curves and history the desktop uses. */
object AnimationCli {
    private const val USAGE = """Usage:
  p2l animation list <model.psd2live|model.p2l|model.psd>
  p2l animation record <model> <take.json> <new.psd2live>
  p2l animation save-template <model> <clip-id-or-name> <new-template.json>
  p2l animation apply-template <model> <template.json> <new.psd2live> [source=target]...
  p2l animation bake-physics <model> <clip-id-or-name> <new.psd2live> [fps] [tail-seconds]
  p2l animation bake-lip <model> <audio.wav> <new.psd2live> [fps] [gain] [mouth-parameter]

Defaults:
  bake-physics: fps=30, tail-seconds=1.5
  bake-lip:     fps=30, gain=1.0, mouth-parameter=ParamMouthOpenY

Output & Input Formats:
  - `list` writes pretty-printed JSON to stdout; all other commands write plain status text.
  - All output file paths (<new.psd2live>, <new-template.json>) must not already exist.
  - Minimal <take.json> example:
      {"name":"nod","fps":30,"samples":[{"time":0.0,"values":{"ParamAngleY":0}},{"time":0.5,"values":{"ParamAngleY":-15}}]}

Exit codes: 0 success, 1 runtime failure, 2 usage error."""

    private val json = Json { prettyPrint = true }

    fun run(arguments: List<String>): Int {
        val args = arguments.drop(1)
        if (args.firstOrNull() in setOf("-h", "--help")) {
            println(USAGE)
            return 0
        }
        val command = args.firstOrNull()
        val valid = when (command) {
            "list" -> args.size == 2
            "record", "save-template" -> args.size == 4
            "apply-template" -> args.size >= 4
            "bake-physics" -> args.size in 4..6
            "bake-lip" -> args.size in 4..7
            else -> false
        }
        if (!valid) {
            System.err.println(USAGE)
            return 2
        }
        return try {
            System.setProperty("java.awt.headless", "true")
            runBlocking { execute(args) }
            0
        } catch (failure: Exception) {
            System.err.println("Animation failed: ${failure.message ?: failure.javaClass.simpleName}")
            1
        }
    }

    private suspend fun execute(args: List<String>) {
        val input = Path.of(args[1]).toAbsolutePath().normalize()
        val output = args.getOrNull(3)?.let { Path.of(it).toAbsolutePath().normalize() }
        if (output != null) {
            require(output != input && !Files.exists(output, java.nio.file.LinkOption.NOFOLLOW_LINKS)) { "An existing file cannot be replaced: $output" }
            require(args[0] == "save-template" || io.github.psd2live.util.P2lEnv.isProjectFile(output)) {
                "Output project must end in .psd2live or .p2l"
            }
        }
        val store = createTempDirectory("psd2live-animation-")
        try {
            HeadlessPresentation().use { presentation ->
                WorkspaceHost(presentation, store).use { host ->
                    presentation.attach(host)
                    when (input.fileName.toString().substringAfterLast('.').lowercase()) {
                        "psd2live", "p2l" -> host.openProjectAt(input, false)
                        "psd" -> host.importPsd(input.toString(), modifiers = WorkspaceInitialModifiers.RECOMMENDED)
                        else -> error("Input must be a .psd2live/.p2l project or layered .psd")
                    }
                    val current = host.captureQueries()
                    val parameters = requireNotNull(current.currentPuppet()) { "Input has no rig" }.parameters
                    val clips = current.motionClips()
                    when (args[0]) {
                        "list" -> {
                            print(json.encodeToString(buildJsonObject {
                                putJsonArray("parameters") { parameters.forEach { add(buildJsonObject {
                                    put("id", it.id.raw); put("name", it.name); put("min", it.min); put("default", it.default); put("max", it.max)
                                }) } }
                                putJsonArray("clips") { clips.forEach { add(buildJsonObject { put("id", it.id); put("name", it.name) }) } }
                            }))
                            println()
                        }
                        "save-template" -> {
                            val clip = requireClip(clips, args[2])
                            Files.writeString(requireNotNull(output), json.encodeToString(MotionTemplate.capture(clip, parameters).toJson()) + "\n",
                                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                            println("Saved template for ${clip.name} to $output")
                        }
                        else -> {
                            val state = requireNotNull(current.stateToken())
                            val clip = when (args[0]) {
                                "bake-physics" -> {
                                    val source = requireClip(clips, args[2])
                                    bake(host, state, PHYSICS_MOTION_BAKE, buildJsonObject {
                                        put("source_clip_id", source.id)
                                        args.getOrNull(4)?.let { put("fps", it.toInt()) }
                                        args.getOrNull(5)?.let { put("tail_seconds", it.toFloat()) }
                                    })
                                }
                                "bake-lip" -> {
                                    val id = args.getOrNull(6) ?: current.resolvedMotionParameterId(LipSyncTracks.openingId)
                                    val mouth = requireNotNull(parameters.find { it.id.raw == id }) {
                                        "Mouth opening parameter $id is missing; specify its ID from animation list"
                                    }
                                    bake(host, state, AUDIO_LIP_SYNC_BAKE, buildJsonObject {
                                        put("audio_path", Path.of(args[2]).toAbsolutePath().normalize().toString())
                                        args.getOrNull(4)?.let { put("fps", it.toInt()) }
                                        put("gain", args.getOrNull(5)?.toFloat() ?: 3f)
                                        put("mouth_parameter_id", id)
                                        put("closed_value", mouth.min)
                                    })
                                }
                                else -> {
                                    val id = MotionClips.newId(clips, host.savedProjectData().data.timelineAids.clips.keys)
                                    val authored = when (args[0]) {
                                        "record" -> recording(readJson(args[2]), parameters, id, clips)
                                        "apply-template" -> applyTemplate(args, parameters, clips, id)
                                        else -> error("Unknown animation command")
                                    }
                                    host.applyDocumentEdits(state, "Create animation: ${authored.name}",
                                        listOf(WorkspaceDocumentOperation("motion_put", buildJsonObject {
                                            put("clip", MotionClips.toJson(authored))
                                        })), MutationAuthor.USER)
                                    authored
                                }
                            }
                            val destination = requireNotNull(output)
                            val stage = Files.createTempDirectory(destination.parent, ".psd2live-animation-")
                            try {
                                val archive = stage.resolve(destination.fileName)
                                host.saveProjectAt(archive)
                                Files.move(archive, destination)
                            } finally {
                                stage.toFile().deleteRecursively()
                            }
                            println("Saved ${clip.name} (${clip.id}, ${clip.curves.size} tracks) to $destination")
                            if (args[0] == "bake-physics") {
                                println("For Cubism baked playback, export with --set physics=false to use the sampled tracks.")
                            }
                        }
                    }
                }
            }
        } finally {
            store.toFile().deleteRecursively()
        }
    }

    private suspend fun bake(host: WorkspaceBackend, state: String, operation: String, fields: JsonObject): MotionClip =
        WorkspaceOperations(host).use { operations ->
            val context = WorkspaceOperationContext(MutationAuthor.USER)
            val request = buildJsonObject {
                fields.forEach { (key, value) -> put(key, value) }
                put("state", state)
                put("project_id", requireNotNull(host.snapshot().projectId))
                put("request_id", UUID.randomUUID().toString())
            }
            val registry = operations.registry
            val started = registry.invoke(operation, request, context).data
            val waitRequest = buildJsonObject { put("id", started.getValue("id")) }
            var job = started
            while (!job.getValue("terminal").jsonPrimitive.boolean) {
                job = registry.invoke("job_wait", waitRequest, context).data
            }
            check(job.getValue("status").jsonPrimitive.content == "completed") {
                job["error"]?.jsonObject?.get("message")?.jsonPrimitive?.content ?: job.getValue("message").jsonPrimitive.content
            }
            val id = job.getValue("result").jsonObject.getValue("clip_id").jsonPrimitive.content
            host.motionClips().single { it.id == id }
        }

    private fun applyTemplate(args: List<String>, parameters: List<Parameter>, clips: List<MotionClip>, id: String): MotionClip {
        val template = MotionTemplate.fromJson(readJson(args[2]))
        val entries = args.drop(4).map {
            val parts = it.split('=', limit = 2)
            require(parts.size == 2 && parts.all(String::isNotBlank)) { "Use source=target for parameter mappings" }
            parts[0] to parts[1]
        }
        val targets = entries.toMap()
        require(targets.size == entries.size) { "Duplicate source parameter mapping" }
        return template.instantiate(id, MotionClips.uniqueName(clips, template.name), parameters, targets)
    }

    private fun requireClip(clips: List<MotionClip>, selector: String): MotionClip =
        clips.firstOrNull { it.id == selector }
            ?: requireNotNull(clips.singleOrNull { it.name.equals(selector, ignoreCase = true) }) { "Motion not found: $selector" }

    private fun readJson(file: String): JsonObject {
        val path = Path.of(file)
        require(Files.isRegularFile(path) && Files.size(path) <= 16 * 1024 * 1024) { "Supply a JSON file of at most 16 MiB: $path" }
        return json.parseToJsonElement(Files.readString(path)).jsonObject
    }

    private fun recording(take: JsonObject, parameters: List<Parameter>, id: String, clips: List<MotionClip>): MotionClip {
        val recording = ParameterMotionRecording(parameters, take["fps"]?.jsonPrimitive?.int ?: 30)
        val controller = take["controller"]?.jsonObject?.let { config ->
            fun targets(axis: String): List<ParameterControlTarget> = config[axis]?.jsonArray.orEmpty().map { raw ->
                val target = raw.jsonObject
                ParameterControlTarget(target.getValue("parameter").jsonPrimitive.content, target.getValue("negative").jsonPrimitive.float,
                    target.getValue("center").jsonPrimitive.float, target.getValue("positive").jsonPrimitive.float)
            }
            ParameterController(targets("horizontal"), targets("vertical"))
        }
        for (raw in take.getValue("samples").jsonArray) {
            val sample = raw.jsonObject
            val values = sample["values"]?.jsonObject.orEmpty().map { (key, value) -> ParameterId(key) to value.jsonPrimitive.float }.toMap()
            val axes = if ("x" in sample || "y" in sample) requireNotNull(controller) { "A pad sample needs controller targets" }
                .pose(sample["x"]?.jsonPrimitive?.float ?: 0f, sample["y"]?.jsonPrimitive?.float ?: 0f, parameters) else emptyMap()
            require(axes.isNotEmpty() || values.isNotEmpty()) { "A sample needs axis positions or parameter values" }
            recording.sample(sample.getValue("time").jsonPrimitive.float, axes + values)
        }
        val name = MotionClips.uniqueName(clips, take["name"]?.jsonPrimitive?.content ?: "Controller Take")
        return recording.finish(id, name, take.getValue("duration").jsonPrimitive.float)
    }
}
