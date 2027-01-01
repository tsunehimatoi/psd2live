/**
 * Safe execution helpers that log or ignore non-fatal exceptions without swallowing
 * coroutine cancellations or JVM [Error] instances.
 */
package io.github.psd2live.util

import java.util.concurrent.CancellationException

inline fun runBestEffort(tag: String, block: () -> Unit) {
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        System.err.println("[psd2live] $tag failed: ${e.javaClass.simpleName}: ${e.message ?: "no details"}")
    }
}

inline fun runQuietly(block: () -> Unit) {
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
    }
}

fun AutoCloseable?.closeQuietly() {
    if (this != null) {
        runQuietly { close() }
    }
}
