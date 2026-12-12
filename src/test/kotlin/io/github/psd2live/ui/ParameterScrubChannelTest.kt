package io.github.psd2live.ui

import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.scenario.Characters
import io.github.psd2live.ui.state.DesktopWorkspace
import io.github.psd2live.ui.state.LivePoseChannel
import io.github.psd2live.ui.state.PSD2LiveViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ParameterScrubChannelTest {
	@TempDir lateinit var temp: Path

	@Test
	fun livePoseChannelTracksScrubVersionAndIteratesOverrides() {
		val channel = LivePoseChannel()
		val px = ParameterId("ParamAngleX")
		val py = ParameterId("ParamAngleY")
		channel.syncParameters(
			listOf(
				Parameter(id = px, name = "Angle X", min = -30f, max = 30f, default = 0f),
				Parameter(id = py, name = "Angle Y", min = -30f, max = 30f, default = 0f),
			),
		)
		channel.syncAuthored(mapOf(px to 2f, py to 4f))

		assertFalse(channel.hasScrub())
		val v0 = channel.scrubVersion

		channel.setScrubValues(mapOf(px to 18f), mapOf(px to 18f))
		assertTrue(channel.hasScrub())
		assertTrue(channel.scrubVersion > v0)
		assertEquals(18f, channel.readValue(px, 0f))
		assertEquals(4f, channel.readValue(py, 0f))

		val seen = mutableMapOf<ParameterId, Float>()
		channel.forEachScrubValue { id, value -> seen[id] = value }
		assertEquals(mapOf(px to 18f), seen)

		val v1 = channel.scrubVersion
		channel.clearScrubValues()
		assertFalse(channel.hasScrub())
		assertTrue(channel.scrubVersion > v1)
		assertEquals(2f, channel.readValue(px, 0f))
	}

	@Test
	fun viewModelScrubUpdatesPoseVersionCommitsOnEndAndDiscardsOnCancel() = runBlocking {
		withContext(Dispatchers.Main) {
			PSD2LiveViewModel().use { vm ->
				DesktopWorkspace(vm, temp.resolve("store")).use { workspace ->
					vm.attachWorkspace(workspace)
					val path = Characters.headPsd(temp)
					workspace.importPsd(path.toString(), discardUnsaved = true)
					withTimeout(30_000L) {
						while (vm.state.value.previewModel == null || vm.state.value.isBusy) delay(10L)
					}
					val parameter = requireNotNull(vm.state.value.previewModel?.rig?.puppet?.parameters?.firstOrNull())
					val slot = vm.liveParameterSlotOf(parameter.id)
					val initialValue = vm.state.value.parameterValues[parameter.id] ?: parameter.default
					val scrubbedA = ((parameter.min + parameter.max) * 0.5f + 5f).coerceIn(parameter.min, parameter.max)
					val scrubbedB = (parameter.min + 3f).coerceIn(parameter.min, parameter.max)

					val versionBefore = vm.parameterScrubVersion
					vm.beginParameterScrub()
					vm.setParameterValueFromPanel(parameter.id, scrubbedA)
					assertTrue(vm.hasActiveParameterScrub())
					assertTrue(vm.parameterScrubVersion > versionBefore)
					assertEquals(scrubbedA, vm.parameterScrubPose(vm.state.value, vm.state.value.parameterValues)[parameter.id])
					assertEquals(scrubbedA, vm.liveParameterValueAtSlot(slot, parameter.id, parameter.default))

					vm.endParameterScrub()
					assertFalse(vm.hasActiveParameterScrub())
					assertEquals(scrubbedA, vm.state.value.parameterValues[parameter.id])

					// Cancel after a second scrub leaves the previously committed value intact.
					vm.beginParameterScrub()
					vm.setParameterValueFromPanel(parameter.id, scrubbedB)
					assertEquals(scrubbedB, vm.parameterScrubPose(vm.state.value, vm.state.value.parameterValues)[parameter.id])
					vm.cancelParameterScrub()
					assertFalse(vm.hasActiveParameterScrub())
					assertEquals(scrubbedA, vm.liveParameterValueAtSlot(slot, parameter.id, parameter.default))
					assertEquals(scrubbedA, vm.state.value.parameterValues[parameter.id] ?: initialValue)
				}
			}
		}
	}
}
