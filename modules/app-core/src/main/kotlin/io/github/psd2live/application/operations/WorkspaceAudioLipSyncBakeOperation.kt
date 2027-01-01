/** Registers the motion_bake_lip_sync operation that bakes PCM WAV audio and vowel cues into a motion clip. */
package io.github.psd2live.application

import io.github.psd2live.core.AudioLipSyncBake
import io.github.psd2live.core.LipSyncTracks
import io.github.psd2live.algorithms.motion.MotionClip
import kotlinx.serialization.json.*
import java.nio.file.Path

const val AUDIO_LIP_SYNC_BAKE = "motion_bake_lip_sync"

fun registerAudioLipSyncBakeOperation(registry: WorkspaceOperationRegistry, workspace: WorkspaceBackend, jobs: WorkspaceJobs) {
    val schema = WorkspaceResultSchema
    val cues = schema.array(schema.obj(mapOf(
        "start" to schema.number(0), "end" to schema.number(0),
        "vowel" to schema.choices(*LipSyncTracks.VOWELS.map(Char::toString).toTypedArray()),
    )), 1, 4096)
    val vowelBindings = schema.obj(LipSyncTracks.VOWELS.associate { it.toString() to schema.handle() }, emptySet())
    WorkspaceMotionBakeOperations.register(registry, workspace, jobs, AUDIO_LIP_SYNC_BAKE,
        "Bake a local integer PCM WAV into an editable one-shot mouth-opening track from its amplitude, with closed keys at the endpoints and during silence. " +
            "Optional timed vowel_cues add A/I/U/E/O shapes using the rig's standard vowel parameters or vowel_bindings. The audio supplies timing and energy, " +
            "while vowel cues supply the labels. Supply mouth_parameter_id for a custom opening axis, closed_value/open_value for its endpoints, " +
            "gain (default 1) to scale the resulting mouth motion, and noise_floor_db (default -42 dBFS) for noisy recordings. The WAV stays local and can be played separately from time zero.",
        fields = mapOf(
            "audio_path" to schema.handle(), "mouth_parameter_id" to schema.handle(), "closed_value" to schema.number(),
            "open_value" to schema.number(), "noise_floor_db" to schema.number(-90, -10),
            "gain" to schema.number(0.01, 100), "vowel_cues" to cues, "vowel_bindings" to vowelBindings,
        ),
        required = setOf("audio_path"),
        defaultFps = 30,
    ) { queries, request, fps, checkpoint ->
        val model = requireNotNull(queries.currentPuppet()) { "Generate the rig before baking lip sync" }
        val parameters = model.parameters.associateBy { it.id.raw }
        val mouthId = request["mouth_parameter_id"]?.jsonPrimitive?.content ?: queries.resolvedMotionParameterId(LipSyncTracks.openingId)
        val mouth = requireNotNull(parameters[mouthId]) { "Mouth parameter $mouthId was not found; specify mouth_parameter_id" }
        val closed = request["closed_value"]?.jsonPrimitive?.float ?: 0f.coerceIn(mouth.min, mouth.max)
        val open = request["open_value"]?.jsonPrimitive?.float ?: mouth.max
        val cueList = request["vowel_cues"]?.jsonArray.orEmpty().map {
            val fields = it.jsonObject
            AudioLipSyncBake.Cue(fields.getValue("start").jsonPrimitive.float, fields.getValue("end").jsonPrimitive.float,
                fields.getValue("vowel").jsonPrimitive.content.single())
        }
        val bindings = request["vowel_bindings"]?.jsonObject.orEmpty()
        val vowels = cueList.map { it.vowel }.distinct().associateWith { vowel ->
            val id = bindings[vowel.toString()]?.jsonPrimitive?.content ?: queries.resolvedMotionParameterId(LipSyncTracks.vowelId(vowel))
            requireNotNull(parameters[id]) { "Vowel parameter $id was not found; specify a vowel_bindings entry for $vowel" }
        }
        val path = Path.of(request.getValue("audio_path").jsonPrimitive.content)
        val floor = request["noise_floor_db"]?.jsonPrimitive?.float ?: -42f
        val analysis = AudioLipSyncBake.analyze(path, floor, { WorkspaceMotionBakeOperations.sampleTimes(it, fps) }, checkpoint)
        val gain = request["gain"]?.jsonPrimitive?.float ?: 1f
        val envelope = if (gain == 1f) analysis else analysis.copy(opening =
            FloatArray(analysis.opening.size) { (analysis.opening[it] * gain).coerceAtMost(1f) })
        val curves = AudioLipSyncBake.curves(envelope, mouth, closed, open, cueList, vowels)
        MotionClip("audio", "Audio Lip Sync", duration = envelope.duration, fps = fps.toFloat(),
            fadeIn = 0f, fadeOut = 0f, curves = curves)
    }
}
