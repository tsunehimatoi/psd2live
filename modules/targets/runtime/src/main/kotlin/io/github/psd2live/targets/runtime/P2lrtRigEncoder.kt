/** [RuntimeRigEncoder] service provider delegating to [P2lrt.write]. */
package io.github.psd2live.targets.runtime

import io.github.psd2live.format.eval.RuntimeRigEncoder
import io.github.psd2live.format.model.RigIR

/** [RuntimeRigEncoder] service provider backed by [P2lrt.write]. */
public class P2lrtRigEncoder : RuntimeRigEncoder {
	override fun encode(ir: RigIR): ByteArray = P2lrt.write(ir)
}
