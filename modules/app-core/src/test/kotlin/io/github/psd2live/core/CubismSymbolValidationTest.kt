/**
 * Verifies Cubism native symbol lookup validation requires all mandatory Core symbols.
 */
package io.github.psd2live.core

import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.util.Optional
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CubismSymbolValidationTest {
	private fun lookupOf(symbols: Collection<String>): SymbolLookup {
		val present = symbols.toSet()
		return SymbolLookup { name ->
			if (name in present) Optional.of(MemorySegment.ofAddress(1L)) else Optional.empty()
		}
	}

	@Test
	fun acceptsLookupWithAllRequiredSymbolsAndNoOptionalSymbols() {
		validateCubismLookup(lookupOf(REQUIRED_CUBISM_SYMBOLS))
	}

	@Test
	fun throwsUnsatisfiedLinkErrorWhenRequiredSymbolIsMissing() {
		for (missing in REQUIRED_CUBISM_SYMBOLS) {
			val lookup = lookupOf(REQUIRED_CUBISM_SYMBOLS.filter { it != missing })
			val error = assertFailsWith<UnsatisfiedLinkError> {
				validateCubismLookup(lookup)
			}
			assertEquals("Missing Cubism symbol: $missing", error.message)
		}
	}
}
