/**
 * Shared local CLI process execution and temporary directory cleanup utilities
 * for asset-bridge providers invoking external executables via `ProcessBuilder`.
 */
package io.github.psd2live.application.assetbridge.providers

import io.github.psd2live.application.assetbridge.AssetBridgeException
import io.github.psd2live.util.runQuietly
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.isDirectory

internal data class CliProcessResult(val exitCode: Int, val stdout: String, val stderr: String)

internal object CliProviderProcessSupport {
    private const val MAX_OUTPUT_CHARS = 16_384

    fun runProcess(
        argv: List<String>,
        workingDir: Path?,
        timeoutSeconds: Long,
        timeoutLabel: String,
        checkpoint: () -> Unit,
    ): CliProcessResult {
        val pb = ProcessBuilder(argv)
        if (workingDir != null && workingDir.isDirectory()) {
            pb.directory(workingDir.toFile())
        }
        val process = pb.start()
        val stdoutBuf = StringBuilder()
        val stderrBuf = StringBuilder()
        val outThread = Thread {
            runQuietly {
                process.inputStream.bufferedReader().use { reader ->
                    reader.forEachLine { line -> if (stdoutBuf.length < MAX_OUTPUT_CHARS) stdoutBuf.appendLine(line) }
                }
            }
        }.apply { isDaemon = true; start() }
        val errThread = Thread {
            runQuietly {
                process.errorStream.bufferedReader().use { reader ->
                    reader.forEachLine { line -> if (stderrBuf.length < MAX_OUTPUT_CHARS) stderrBuf.appendLine(line) }
                }
            }
        }.apply { isDaemon = true; start() }

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        try {
            while (!process.waitFor(100, TimeUnit.MILLISECONDS)) {
                checkpoint()
                if (System.nanoTime() > deadline) {
                    process.destroyForcibly()
                    throw AssetBridgeException("$timeoutLabel timed out after ${timeoutSeconds}s", retryable = true)
                }
            }
        } catch (t: Throwable) {
            if (process.isAlive) process.destroyForcibly()
            throw t
        } finally {
            outThread.join(500)
            errThread.join(500)
        }
        return CliProcessResult(process.exitValue(), stdoutBuf.toString().trim(), stderrBuf.toString().trim())
    }

    fun deleteRecursively(dir: Path) {
        if (!dir.exists()) return
        Files.walk(dir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { runQuietly { Files.deleteIfExists(it) } }
        }
    }
}
