package io.github.psd2live.format.eval

import java.io.File
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.util.Optional
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class P2lRuntimeValidationTest {
	private fun lookupOf(symbols: Collection<String>): SymbolLookup {
		val present = symbols.toSet()
		return SymbolLookup { name ->
			if (name in present) Optional.of(MemorySegment.ofAddress(1L)) else Optional.empty()
		}
	}

	private fun abi(major: Int, minor: Int): Int = (major shl 16) or (minor and 0xffff)

	@Test
	fun rejectsMissingAbiSymbolWithoutCallingReader() {
		var readerCalled = false
		val lookup = lookupOf(P2lRuntime.REQUIRED_SYMBOLS.filter { it != "p2l_abi_version" })
		val valid = P2lRuntime.validateLookup(lookup) {
			readerCalled = true
			abi(P2lRuntime.ABI_MAJOR, P2lRuntime.ABI_MINOR)
		}
		assertFalse(valid)
		assertFalse(readerCalled)
	}

	@Test
	fun rejectsIncompatibleAbiVersions() {
		val lookup = lookupOf(P2lRuntime.REQUIRED_SYMBOLS)
		assertFalse(P2lRuntime.validateLookup(lookup) { abi(P2lRuntime.ABI_MAJOR - 1, P2lRuntime.ABI_MINOR) })
		assertFalse(P2lRuntime.validateLookup(lookup) { abi(P2lRuntime.ABI_MAJOR + 1, P2lRuntime.ABI_MINOR) })
		assertFalse(P2lRuntime.validateLookup(lookup) { abi(P2lRuntime.ABI_MAJOR, P2lRuntime.ABI_MINOR - 1) })
	}

	@Test
	fun rejectsLibraryMissingAnyRequiredSymbol() {
		val compatibleAbi = abi(P2lRuntime.ABI_MAJOR, P2lRuntime.ABI_MINOR)
		for (missing in listOf("p2l_rig_load", "p2l_part_composite", "p2l_sim_reset")) {
			val lookup = lookupOf(P2lRuntime.REQUIRED_SYMBOLS.filter { it != missing })
			assertFalse(
				P2lRuntime.validateLookup(lookup) { compatibleAbi },
				"Expected lookup missing $missing to be rejected",
			)
		}
	}

	@Test
	fun acceptsCompatibleAbiWithAllRequiredSymbols() {
		val lookup = lookupOf(P2lRuntime.REQUIRED_SYMBOLS)
		assertTrue(P2lRuntime.validateLookup(lookup) { abi(P2lRuntime.ABI_MAJOR, P2lRuntime.ABI_MINOR) })
		assertTrue(P2lRuntime.validateLookup(lookup) { abi(P2lRuntime.ABI_MAJOR, P2lRuntime.ABI_MINOR + 1) })
	}

	@Test
	fun loadReturnsNullForMissingOrInvalidLibrary() {
		assertNull(P2lRuntime.load(null))
		assertNull(P2lRuntime.load(File("definitely-missing-p2l-runtime.invalid")))
	}
}
