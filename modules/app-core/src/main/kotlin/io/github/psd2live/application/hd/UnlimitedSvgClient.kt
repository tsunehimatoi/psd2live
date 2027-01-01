/** HTTP client for the local Unlimited-SVG vectorization service with cross-process file locking. */
package io.github.psd2live.application

import java.io.IOException
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.ValueLayout
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.Flow
import java.net.URI
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*

fun interface HdInference {
    fun vectorize(png: ByteArray, repetitionPenalty: Double, checkpoint: () -> Unit): String
}

class HdHttpError(val status: Int) : IOException("SVG inference HTTP " + status)

/** Host settings are local configuration, never taken from a project or model response. */
class UnlimitedSvgClient(
    private val endpoint: URI = URI(System.getProperty("psd2live.svg.endpoint", "http://127.0.0.1:7864")),
    private val lockPath: Path = configuredLock(),
    private val timeoutMs: Int = Integer.getInteger("psd2live.svg.timeoutMs", 720_000),
    private val backoffMs: Long = 5_000,
) : HdInference {
    private class PosixLock {
        private val linker = Linker.nativeLinker()
        private val stdlib = linker.defaultLookup()
        private val errnoLayout = Linker.Option.captureStateLayout()
        private val errnoHandle = errnoLayout.varHandle(MemoryLayout.PathElement.groupElement("errno"))
        private val openHandle = linker.downcallHandle(
            stdlib.find("open").orElseThrow { UnsatisfiedLinkError("open") },
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT),
            Linker.Option.firstVariadicArg(2),
        )
        private val flockHandle = linker.downcallHandle(
            stdlib.find("flock").orElseThrow { UnsatisfiedLinkError("flock") },
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT),
            Linker.Option.captureCallState("errno"),
        )
        private val closeHandle = linker.downcallHandle(
            stdlib.find("close").orElseThrow { UnsatisfiedLinkError("close") },
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT),
        )

        fun open(path: String, flags: Int): Int = Arena.ofConfined().use { arena ->
            openHandle.invokeExact(arena.allocateFrom(path), flags) as Int
        }

        fun flock(fd: Int, operation: Int): Pair<Int, Int> = Arena.ofConfined().use { arena ->
            val state = arena.allocate(errnoLayout)
            val result = flockHandle.invokeExact(state, fd, operation) as Int
            val errno = if (result == 0) 0 else errnoHandle.get(state, 0L) as Int
            result to errno
        }

        fun close(fd: Int): Int = closeHandle.invokeExact(fd) as Int
    }

    private val http by lazy {
        HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofMillis(timeoutMs.toLong())).build()
    }

    private fun limitedBody(): HttpResponse.BodySubscriber<ByteArray> {
        val delegate = HttpResponse.BodySubscribers.ofByteArray()
        return object : HttpResponse.BodySubscriber<ByteArray> by delegate {
            private lateinit var subscription: Flow.Subscription
            private var received = 0L
            override fun onSubscribe(value: Flow.Subscription) {
                subscription = value
                delegate.onSubscribe(value)
            }
            override fun onNext(item: List<ByteBuffer>) {
                received += item.sumOf { it.remaining().toLong() }
                if (received > WorkspaceVectorDrawing.MAX_LENGTH) {
                    subscription.cancel()
                    delegate.onError(IOException("SVG response exceeds the drawing limit"))
                } else delegate.onNext(item)
            }
        }
    }

    override fun vectorize(png: ByteArray, repetitionPenalty: Double, checkpoint: () -> Unit): String {
        require(endpoint.scheme in setOf("http", "https") && endpoint.host != null && endpoint.userInfo == null && timeoutMs > 0)
        require(png.size <= 16 * 1024 * 1024)
        val uri = endpoint.resolve("/v1/vectorize?temperature=0&top_p=1&top_k=0&max_tokens=32768&repetition_penalty=" + repetitionPenalty)
        for (attempt in 0..5) {
            checkpoint()
            try {
                return locked(checkpoint) {
                    val request = HttpRequest.newBuilder(uri)
                        .header("Origin", uri.scheme + "://" + uri.rawAuthority)
                        .header("Content-Type", "image/png")
                        .timeout(Duration.ofMillis(timeoutMs.toLong()))
                        .POST(HttpRequest.BodyPublishers.ofByteArray(png)).build()
                    // The client supplies Host and the publisher's exact Content-Length.
                    val response = HdExchangeCapture.send(request, png) { http.send(request) { limitedBody() } }
                    if (response.statusCode() != 200) throw HdHttpError(response.statusCode())
                    response.body().decodeToString(throwOnInvalidSequence = true)
                }
            } catch (failure: HdHttpError) {
                if (failure.status != 503 || attempt == 5) throw failure
            }
            var delay = minOf(120_000L, backoffMs * (1L shl attempt))
            while (delay > 0) {
                checkpoint()
                val slice = minOf(delay, 100L)
                Thread.sleep(slice)
                delay -= slice
            }
        }
        error("Exhausted inference attempts")
    }

    private fun <T> locked(checkpoint: () -> Unit, action: () -> T): T {
        Files.createDirectories(lockPath.toAbsolutePath().parent)
        Files.newByteChannel(lockPath, CREATE, WRITE).close()
        if (isWindows) return FileChannel.open(lockPath, WRITE).use { channel ->
            while (true) {
                checkpoint()
                val lock = try { channel.tryLock() } catch (_: java.nio.channels.OverlappingFileLockException) { null }
                if (lock != null) return lock.use { action() }
                Thread.sleep(100)
            }
            @Suppress("UNREACHABLE_CODE") error("Lock unavailable")
        }
        // Java FileLock uses POSIX record locks on Linux. Python fcntl.flock and util-linux flock
        // use a separate namespace. Use the same kernel flock on this open file description.
        val fd = libc.open(lockPath.toAbsolutePath().toString(), 2) // O_RDWR, also valid for exclusive locks on NFS
        if (fd < 0) throw IOException("Cannot open SVG inference lock")
        try {
            while (true) {
                checkpoint()
                val (rc, errno) = libc.flock(fd, 2 or 4) // LOCK_EX | LOCK_NB
                if (rc == 0) return action()
                if (errno !in setOf(4, 11, 35)) throw IOException("Cannot lock SVG inference queue (errno " + errno + ")")
                Thread.sleep(100)
            }
        } finally { libc.close(fd) }
    }

    companion object {
        fun configuredLock(
            property: String? = System.getProperty("psd2live.svg.lock"),
            environment: String? = System.getenv("PSD2LIVE_SVG_LOCK"),
            home: Path = Path.of(System.getProperty("user.home")),
        ): Path {
            val explicit = property?.takeIf(String::isNotBlank) ?: environment?.takeIf(String::isNotBlank)
            return explicit?.let(Path::of) ?: home.resolve(".psd2live/locks/unlimited-svg.lock")
        }

        private val isWindows = System.getProperty("os.name").orEmpty().contains("windows", ignoreCase = true)
        private val libc: PosixLock by lazy { PosixLock() }
    }
}
