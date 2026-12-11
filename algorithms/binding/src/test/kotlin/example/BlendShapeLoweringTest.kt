package example

import io.github.psd2live.algorithms.binding.BlendShapeLowering
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.RigIR
import java.util.concurrent.CancellationException
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class BlendShapeLoweringTest {
    @Test fun unchangedInputIsReusedAndCancellationDoesNotPublishAResult() {
        val source = RigIR(Canvas(0f, 0f), emptyList())
        val lowering = BlendShapeLowering({ _, _ -> error("No carrier is needed") })
        assertSame(source, lowering.lawful(source))
        assertFailsWith<CancellationException> {
            BlendShapeLowering({ _, _ -> error("No carrier is needed") }) {
                throw CancellationException()
            }.lawful(source)
        }
        assertSame(source, lowering.lawful(source))
    }
}
