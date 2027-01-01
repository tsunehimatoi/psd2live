/** Standalone worker entry point for the built-in geometry bend algorithm. */
package io.github.psd2live.algorithms.geometry

import io.github.psd2live.algorithm.worker.AlgorithmWorker

/** Runs the same Bend algorithm for documents that retain an older bundled payload. */
object GeometryWorker {
    @JvmStatic fun main(args: Array<String>) {
        AlgorithmWorker.run(mapOf(("builtin.67656f6d657472792e62656e64.v1/bend" to 1) to BendAlgorithm()))
    }
}
