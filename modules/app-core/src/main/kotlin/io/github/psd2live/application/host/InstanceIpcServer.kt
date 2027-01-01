/** Loopback TCP server and client for inter-instance control actions such as window focus. */
package io.github.psd2live.application

import io.github.psd2live.util.closeQuietly
import io.github.psd2live.util.runBestEffort
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight loopback TCP listener (`127.0.0.1:0`) for inter-instance control actions (such as focusing another
 * window). Independent of MCP so window switching and duplicate-project jump work even when MCP is disabled.
 */
class InstanceIpcServer(
    private val onFocusRequested: () -> Unit,
    val token: String = generateToken(),
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    val port: Int
        get() = serverSocket?.localPort ?: -1

    fun start(): Int {
        check(serverSocket == null) { "Instance IPC server already started" }
        val socket = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        serverSocket = socket
        val thread = Thread({
            while (!closed.get() && !socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (_: Throwable) {
                    if (closed.get() || socket.isClosed) break
                    continue
                }
                handleClient(client)
            }
        }, "psd2live-instance-ipc").apply { isDaemon = true }
        acceptThread = thread
        thread.start()
        return socket.localPort
    }

    private fun handleClient(client: Socket) {
        client.use { socket ->
            runBestEffort("InstanceIpcServer.handleClient") {
                socket.soTimeout = IO_TIMEOUT_MILLIS
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                val line = reader.readLine()?.take(MAX_LINE_LENGTH) ?: return
                val request = Json.parseToJsonElement(line).jsonObject
                val provided = request["token"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val action = request["action"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val writer = OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8)
                if (!constantTimeEquals(provided, token)) {
                    writer.write("""{"ok":false,"error":"unauthorized"}""" + "\n")
                    writer.flush()
                    return
                }
                when (action) {
                    "ping" -> {
                        writer.write("""{"ok":true}""" + "\n")
                        writer.flush()
                    }
                    "focus" -> {
                        runBestEffort("InstanceIpcServer.onFocusRequested") { onFocusRequested() }
                        writer.write("""{"ok":true}""" + "\n")
                        writer.flush()
                    }
                    else -> {
                        writer.write("""{"ok":false,"error":"unknown_action"}""" + "\n")
                        writer.flush()
                    }
                }
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        serverSocket.closeQuietly()
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
    }

    companion object {
        private const val IO_TIMEOUT_MILLIS = 1_500
        private const val MAX_LINE_LENGTH = 4096

        fun generateToken(): String {
            val bytes = ByteArray(24).also(SecureRandom()::nextBytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        private fun constantTimeEquals(a: String, b: String): Boolean {
            val da = MessageDigest.getInstance("SHA-256").digest(a.toByteArray(Charsets.UTF_8))
            val db = MessageDigest.getInstance("SHA-256").digest(b.toByteArray(Charsets.UTF_8))
            return MessageDigest.isEqual(da, db)
        }
    }
}

/** Client helper for talking to another local PSD2Live instance's [InstanceIpcServer]. */
object InstanceIpcClient {
    private const val CONNECT_TIMEOUT_MILLIS = 1_200
    private const val READ_TIMEOUT_MILLIS = 1_500

    fun requestFocus(instance: RunningInstanceInfo): Boolean = send(instance, "focus")

    fun ping(instance: RunningInstanceInfo): Boolean = send(instance, "ping")

    private fun send(instance: RunningInstanceInfo, action: String): Boolean {
        val port = instance.ipcPort ?: return false
        val token = instance.ipcToken ?: return false
        if (port !in 1..65535) return false
        return runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), CONNECT_TIMEOUT_MILLIS)
                socket.soTimeout = READ_TIMEOUT_MILLIS
                val payload = buildJsonObject {
                    put("token", token)
                    put("action", action)
                }.toString()
                val writer = OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8)
                writer.write(payload)
                writer.write("\n")
                writer.flush()
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                val line = reader.readLine() ?: return false
                val response = Json.parseToJsonElement(line).jsonObject
                response["ok"]?.jsonPrimitive?.contentOrNull == "true"
            }
        }.getOrDefault(false)
    }
}
