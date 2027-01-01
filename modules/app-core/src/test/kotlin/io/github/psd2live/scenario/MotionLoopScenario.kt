/** Integration tests for repeating parameters, closed motion loops, trajectories, auto-keying, and Cubism export. */
package io.github.psd2live.scenario

import io.github.psd2live.core.*
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.targets.cubism.cmo3.Cmo3Import
import io.github.psd2live.targets.cubism.cmo3.format.Cmo3
import io.github.psd2live.targets.cubism.cmo3.format.model.custom.CModelSource
import io.github.psd2live.targets.cubism.moc3.format.Moc3
import io.github.psd2live.targets.cubism.moc3.format.moc.MocVersion
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test

/**
 * A spinning wheel and a looping head turn: a repeating parameter keyed a turn past its range, a loop closed so it has
 * no seam, undone, replayed and reopened, then exported for the default Cubism 5.0 and for 5.3. The motion3 keeps the
 * unwrapped spin and the loop flag, the moc3 the repeat flag, and the head's path through the turn is the path the
 * editor draws.
 */
@org.junit.jupiter.api.Tag("integration")
class MotionLoopScenario {
	@TempDir lateinit var temp: Path

	@Test fun repeatingSpinAndClosedLoopReplayReopenAndExport() = Studio.run(temp, Characters.head(physics = false), setOf(Studio.Check.REPLAY)) {
		edits("a repeating wheel axis and a looping motion",
			"parameter_create" to req("parameter_id" to "ParamWheel", "name" to "Wheel", "min" to 0, "max" to 360, "default" to 0, "repeat" to true),
			"motion_create" to req("id" to "spin", "name" to "Spin"),
			"motion_properties" to req("id" to "spin", "loop" to true, "duration" to 1))
		edits("spin a turn and a half, and turn the head",
			"motion_set_key" to req("id" to "spin", "parameter" to "ParamWheel", "key" to mapOf("time" to 0, "value" to 0, "interpolation" to "LINEAR")),
			"motion_set_key" to req("id" to "spin", "parameter" to "ParamWheel", "key" to mapOf("time" to 0.5, "value" to 540)),
			"motion_set_key" to req("id" to "spin", "parameter" to "ParamAngleZ", "key" to mapOf("time" to 0, "value" to -20, "out" to listOf(0.3, 6))),
			"motion_set_key" to req("id" to "spin", "parameter" to "ParamAngleZ", "key" to mapOf("time" to 0.5, "value" to 20)))
		fun clip() = now.document.rigEdits.motionClips.single { it.id == "spin" }
		expect("keyed", clip().curve("ParamWheel")!!.keys.last().value == 540f) { "a repeating axis lost its key past the range" }
		val frame = boundedPreviewPose(MotionClips.sampleAll(clip(), 0.5), now.model.rig.puppet.parameters)
		expect("keyed", kotlin.math.abs(frame.getValue(ParameterId("ParamWheel")) - 180f) < 1e-3f) { "540 plays as ${frame[ParameterId("ParamWheel")]}, not 180" }
		expect("keyed", MotionLoops.seams(clip(), now.model.rig.puppet.parameters) == setOf("ParamWheel", "ParamAngleZ")) {
			"seams before closing: ${MotionLoops.seams(clip(), now.model.rig.puppet.parameters)}"
		}

		edit("close the loop", "motion_close_loop", req("id" to "spin"))
		expect("closed", MotionLoops.seams(clip(), now.model.rig.puppet.parameters).isEmpty()) { "a seam remains: ${clip().curves}" }
		val spin = clip().curve("ParamWheel")!!.keys
		expect("closed", spin.last().time == 1f && spin.last().value == 720f) { "the spin ends at ${spin.last()}, not two turns on at the end" }
		val head = clip().curve("ParamAngleZ")!!.keys
		val leaving = head.first().outHandle.y / (head.first().outHandle.x * (head[1].time - head[0].time))
		val arriving = -head.last().inHandle.y / (head.last().inHandle.x * (head.last().time - head[head.size - 2].time))
		expect("closed", head.last().value == -20f && kotlin.math.abs(leaving - arriving) < 1e-3f) {
			"the head returns to ${head.last().value} at slope $arriving, leaving at $leaving"
		}
		undo("undo the close")
		expect("undone", MotionLoops.seams(clip(), now.model.rig.puppet.parameters).isNotEmpty()) { "undo left the loop closed" }
		redo("redo the close")

		// The editor's trajectory of the face through the head turn.
		val track = MotionTrajectory.sample(now.model.rig.puppet, clip(), meshes("face").toSet(), null, emptyMap())!!
		val xs = (0 until track.size).map { track.points[it * 2] }
		expect("trajectory", track.size == 31 && xs.max() - xs.min() > 1f) { "the face's path spans ${xs.max() - xs.min()} over ${track.size} frames" }
		expect("trajectory", kotlin.math.abs(track.points[0] - track.points[(track.size - 1) * 2]) < 1e-3f) { "a closed loop ends where it starts" }

		// Auto-key over the spin keys the turn the curve is on, not the wrapped value the pose shows.
		val turning = MotionClips.sample(clip().curve("ParamWheel")!!, 0.75f)
		val shown = MotionLoops.wrap(turning, 0f, 360f) + 10f
		kotlinx.coroutines.runBlocking {
			io.github.psd2live.application.WorkspacePoseCommands(runtime).execute(now.projectId, now.state, "main",
				req("values" to mapOf("ParamWheel" to shown), "auto_key" to mapOf("clip_id" to "spin", "time" to 0.75)), io.github.psd2live.project.MutationAuthor.USER)
		}
		val keyed = clip().curve("ParamWheel")!!.keys.single { kotlin.math.abs(it.time - 0.75f) < 1e-4f }.value
		expect("auto key", kotlin.math.abs(keyed - (turning + 10f)) < 1e-2f) { "auto-key wrote $keyed over a curve at $turning, not ${turning + 10f}" }

		reopen()
		expect("reopened", clip().curve("ParamWheel")!!.keys.last().value == 720f) { "the spin changed on reopen" }
		// Every Cubism target carries the repeat, so the default 5.0 exports the spin just as 5.3 does.
		exportsTheSpin(MocVersion.V50)
		settings("target Cubism 5.3", req("runtimeTarget" to "Cubism53"))
		exportsTheSpin(MocVersion.V53)
	}

