package io.github.psd2live.application

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Platform
import java.io.IOException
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

internal fun interface HdInference {
    fun vectorize(png: ByteArray, repetitionPenalty: Double, checkpoint: () -> Unit): String
}

internal class HdHttpError(val status: Int) : IOException("SVG inference HTTP " + status)

/** Host settings are local configuration, never taken from a project or model response. */
internal class UnlimitedSvgClient(
    private val endpoint: URI = URI(System.getProperty("psd2live.svg.endpoint", "http://127.0.0.1:7864")),
    private val lockPath: Path = configuredLock(),
    private val timeoutMs: Int = Integer.getInteger("psd2live.svg.timeoutMs", 720_000),
    private val backoffMs: Long = 5_000,
) : HdInference {
    private interface Posix : Library {
        fun open(path: String, flags: Int): Int
        fun flock(fd: Int, operation: Int): Int
        fun close(fd: Int): Int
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
        if (Platform.isWindows()) return FileChannel.open(lockPath, WRITE).use { channel ->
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
                if (libc.flock(fd, 2 or 4) == 0) return action() // LOCK_EX | LOCK_NB
                val errno = Native.getLastError()
                if (errno !in setOf(4, 11, 35)) throw IOException("Cannot lock SVG inference queue (errno " + errno + ")")
                Thread.sleep(100)
            }
        } finally { libc.close(fd) }
    }

    companion object {
        internal fun configuredLock(
            property: String? = System.getProperty("psd2live.svg.lock"),
            environment: String? = System.getenv("PSD2LIVE_SVG_LOCK"),
            home: Path = Path.of(System.getProperty("user.home")),
        ): Path {
            val explicit = property?.takeIf(String::isNotBlank) ?: environment?.takeIf(String::isNotBlank)
            return explicit?.let(Path::of) ?: home.resolve(".psd2live/locks/unlimited-svg.lock")
        }

        private val libc: Posix by lazy { Native.load(Platform.C_LIBRARY_NAME, Posix::class.java) }
    }
}
