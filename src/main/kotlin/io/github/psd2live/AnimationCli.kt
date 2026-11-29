package io.github.psd2live

import io.github.psd2live.application.HeadlessPresentation
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceHost
import io.github.psd2live.application.WorkspaceInitialModifiers
import io.github.psd2live.core.*
import io.github.psd2live.project.MutationAuthor
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.umamo.runtime.model.Parameter
import org.umamo.runtime.model.ParameterId
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.io.path.createTempDirectory

/** Headless access to the same editable curves and history the desktop uses. */
internal object AnimationCli {
    private const val USAGE = """Usage:
  psd2live animation list <model.psd2live|model.psd>
  psd2live animation record <model> <take.json> <new.psd2live>
  psd2live animation save-template <model> <clip-id-or-name> <new-template.json>
  psd2live animation apply-template <model> <template.json> <new.psd2live> [source=target]...

Record accepts timed parameter values or controller positions. All output paths must be new.
See docs/zh/guide/ANIMATION_AUTHORING.md for examples."""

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
            require(args[0] == "save-template" || output.fileName.toString().endsWith(".psd2live", true)) {
                "Output project must end in .psd2live"
            }
        }
        val store = createTempDirectory("psd2live-animation-")
        try {
            HeadlessPresentation().use { presentation ->
                WorkspaceHost(presentation, store).use { host ->
                    presentation.attach(host)
                    when (input.fileName.toString().substringAfterLast('.').lowercase()) {
                        "psd2live" -> host.openProjectAt(input, false)
                        "psd" -> host.importPsd(input.toString(), modifiers = WorkspaceInitialModifiers.RECOMMENDED)
                        else -> error("Input must be a .psd2live project or layered .psd")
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
                            val id = MotionClips.newId(clips, host.savedProjectData().data.timelineAids.clips.keys)
                            val clip = when (args[0]) {
                                "record" -> recording(readJson(args[2]), parameters, id, clips)
                                "apply-template" -> {
                                    val template = MotionTemplate.fromJson(readJson(args[2]))
                                    val entries = args.drop(4).map {
                                        val parts = it.split('=', limit = 2)
                                        require(parts.size == 2 && parts.all(String::isNotBlank)) { "Use source=target for parameter mappings" }
                                        parts[0] to parts[1]
                                    }
                                    val targets = entries.toMap()
                                    require(targets.size == entries.size) { "Duplicate source parameter mapping" }
                                    template.instantiate(id, MotionClips.uniqueName(clips, template.name), parameters, targets)
                                }
                                else -> error("Unknown animation command")
                            }
                            host.applyDocumentEdits(requireNotNull(current.stateToken()), "Create animation: ${clip.name}",
                                listOf(WorkspaceDocumentOperation("motion_put", buildJsonObject { put("clip", MotionClips.toJson(clip)) })), MutationAuthor.USER)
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
                        }
                    }
                }
            }
        } finally {
            store.toFile().deleteRecursively()
        }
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
