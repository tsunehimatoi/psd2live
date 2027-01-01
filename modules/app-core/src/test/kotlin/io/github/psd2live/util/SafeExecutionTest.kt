/**
 * Unit tests for [runBestEffort], [runQuietly], and [closeQuietly].
 */
package io.github.psd2live.util

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.CancellationException as JdkCancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException as CoroutinesCancellationException

class SafeExecutionTest {
    private fun captureErr(block: () -> Unit): String {
        val original = System.err
        val buffer = ByteArrayOutputStream()
        val captured = PrintStream(buffer, true, StandardCharsets.UTF_8)
        System.setErr(captured)
        return try {
            block()
            captured.flush()
            buffer.toString(StandardCharsets.UTF_8)
        } finally {
            System.setErr(original)
            captured.close()
        }
    }

    @Test
    fun runBestEffortExecutesNormalBlockWithoutLogging() {
        var ran = false
        val err = captureErr {
            runBestEffort("normal-op") { ran = true }
        }
        assertTrue(ran)
        assertEquals("", err)
    }

    @Test
    fun runBestEffortLogsExceptionWithTagAndDoesNotThrow() {
        val err = captureErr {
            runBestEffort("save-cache") { throw IllegalStateException("disk full") }
        }
        assertTrue(err.contains("[psd2live] save-cache failed:"), "Actual stderr: $err")
        assertTrue(err.contains("IllegalStateException: disk full"), "Actual stderr: $err")
    }

    @Test
    fun runBestEffortUsesFallbackWhenMessageIsNull() {
        val err = captureErr {
            runBestEffort("cleanup") { throw RuntimeException() }
        }
        assertTrue(err.contains("[psd2live] cleanup failed: RuntimeException: no details"), "Actual stderr: $err")
    }

    @Test
    fun runBestEffortRethrowsCancellationExceptions() {
        assertFailsWith<JdkCancellationException> {
            runBestEffort("cancel-jdk") { throw JdkCancellationException("cancelled") }
        }
        assertFailsWith<CoroutinesCancellationException> {
            runBestEffort("cancel-coroutines") { throw CoroutinesCancellationException("cancelled") }
        }
    }

    @Test
    fun runBestEffortRethrowsErrors() {
        assertFailsWith<AssertionError> {
            runBestEffort("fatal") { throw AssertionError("boom") }
        }
    }

    @Test
    fun runQuietlyExecutesNormalBlock() {
        var ran = false
        val err = captureErr {
            runQuietly { ran = true }
        }
        assertTrue(ran)
        assertEquals("", err)
    }

    @Test
    fun runQuietlyIgnoresExceptionWithoutPrinting() {
        val err = captureErr {
            runQuietly { throw IOException("ignored") }
        }
        assertEquals("", err)
    }

    @Test
    fun runQuietlyRethrowsCancellationException() {
        assertFailsWith<JdkCancellationException> {
            runQuietly { throw JdkCancellationException("cancelled") }
        }
    }

    @Test
    fun runQuietlyRethrowsErrors() {
        assertFailsWith<AssertionError> {
            runQuietly { throw AssertionError("boom") }
        }
    }

    @Test
    fun closeQuietlyHandlesNullNormalExceptionAndError() {
        val nullResource: AutoCloseable? = null
        nullResource.closeQuietly()

        var closed = false
        val okResource = AutoCloseable { closed = true }
        okResource.closeQuietly()
        assertTrue(closed)

        val err = captureErr {
            val failingResource = AutoCloseable { throw IOException("close failed") }
            failingResource.closeQuietly()
        }
        assertEquals("", err)

        assertFailsWith<AssertionError> {
            val fatalResource = AutoCloseable { throw AssertionError("fatal close") }
            fatalResource.closeQuietly()
        }
    }
}
