/**
 * Verifies that ServiceLoader discovers the P2lrt RuntimeRigEncoder implementation.
 */
package io.github.psd2live.targets.runtime

import io.github.psd2live.format.eval.RuntimeRigEncoder
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.RigIR
import java.util.ServiceLoader
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNotNull

class P2lrtRigEncoderTest {
	@Test
	fun serviceLoaderProvidesP2lrtEncoder() {
		val encoder = ServiceLoader.load(RuntimeRigEncoder::class.java).firstOrNull()
		assertNotNull(encoder)
		val ir = RigIR(Canvas(64f, 64f), listOf(Parameter("P", "P", -1f, 1f, 0f)))
		assertContentEquals(P2lrt.write(ir), encoder.encode(ir))
	}
}
