/** CLI entry point running the binding plugin module in the algorithm worker process. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.algorithm.worker.AlgorithmWorker

object ExpressionWorker {
    @JvmStatic fun main(args: Array<String>) {
        AlgorithmWorker.run(BindingPluginModule.algorithms)
    }
}
