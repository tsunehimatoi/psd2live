/**
 * Verifies that out-of-bounds moc3 geometry table accesses fail with IllegalArgumentException.
 */
package io.github.psd2live.targets.cubism.moc3.format.decode

import kotlin.test.Test
import kotlin.test.assertFailsWith

class MocBoundsTest {
	@Test
	fun shortGeometryTableIsAParseError() {
		assertFailsWith<IllegalArgumentException> { FloatArray(2).mocSlice(0, 4) }
		assertFailsWith<IllegalArgumentException> { IntArray(1).mocAt(3) }
	}
}
