package com.music.bitchord.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.SecureRandom

/**
 * The largest request body the server will read. Every legitimate body
 * is a small JSON object (a PIN, a name, one song); anything bigger is
 * a mistake or an attack, and it is refused before a single byte is
 * buffered — the claimed Content-Length is never trusted as an
 * allocation size.
 */
private const val MAX_BODY_BYTES = 64 * 1024

/** Wrong PINs from one address that trip the unlock lockout. */
private const val UNLOCK_FAILURE_LIMIT = 5

/** Wrong PINs across all addresses that trip the global lockout. */
private const val UNLOCK_GLOBAL_FAILURE_LIMIT = 30

/** How long failures count toward a lockout. */
private const val UNLOCK_WINDOW_MS = 10 * 60 * 1000L

/** How long one address stays locked out. */
private const val UNLOCK_LOCKOUT_MS = 10 * 60 * 1000L

/** How long everyone stays locked out after a global trip. */
private const val UNLOCK_GLOBAL_LOCKOUT_MS = 5 * 60 * 1000L

/** A beat of delay on every wrong PIN, so guessing is never free. */
private const val UNLOCK_FAILURE_DELAY_MS = 400L

/**
 * Which PIN a server start uses, before any generation happens: the
 * user's own PIN when one is set (it always wins); else, with the
 * persistent option on, the last generated PIN; else null, meaning
 * "mint a fresh one" (the caller saves it when persistent is on).
 * Pure, so the order is unit-testable.
 */
internal fun pickRemotePin(custom: String, persistent: Boolean, saved: String): String? = when {
    custom.isNotBlank() -> custom
    persistent && saved.isNotBlank() -> saved
    else -> null
}

/**
 * Display names are cosmetic, not identities: trim, cap the length,
 * and drop control characters so a name can never break the page's
 * layout or its logs. Empty names join as "Guest".
 */
internal fun sanitizeRemoteName(raw: String?): String {
    val cleaned = raw.orEmpty().trim().filter { !it.isISOControl() }.take(24).trim()
    return cleaned.ifEmpty { "Guest" }
}

/**
 * A tiny web server in the app that turns any browser into a BitChord
 * remote for this desktop: a player page with the current track, the
 * queue, transport controls and YouTube Music search, all driving
 * this computer's player through [DesktopRemoteBridge]. The same
 * server the phone fork runs, so the same page — and the Notch
 * companion — work against either host.
 *
 * Access is a PIN shown in Settings: the page trades it once —
 * together with a display name — for a session token. Anyone with
 * the PIN can join under their own name; each connection holds its
 * own token, and songs a connection queues are labelled with its
 * name.
 *
 * Relay mode routes around a network the browser cannot reach this
 * computer on: the desktop dials out to a small relay service and
 * holds two persistent WebSocket channels there; browsers open the
 * relay's hostname instead, and the relay carries each request over
 * a channel to this server. See [DesktopRemoteRelay]. One host at a
 * time per relay token: if the phone is also connected to the same
 * relay, requests land on whichever host the relay picks.
 */
internal object DesktopRemoteControl {

    const val PORT = 8899
    const val DEFAULT_RELAY_HOST = "remote.gaspol.men"

    // Settings keys, in DesktopPersistence.
    const val KEY_ENABLED = "remote_control_enabled"
    const val KEY_PIN = "remote_control_pin"
    const val KEY_PIN_PERSISTENT = "remote_control_pin_persistent"
    const val KEY_SAVED_PIN = "remote_control_saved_pin"
    const val KEY_RELAY_ENABLED = "remote_relay_enabled"
    const val KEY_RELAY_TOKEN = "remote_relay_token"
    const val KEY_RELAY_HOST = "remote_relay_host"

