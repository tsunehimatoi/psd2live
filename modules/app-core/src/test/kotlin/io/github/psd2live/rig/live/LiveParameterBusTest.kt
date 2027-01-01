/**
 * Verifies [ParameterSlotTable] indexing and [LiveParameterBus] clamping, repeat wrapping,
 * overrides, locks, and bitmask flag isolation.
 */
package io.github.psd2live.rig.live

import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.ParameterRole
import io.github.psd2live.format.model.RigIR
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LiveParameterBusTest {
	private fun sampleParameters(): List<Parameter> = listOf(
		Parameter("ParamAngleX", "Angle X", -30f, 30f, 0f, keys = Floats.values(-30f, 0f, 30f)),
		Parameter("ParamAngleY", "Angle Y", -30f, 30f, 0f),
		Parameter("ParamEyeLOpen", "Eye L", 0f, 1f, 1f, keys = Floats.values(0f, 1f)),
		Parameter("ParamTurn", "Turn", -180f, 180f, 0f, repeat = true),
		Parameter("ParamSmile", "Smile", 0f, 1f, 0f, blend = true),
	)

	@Test
	fun slotTableMapsContiguousIndicesAndRoles() {
		val table = ParameterSlotTable.fromParameters(
			sampleParameters(),
			listOf(ParameterRole("EyeBlink", listOf("ParamEyeLOpen", "MissingParam"))),
		)
		assertEquals(5, table.count)
		assertEquals(0, table.slotOf("ParamAngleX"))
		assertEquals(1, table.slotOf("ParamAngleY"))
		assertEquals(2, table.slotOf("ParamEyeLOpen"))
		assertEquals(3, table.slotOf("ParamTurn"))
		assertEquals(4, table.slotOf("ParamSmile"))
		assertEquals(INVALID_SLOT, table.slotOf("NoSuchParam"))
		assertFalse("NoSuchParam" in table)
		assertTrue("ParamAngleX" in table)
		assertEquals("ParamTurn", table.idOf(3))
		assertTrue(table.isRepeat(3))
		assertTrue(table.isBlend(4))
		assertEquals(listOf(2), table.slotsForRole("EyeBlink").toList())
	}

	@Test
	fun slotTableRejectsDuplicateParameterIds() {
		assertFailsWith<IllegalArgumentException> {
			ParameterSlotTable.fromParameters(
				listOf(
					Parameter("ParamA", "A", 0f, 1f, 0f),
					Parameter("ParamA", "A dup", 0f, 1f, 0f),
				),
			)
		}
	}

	@Test
	fun busInitializesBuffersAndHandlesRepeatAndClamp() {
		val bus = LiveParameterBus(ParameterSlotTable.fromParameters(sampleParameters()))

		assertEquals(0f, bus.authoredValues[0])
		assertEquals(1f, bus.authoredValues[2])
		assertTrue(bus.isRepeat(3))
		assertFalse(bus.isRepeat(0))
		assertTrue(bus.isOnKeyStop(0))
		assertTrue(bus.isOnKeyStop(2))
		assertFalse(bus.isOnKeyStop(1))

		bus.setAuthored(0, 999f)
		assertEquals(30f, bus.authoredValues[0])
		assertTrue(bus.isOnKeyStop(0))

		bus.setAuthored(0, 12.5f)
		assertEquals(12.5f, bus.authoredValues[0])
		assertFalse(bus.isOnKeyStop(0))

		bus.setAuthored(0, Float.NaN)
		assertEquals(0f, bus.authoredValues[0])

		// Repeat parameter wraps around [-180, 180].
		bus.setAuthored(3, 185f)
		assertEquals(-175f, bus.authoredValues[3], 1e-4f)
		bus.setAuthored(3, -185f)
		assertEquals(175f, bus.authoredValues[3], 1e-4f)
		bus.setAuthored(3, 180f)
		assertEquals(180f, bus.authoredValues[3], 1e-4f)
	}

	@Test
	fun overridesAndLocksPreserveAuthoredValues() {
		val bus = LiveParameterBus(ParameterSlotTable.fromParameters(sampleParameters()))
		bus.setAuthored("ParamAngleX", 10f)
		bus.setAuthored("ParamAngleY", -5f)

		assertTrue(bus.setOverride("ParamAngleX", 20f))
		assertTrue(bus.isOverridden(0))
		assertEquals(10f, bus.authoredValues[0])
		assertEquals(20f, bus.effectiveBaseValue(0))

		bus.prepareDrivenFromAuthored()
		assertEquals(20f, bus.drivenValues[0])
		assertEquals(-5f, bus.drivenValues[1])

		// Locking slot 1 prevents driven writes from hooks, while unlocked slot 0 accepts them.
		bus.setLocked(1, true)
		assertTrue(bus.isLocked(1))
		assertFalse(bus.writeDriven(1, 25f))
		assertFalse(bus.writeDrivenAdditive(1, 5f))
		assertFalse(bus.writeDrivenMultiplied(1, 2f))
		assertEquals(-5f, bus.drivenValues[1])

		assertTrue(bus.writeDriven(0, -15f))
		assertEquals(-15f, bus.drivenValues[0])

		// Clearing override restores authored base.
		bus.clearOverride(0)
		assertFalse(bus.isOverridden(0))
		assertEquals(10f, bus.effectiveBaseValue(0))

		// Respect lock on authored writes when requested.
		assertFalse(bus.setAuthored(1, 12f, respectLock = true))
		assertEquals(-5f, bus.authoredValues[1])
		assertTrue(bus.setAuthored(1, 12f, respectLock = false))
		assertEquals(12f, bus.authoredValues[1])
	}

	@Test
	fun bitmaskFlagsDoNotClobberEachOtherAndSyncBoundMask() {
		val params = sampleParameters()
		val ir = RigIR(
			canvas = Canvas(100f, 100f),
			parameters = params,
			meshes = listOf(
				Mesh(
					id = "mesh0",
					name = "mesh0",
					parent = null,
					geometry = MeshGeometry(Floats.values(0f, 0f, 10f, 0f, 0f, 10f), Floats.values(0f, 0f, 1f, 0f, 0f, 1f), Ints.values(0, 1, 2)),
					offsets = KeyGrid(
						listOf(KeyAxis("ParamAngleX", Floats.values(-30f, 30f))),
						listOf(
							KeyCell(Ints.values(0), MeshOffsets(Floats.values(-1f, 0f, -1f, 0f, -1f, 0f))),
							KeyCell(Ints.values(1), MeshOffsets(Floats.values(1f, 0f, 1f, 0f, 1f, 0f))),
						),
					),
				),
			),
		)
		val table = ParameterSlotTable.fromRig(ir)
		val bus = LiveParameterBus(table)
		val compiled = CompiledRig.compile(ir, table)
		compiled.syncBoundParameterFlags(bus)

		assertTrue(bus.hasBindings(0))
		assertFalse(bus.hasBindings(1))

		bus.setLocked(0, true)
		bus.setKeyedAtCurrent(0, true)
		bus.setHidden(0, true)
		bus.setOverride(0, 0f)

		assertTrue(bus.isLocked(0))
		assertTrue(bus.isKeyedAtCurrent(0))
		assertTrue(bus.isHidden(0))
		assertTrue(bus.isOverridden(0))
		assertTrue(bus.hasBindings(0))
		assertTrue(bus.isOnKeyStop(0))

		bus.setHidden(0, false)
		assertFalse(bus.isHidden(0))
		assertTrue(bus.isLocked(0))
		assertTrue(bus.isKeyedAtCurrent(0))
	}
}
