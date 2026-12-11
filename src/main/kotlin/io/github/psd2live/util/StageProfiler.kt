package io.github.psd2live.util

/**
 * Thread-safe optional profiling hook installed by `RigBuildProfile`.
 * Lower layers call [threadStage] without depending on `core`.
 */
internal object StageProfiler {
    @Volatile var enabled: Boolean = false
    @Volatile var recorder: ((String, Long) -> Unit)? = null

    inline fun <T> threadStage(name: String, block: () -> T): T {
        if (!enabled) return block()
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            recorder?.invoke("$name [${Thread.currentThread().name}]", System.nanoTime() - start)
        }
    }
}