    data class State(
        val running: Boolean = false,
        val url: String? = null,
        val pin: String? = null,
        /** Why the last start failed, shown in Settings; null when fine. */
        val error: String? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var server: RemoteHttpServer? = null
    private var bridge: DesktopRemoteBridge? = null
    private var service: DesktopPlaybackService? = null

    /** Called once from main(), after the playback service exists. */
    @Synchronized
    fun init(playbackService: DesktopPlaybackService) {
        service = playbackService
        if (DesktopPersistence().boolean(KEY_ENABLED, false)) start()
    }

    @Synchronized
    fun start() {
        if (server != null) return
        val playbackService = service ?: return
        val persistence = DesktopPersistence()
        val pin = resolvePin(persistence)
        val remoteBridge = DesktopRemoteBridge(playbackService)
        val http = RemoteHttpServer(remoteBridge, pin)
        try {
            http.start()
        } catch (e: Exception) {
            DesktopTrackLog.log("remote control: server failed to bind: ${e.message}")
            // Surface it: a switch that silently does nothing leaves
            // the user with no recourse and no explanation.
            _state.value = State(error = "Could not start the remote server on port $PORT")
            return
        }
        bridge = remoteBridge
        server = http
        _state.value = State(running = true, url = lanUrl(), pin = pin)
        DesktopTrackLog.log("remote control listening at ${_state.value.url}")
        // The relay client rides along with the server: its channels
        // bridge to this very server, so it only runs while the
        // server does. Settings changes apply here, at the next start.
        if (persistence.boolean(KEY_RELAY_ENABLED, false)) {
            val relayToken = persistence.string(KEY_RELAY_TOKEN)
            val relayAddress = persistence.string(KEY_RELAY_HOST)
                .ifBlank { DEFAULT_RELAY_HOST }
            if (relayToken.isNotBlank()) DesktopRemoteRelay.start(relayToken, relayAddress)
        }
    }

    @Synchronized
    fun stop() {
        server?.stop()
        server = null
        bridge?.reset()
        bridge = null
        DesktopRemoteRelay.stop()
        _state.value = State()
    }

    /** Settings changed under a running server: restart so they apply now. */
    @Synchronized
    fun restartIfRunning() {
        if (server == null) return
        stop()
        start()
    }

    /**
     * Which PIN this start uses: the user's own PIN when one is set;
     * else, with the persistent option on, the last generated PIN —
     * generating and remembering one when there is none yet; else a
     * fresh PIN for this start only.
     */
    private fun resolvePin(persistence: DesktopPersistence): String {
        val chosen = pickRemotePin(
            custom = persistence.string(KEY_PIN),
            persistent = persistence.boolean(KEY_PIN_PERSISTENT, false),
            saved = persistence.string(KEY_SAVED_PIN),
        )
        if (chosen != null) return chosen
        val generated = "%04d".format(SecureRandom().nextInt(10_000))
        if (persistence.boolean(KEY_PIN_PERSISTENT, false)) {
            persistence.saveString(KEY_SAVED_PIN, generated)
        }
        return generated
    }

    fun lanUrl(): String? = lanIp()?.let { "http://$it:$PORT" }

    /** The first site-local IPv4 on an up, non-loopback interface. */
    fun lanIp(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.asSequence() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
            ?.hostAddress
    }.getOrNull()
}

private class RemoteHttpServer(
    private val bridge: DesktopRemoteBridge,
    private val pin: String,
) {
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + Dispatchers.IO)
    @Volatile private var running = false
    private var socket: ServerSocket? = null

    /** Session token -> display name, one entry per joined browser. */
    private val sessions = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * Wrong-PIN bookkeeping for /api/unlock. A 4-digit PIN is only a
     * lock against strangers if guessing is expensive, so failures
     * are counted per source address and globally. The direct socket
     * address is the key: relayed requests all arrive from localhost,
     * so through the relay the per-address limit is effectively the
     * global one — stricter, never weaker.
     */
    private val unlockLock = Any()
    private val unlockFailures = HashMap<String, ArrayDeque<Long>>()
    private val unlockLockouts = HashMap<String, Long>()
    private val globalUnlockFailures = ArrayDeque<Long>()
    private var globalUnlockLockoutUntil = 0L

    private fun unlockLockedOut(ip: String, now: Long): Boolean = synchronized(unlockLock) {
        (unlockLockouts[ip] ?: 0L) > now || globalUnlockLockoutUntil > now
    }

