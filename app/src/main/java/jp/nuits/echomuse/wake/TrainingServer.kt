package jp.nuits.echomuse.wake

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

internal data class LocalEndpoint(val address: Inet4Address, val prefix: Int, val port: Int = 8080) {
    fun contains(peer: Inet4Address): Boolean {
        if (!peer.isSiteLocalAddress && !(address.isLoopbackAddress && peer.isLoopbackAddress)) return false
        val a = address.address
        val b = peer.address
        return a.indices.all { i ->
            val bits = (prefix - i * 8).coerceIn(0, 8)
            ((a[i].toInt() xor b[i].toInt()) and 255) ushr (8 - bits) == 0
        }
    }
}

internal sealed interface TrainingEvent {
    data class Listening(val url: String) : TrainingEvent
    data class Request(val peer: String, val code: String) : TrainingEvent
    data object Connected : TrainingEvent
    data class Received(val candidate: Candidate) : TrainingEvent
    data object Expired : TrainingEvent
}

/** One short-lived HTTP session on the display's Wi-Fi address. No directory or general file access. */
internal class TrainingServer(
    private val endpoint: LocalEndpoint,
    private val profile: WakeProfile,
    private val householdSounds: List<String>,
    private val asset: (String) -> ByteArray,
    private val event: (TrainingEvent) -> Unit,
) : Closeable {
    private val listener = ServerSocket()
    private val clients = ConcurrentHashMap<Socket, Long>()
    private val random = SecureRandom()
    private val host get() = "${endpoint.address.hostAddress}:${listener.localPort}"
    private val url get() = "http://$host"
    private var connection: TrainingEvent.Request? = null
    private var secret: String? = null
    private var approved = false
    private var sentData = false
    private var received = false
    @Volatile private var lastAction = System.nanoTime()

    suspend fun serve() = withContext(Dispatchers.IO) {
        coroutineScope {
            try {
                listener.reuseAddress = true
                listener.bind(InetSocketAddress(endpoint.address, endpoint.port), 6)
                lastAction = System.nanoTime()
                event(TrainingEvent.Listening(url))
                val watchdog = launch {
                    while (!listener.isClosed) {
                        delay(1000)
                        val now = System.nanoTime()
                        if (now - lastAction >= TimeUnit.MINUTES.toNanos(5)) {
                            event(TrainingEvent.Expired)
                            close()
                        }
                        clients.forEach { (socket, start) ->
                            if (now - start > TimeUnit.SECONDS.toNanos(15)) socket.close()
                        }
                    }
                }
                while (!listener.isClosed) {
                    val socket = try { listener.accept() } catch (e: IOException) {
                        if (listener.isClosed) break else throw e
                    }
                    val remote = socket.inetAddress as? Inet4Address
                    if (remote == null || !endpoint.contains(remote) || clients.size >= 6) {
                        socket.close()
                        continue
                    }
                    clients[socket] = System.nanoTime()
                    launch {
                        try {
                            socket.use {
                                if (listener.isClosed) return@use
                                it.soTimeout = 4000
                                handle(it, remote.hostAddress!!)
                            }
                        } catch (_: IOException) {
                            // A disconnected browser must not stop the listener.
                        } finally {
                            clients.remove(socket)
                        }
                    }
                }
                watchdog.cancel()
            } finally {
                close()
            }
        }
    }

    @Synchronized fun decide(request: TrainingEvent.Request, allow: Boolean) {
        if (listener.isClosed || connection !== request || approved) return
        if (allow) {
            approved = true
            lastAction = System.nanoTime()
            event(TrainingEvent.Connected)
        } else {
            connection = null
            secret = null
            event(TrainingEvent.Listening(url))
        }
    }

    override fun close() {
        listener.close()
        clients.keys.forEach { it.close() }
    }

    private fun handle(socket: Socket, address: String) {
        val input = socket.getInputStream().buffered()
        fun respond(status: Int, body: ByteArray = byteArrayOf(), type: String = "application/json") {
            val header = listOf(
                "HTTP/1.1 $status Response", "Content-Type: $type", "Content-Length: ${body.size}",
                "Connection: close", "Cache-Control: no-store", "X-Content-Type-Options: nosniff",
                "Referrer-Policy: no-referrer", "X-Frame-Options: DENY",
                "Content-Security-Policy: default-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'",
                "", "",
            ).joinToString("\r\n")
            socket.getOutputStream().apply { write(header.toByteArray()); write(body); flush() }
        }

        val header = StringBuilder()
        while (!header.endsWith("\r\n\r\n")) {
            val byte = input.read()
            if (byte == -1) return
            if (header.length >= 8192 || (byte !in 32..126 && byte != 10 && byte != 13)) return respond(400)
            header.append(byte.toChar())
        }
        val lines = header.dropLast(4).split("\r\n")
        val request = lines[0].split(' ')
        if (request.size != 3 || request[2] != "HTTP/1.1") return respond(400)
        val fields = mutableMapOf<String, String>()
        for (line in lines.drop(1)) {
            val key = line.substringBefore(':').lowercase()
            if (':' !in line || fields.put(key, line.substringAfter(':').trim()) != null) return respond(400)
        }
        if (fields["host"] != host || "transfer-encoding" in fields) return respond(403)
        val path = request[1]
        if (request[0] == "GET") {
            val file = when (path) {
                "/" -> "index.html"
                "/wake.css", "/wake.js", "/train.js", "/tf.min.js" -> path.drop(1)
                "/favicon.ico" -> return respond(204)
                else -> return respond(404)
            }
            val type = when (file) {
                "index.html" -> "text/html"
                "wake.css" -> "text/css"
                else -> "text/javascript"
            }
            return respond(200, asset(file), "$type; charset=utf-8")
        }
        if (request[0] != "POST" || fields["origin"] != url || fields["x-echo-wake"] != "1") return respond(403)
        val length = fields["content-length"]?.toIntOrNull() ?: return respond(400)
        if (length !in 0..300000 || path != "/model" && length != 0) return respond(413)
        val token = fields["x-wake-session"]
        val response = synchronized(this) {
            when {
                listener.isClosed || received -> 410
                path == "/connect" -> {
                    if (connection != null) return@synchronized 409
                    secret = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(24).also(random::nextBytes))
                    val code = String.format(Locale.ROOT, "%06d", random.nextInt(1000000))
                    val pending = TrainingEvent.Request(address, code)
                    connection = pending
                    event(pending)
                    JSONObject().put("token", secret).put("code", code).toString()
                }
                address != connection?.peer || token == null || token != secret -> 403
                !approved -> 202
                path == "/data" -> {
                    if (sentData) return@synchronized 409
                    sentData = true
                    lastAction = System.nanoTime()
                    profile.trainingData(householdSounds).toString()
                }
                !sentData -> 409
                path == "/model" -> null
                else -> 404
            }
        }
        if (response is Int) return respond(response)
        if (response is String) return respond(200, response.toByteArray())

        if (fields["content-type"] != "application/json") return respond(415)
        val bytes = ByteArray(length)
        java.io.DataInputStream(input).readFully(bytes)
        val candidate = try {
            // Android's recursive JSONObject reader is lenient and has no depth limit.
            // Only the outer model object and its aliases object may be nested.
            val body = bytes.decodeToString(throwOnInvalidSequence = true)
            JsonReader(body.reader()).use {
                it.strictness = Strictness.STRICT
                it.nestingLimit = 2
                it.skipValue()
                require(it.peek() == JsonToken.END_DOCUMENT)
            }
            profile.candidate(JSONObject(body))
        } catch (_: IOException) {
            return respond(400)
        } catch (_: JSONException) {
            return respond(400)
        } catch (_: IllegalArgumentException) {
            return respond(400)
        }
        synchronized(this) {
            if (received || listener.isClosed) return respond(410)
            received = true
        }
        try {
            respond(200, "{}".toByteArray())
        } finally {
            event(TrainingEvent.Received(candidate))
            close()
        }
    }
}