	/**
	 * The moc3 of [version] and the cmo3 keep the wheel's repeat flag, the motion3 its keys past the range and the loop
	 * flag, and the loss report names neither the parameter nor a curve of the motion.
	 */
	private fun Studio.exportsTheSpin(version: MocVersion) {
		for (target in listOf("moc3", "vtube-studio")) {
			val what = "the Cubism ${version.editorRange} $target"
			val files = export(target, name = "export $what")
			val named = losses.filter { loss -> loss.getValue("object").jsonPrimitive.content.let { "ParamWheel" in it || it.startsWith("spin/") } }
			expect("export", named.isEmpty()) { "$what report names the spin: $named" }
			val moc = Moc3.read(Files.readAllBytes(files.single { it.toString().endsWith(".moc3") }))
			expect("export", moc.version == version) { "$what is a ${moc.version} file" }
			expect("export", moc.parameters.single { it.id == "ParamWheel" }.repeats) { "$what lost the repeat flag" }
			val motion = files.filter { it.toString().endsWith(".motion3.json") }
				.map { Json.parseToJsonElement(Files.readString(it)).jsonObject }
				.single { json -> json.getValue("Curves").jsonArray.any { it.jsonObject.getValue("Id").jsonPrimitive.content == "ParamWheel" } }
			expect("export", motion.getValue("Meta").jsonObject.getValue("Loop").jsonPrimitive.boolean) { "$what lost the loop flag" }
			val segments = motion.getValue("Curves").jsonArray.map { it.jsonObject }.single { it.getValue("Id").jsonPrimitive.content == "ParamWheel" }
				.getValue("Segments").jsonArray.map { it.jsonPrimitive.float }
			expect("export", segments.any { it == 720f } && segments.any { it == 540f }) { "$what clamped the spin: $segments" }
		}
		val cmo3 = export("cmo3", name = "export the Cubism ${version.editorRange} cmo3").single { it.toString().endsWith(".cmo3") }
		val source = Cmo3Import.fromModelSource(Cmo3.read(Files.readAllBytes(cmo3)).root as CModelSource)
		expect("export", source.parameters.single { it.id == "ParamWheel" }.repeat) { "the Cubism ${version.editorRange} cmo3 lost the repeat flag" }
	}
}