    private fun noteUnlockFailure(ip: String, now: Long) {
        synchronized(unlockLock) {
            val cutoff = now - UNLOCK_WINDOW_MS
            fun prune(stamps: ArrayDeque<Long>) {
                while (stamps.isNotEmpty() && stamps.first() < cutoff) stamps.removeFirst()
            }
            val mine = unlockFailures.getOrPut(ip) { ArrayDeque() }
            prune(mine)
            mine.addLast(now)
            if (mine.size >= UNLOCK_FAILURE_LIMIT) {
                unlockLockouts[ip] = now + UNLOCK_LOCKOUT_MS
            }
            prune(globalUnlockFailures)
            globalUnlockFailures.addLast(now)
            if (globalUnlockFailures.size >= UNLOCK_GLOBAL_FAILURE_LIMIT) {
                globalUnlockLockoutUntil = now + UNLOCK_GLOBAL_LOCKOUT_MS
            }
            val it = unlockFailures.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                prune(entry.value)
                if (entry.value.isEmpty() && (unlockLockouts[entry.key] ?: 0L) <= now) {
                    unlockLockouts.remove(entry.key)
                    it.remove()
                }
            }
        }
    }

    private fun noteUnlockSuccess(ip: String) {
        synchronized(unlockLock) {
            unlockFailures.remove(ip)
            unlockLockouts.remove(ip)
        }
    }

    private val pageBytes: ByteArray by lazy {
        javaClass.getResourceAsStream("/remote_player.html")?.use { it.readBytes() }
            ?: ByteArray(0)
    }

    fun start() {
        socket = ServerSocket(DesktopRemoteControl.PORT)
        running = true
        Thread({
            while (running) {
                try {
                    val client = socket?.accept() ?: break
                    Thread({ handle(client) }, "remote-http").apply { isDaemon = true }.start()
                } catch (e: Exception) {
                    if (running) DesktopTrackLog.log("remote control: accept failed: ${e.message}")
                }
            }
        }, "remote-http-accept").apply { isDaemon = true }.start()
    }

    fun stop() {
        running = false
        try {
            socket?.close()
        } catch (ignored: Exception) {
        }
        socket = null
        sessions.clear()
        job.cancel()
    }

    private fun handle(client: Socket) {
        try {
            client.soTimeout = 15_000
            val input = BufferedInputStream(client.getInputStream())
            val output = client.getOutputStream()
            val head = readHead(input) ?: run {
                client.close()
                return
            }
            val lines = head.split("\r\n")
            val parts = lines.firstOrNull()?.split(" ") ?: emptyList()
            val method = parts.getOrNull(0) ?: ""
            val rawPath = parts.getOrNull(1) ?: "/"
            val path = rawPath.substringBefore('?')
            val headers = parseHeaders(lines)
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            if (length > MAX_BODY_BYTES) {
                // Refused before auth and before any allocation: the
                // claimed length is the attack, not the body.
                respondJson(output, 400, errorJson("request too large"))
                return
            }
            val body = if (length > 0) readBody(input, length) else ""

            when {
                method == "GET" && (path == "/" || path == "/index.html") ->
                    respond(output, 200, "text/html; charset=utf-8", pageBytes)

                method == "POST" && path == "/api/unlock" -> {
                    val ip = client.inetAddress?.hostAddress ?: "unknown"
                    val now = System.currentTimeMillis()
                    val json = runCatching {
                        Json.parseToJsonElement(body).jsonObject
                    }.getOrNull()
                    val given = json?.get("pin")?.jsonPrimitive?.contentOrNull
                    when {
                        unlockLockedOut(ip, now) ->
                            respondJson(
                                output, 429,
                                errorJson("too many wrong PINs — wait a few minutes"),
                            )
                        given == pin -> {
                            noteUnlockSuccess(ip)
                            val name = sanitizeRemoteName(
                                json?.get("name")?.jsonPrimitive?.contentOrNull,
                            )
                            val fresh = ByteArray(16).also { SecureRandom().nextBytes(it) }
                                .joinToString("") { "%02x".format(it) }
                            sessions[fresh] = name
                            respondJson(
                                output, 200,
                                buildJsonObject {
                                    put("token", fresh)
                                    put("name", name)
                                },
                            )
                        }
                        else -> {
                            noteUnlockFailure(ip, now)
                            Thread.sleep(UNLOCK_FAILURE_DELAY_MS)
                            respondJson(output, 401, errorJson("wrong PIN"))
                        }
                    }
                }

                path.startsWith("/api/") && sessionUser(headers) == null ->
                    respondJson(output, 401, errorJson("locked"))

                method == "GET" && path == "/api/state" ->
                    respondJson(output, 200, bridge.snapshot(sessionUser(headers)))

                method == "POST" && path == "/api/command" -> {
                    val ok = runCatching {
                        bridge.command(
                            Json.parseToJsonElement(body).jsonObject,
                            sessionUser(headers),
                        )
                    }.getOrDefault(false)
                    respondJson(output, if (ok) 200 else 400, buildJsonObject { put("ok", ok) })
                }

                method == "GET" && path == "/api/search" -> {
                    asyncJson(output, client) { bridge.searchAll(queryParam(rawPath, "q") ?: "") }
                    return // the search coroutine writes the response and closes the socket
                }

                method == "GET" && path == "/api/browse" -> {
                    asyncJson(output, client) {
                        bridge.browse(
                            queryParam(rawPath, "id") ?: "",
                            queryParam(rawPath, "kind") ?: "",
                        )
                    }
                    return
                }

                method == "GET" && path == "/api/lyrics" -> {
                    asyncJson(output, client) { bridge.lyrics() }
                    return
                }

                else -> respondJson(output, 404, errorJson("not found"))
            }
        } catch (e: Exception) {
            DesktopTrackLog.log("remote control: request failed: ${e.message}")
        } finally {
            try {
                client.close()
            } catch (ignored: Exception) {
            }
        }
    }

    /**
     * Runs a suspend JSON producer on the IO scope and keeps this
     * worker thread parked until the response is written.
     */
    private fun asyncJson(output: OutputStream, client: Socket, block: suspend () -> JsonObject) {
        val latch = java.util.concurrent.CountDownLatch(1)
        scope.launch {
            try {
                respondJson(output, 200, block())
            } catch (e: Exception) {
                runCatching { respondJson(output, 500, errorJson("request failed")) }
            } finally {
                latch.countDown()
                try {
                    client.close()
                } catch (ignored: Exception) {
                }
            }
        }
        latch.await(30, java.util.concurrent.TimeUnit.SECONDS)
    }

    /**
     * The display name behind the request's session token, if it has
     * one. The token travels in a header only — never in the URL,
     * where it would leak into browser history and logs.
     */
    private fun sessionUser(headers: Map<String, String>): String? {
        val presented = headers["x-remote-token"] ?: return null
        return sessions[presented]
    }

    private fun errorJson(message: String): JsonObject =
        buildJsonObject { put("error", message) }

    private fun respondJson(output: OutputStream, status: Int, json: JsonObject) {
        respond(
            output, status, "application/json",
            json.toString().toByteArray(StandardCharsets.UTF_8),
        )
    }

    private fun respond(output: OutputStream, status: Int, mime: String, body: ByteArray) {
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            404 -> "Not Found"
            429 -> "Too Many Requests"
            500 -> "Internal Server Error"
            503 -> "Service Unavailable"
            else -> "OK"
        }
        val head = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: $mime\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        synchronized(output) {
            output.write(head.toByteArray(StandardCharsets.UTF_8))
            output.write(body)
            output.flush()
        }
    }

    private fun readHead(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var window = 0
        var b: Int
        while (input.read().also { b = it } >= 0) {
            buf.write(b)
            window = (window shl 8) or b
            if (window == 0x0D0A0D0A) break
            if (buf.size() > 32 * 1024) break
        }
        if (buf.size() == 0) return null
        return buf.toString(StandardCharsets.UTF_8.name())
    }

    private fun readBody(input: InputStream, length: Int): String {
        val buf = ByteArray(length)
        var off = 0
        while (off < length) {
            val n = input.read(buf, off, length - off)
            if (n < 0) break
            off += n
        }
        return String(buf, 0, off, StandardCharsets.UTF_8)
    }

    private fun parseHeaders(lines: List<String>): Map<String, String> {
        val out = HashMap<String, String>()
        for (line in lines.drop(1)) {
            val idx = line.indexOf(':')
            if (idx > 0) {
                out[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
        }
        return out
    }

    private fun queryParam(rawPath: String, name: String): String? {
        val query = rawPath.substringAfter('?', "")
        if (query.isEmpty()) return null
        for (pair in query.split('&')) {
            val kv = pair.split('=', limit = 2)
            if (kv.size == 2 && kv[0] == name) {
                return java.net.URLDecoder.decode(kv[1], StandardCharsets.UTF_8.name())
            }
        }
        return null
    }
}
