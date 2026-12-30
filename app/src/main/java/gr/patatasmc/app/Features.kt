package gr.patatasmc.app

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Total read deadline for one accepted connection. soTimeout alone
 * is per-read inactivity: a slowloris dripping 1 byte every 9s
 * held one of the 8 dashboard/wake slots forever, and 8 such
 * clients locked the owner out despite the semaphore. Arming
 * before every read caps the whole connection at the deadline
 * (15s at both call sites; a real browser / Minecraft ping sends
 * its head/handshake instantly).
 */
private fun armReadDeadline(client: Socket, deadlineNanos: Long) {
    val ms = (deadlineNanos - System.nanoTime()) / 1_000_000
    if (ms <= 0) throw SocketTimeoutException("read deadline exceeded")
    client.soTimeout = ms.coerceIn(1L, 10_000L).toInt()
}

/**
 * Hard cap on one accepted connection's whole lifetime. The read
 * deadline above does not cover writes: Socket has no write
 * timeout, so a client that never reads (zero TCP window) blocks
 * respond()/writePacket() forever and holds one of the 8 slots --
 * 8 such clients lock the owner / a real join out. A watchdog
 * closes the socket at the cap; closing from another thread
 * unblocks a stuck write with SocketException. Caller sets the
 * returned flag in its finally so a finished connection is left
 * alone. Cap must exceed the 15s read deadline plus a slow
 * Wi-Fi write of the small dashboard page / MOTD packet.
 */
private fun armConnectionCap(client: Socket, capMs: Long): AtomicBoolean {
    val done = AtomicBoolean(false)
    thread(isDaemon = true) {
        try { Thread.sleep(capMs) } catch (_: Exception) {}
        if (!done.get()) {
            // shutdown first: plain close() does not reliably wake a
            // thread blocked in write(); shutdown does (EPIPE).
            try { client.shutdownInput() } catch (_: Exception) {}
            try { client.shutdownOutput() } catch (_: Exception) {}
            try { client.close() } catch (_: Exception) {}
        }
    }
    return done
}

/**
 * Local web dashboard: manage the server from any browser on the same
 * Wi-Fi (http://<phone-ip>:8080/?token=...). No account, no cloud, no
 * ads -- it runs inside the app. The random token (Prefs) stops other
 * devices on the Wi-Fi opening it; commands need the token too.
 */
object WebDashboard {
    const val PORT = 8090
    // Cap concurrent handlers: thread-per-connection was unbounded, so
    // any Wi-Fi device could open sockets faster than the 10s read
    // timeout reaps them and pile up threads next to the server,
    // before any token check. A browser needs 1-2; 8 is plenty.
    // Excess is closed at accept, never queued.
    private val slots = Semaphore(8)
    // Wrong-token throttle: after 20 failures in a minute every
    // further wrong guess waits 1s before its 403 (slots cap at
    // 8, so guessing slows to <=8/s). A correct token is never
    // delayed/locked out -- the owner cannot be DoSed by a
    // neighbour spamming bad tokens.
    private val failLock = Any()
    private var failWindowStart = 0L
    private var failCount = 0
    @Volatile private var socket: ServerSocket? = null
    @Volatile private var token: String = ""

    val isRunning: Boolean get() = socket?.isClosed == false

    fun start(token: String, log: (String) -> Unit) {
        this.token = token
        if (isRunning) return
        thread(name = "web-dashboard", isDaemon = true) {
            try {
                val server = ServerSocket(PORT)
                socket = server
                log("Web dashboard on this Wi-Fi: port $PORT (link in Advanced)")
                while (!server.isClosed) {
                    val client = try { server.accept() } catch (_: Exception) { break }
                    if (!slots.tryAcquire()) {
                        try { client.close() } catch (_: Exception) {}
                        continue
                    }
                    try {
                        thread(isDaemon = true) {
                            try { handle(client) } finally { slots.release() }
                        }
                    } catch (_: Throwable) {
                        // Thread never started: give the slot back here,
                        // the worker finally above is the only other release.
                        slots.release()
                        try { client.close() } catch (_: Exception) {}
                    }
                }
            } catch (e: Exception) {
                log("Web dashboard failed: ${e.message}")
            }
        }
    }

    fun stop() {
        try { socket?.close() } catch (_: Exception) {}
        socket = null
    }

    private fun esc(s: String): String = s.replace("&", "&amp;")
        .replace("<", "&lt;").replace(">", "&gt;")

    /**
     * One HTTP head line, bounded. BufferedReader.readLine() has no
     * length limit, and the head is read BEFORE the token check, so
     * any device on the Wi-Fi could stream one endless line (or
     * endless header lines) and OOM the app next to the running
     * server without knowing the token. Real browser heads are a
     * few hundred chars per line. Throws past [maxChars] so the
     * caller drops the connection instead of processing the
     * request; null only on clean EOF with nothing read, and a
     * final unterminated line is returned like readLine() does.
     */
    private fun readBoundedLine(
        reader: BufferedReader, maxChars: Int,
        client: Socket, deadlineNanos: Long
    ): String? {
        val sb = StringBuilder()
        while (true) {
            armReadDeadline(client, deadlineNanos)
            val c = reader.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r')
                    sb.deleteCharAt(sb.length - 1)
                return sb.toString()
            }
            if (sb.length >= maxChars)
                throw IllegalStateException("HTTP head line too long")
            sb.append(c.toChar())
        }
    }

    private fun handle(client: Socket) {
        // 15s read deadline + 1s wrong-token throttle + write time.
        val done = armConnectionCap(client, 30_000)
        try {
            client.soTimeout = 10_000
            val deadline = System.nanoTime() + 15_000_000_000L
            val reader = BufferedReader(InputStreamReader(client.getInputStream()))
            val requestLine =
                readBoundedLine(reader, 8192, client, deadline) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val target = parts[1]
            var contentLength = 0
            var headers = 0
            while (true) {
                val line =
                    readBoundedLine(reader, 8192, client, deadline) ?: break
                if (line.isEmpty()) break
                if (++headers > 64)
                    throw IllegalStateException("Too many HTTP headers")
                if (line.startsWith("Content-Length:", true))
                    contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
            }
            var body = ""
            if (contentLength in 1..8192) {
                val buf = CharArray(contentLength)
                var read = 0
                while (read < contentLength) {
                    armReadDeadline(client, deadline)
                    val n = reader.read(buf, read, contentLength - read)
                    if (n < 0) break
                    read += n
                }
                body = String(buf, 0, read)
            }
            val query = target.substringAfter('?', "")
            val params = (query.split('&') + body.split('&'))
                .mapNotNull {
                    val i = it.indexOf('=')
                    if (i > 0) URLDecoder.decode(it.take(i), "UTF-8") to
                        URLDecoder.decode(it.drop(i + 1), "UTF-8") else null
                }.toMap()
            val out = client.getOutputStream()
            // Fail closed on a blank configured token: a stored ""
            // would otherwise match ?token= (empty param) and open
            // the dashboard to anyone on the Wi-Fi. Constant-time
            // compare so Wi-Fi timing cannot guess it byte by byte.
            val given = params["token"].orEmpty()
            if (token.isBlank() || given.isBlank() ||
                !java.security.MessageDigest.isEqual(
                    given.toByteArray(Charsets.UTF_8),
                    token.toByteArray(Charsets.UTF_8))) {
                val throttle = synchronized(failLock) {
                    val now = System.currentTimeMillis()
                    if (now - failWindowStart > 60_000) {
                        failWindowStart = now; failCount = 0
                    }
                    ++failCount > 20
                }
                if (throttle) try { Thread.sleep(1_000) } catch (_: Exception) {}
                respond(out, 403, "<h1>PatatasMC</h1><p>Wrong or missing token. " +
                    "Open the dashboard link from the app (Advanced).</p>")
                return
            }
            if (method == "POST") {
                val cmd = params["command"]?.trim().orEmpty()
                val result = if (cmd.isEmpty()) "Empty command" else try {
                    ServerEngine.sendCommand(cmd); "Sent: ${esc(cmd)}"
                } catch (e: Exception) { esc(e.message ?: "Server not running") }
                respond(out, 200, page(result))
                return
            }
            respond(out, 200, page(null))
        } catch (_: Exception) {
        } finally {
            done.set(true)
            try { client.close() } catch (_: Exception) {}
        }
    }

    private fun page(message: String?): String {
        val state = ServerEngine.state
        // Redact the dashboard token if it ever lands in a log line
        // (e.g. a pasted URL): the console card must not echo it.
        val logs = ServerEngine.recentLogs().takeLast(80)
            .joinToString("\n") {
                esc(if (token.isBlank()) it else it.replace(token, "***"))
            }
        return """<!doctype html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="referrer" content="no-referrer">
<title>PatatasMC dashboard</title><style>
body{background:#0f1512;color:#d7e4dc;font-family:sans-serif;margin:16px}
.card{background:#18211c;border:1px solid #26352c;border-radius:16px;padding:16px;margin-bottom:12px}
h1{margin:0}.green{color:#4ade80}pre{white-space:pre-wrap;font-size:12px;color:#b9d6c2}
input,button{font-size:16px;padding:10px;border-radius:10px;border:1px solid #26352c}
input{width:70%;background:#0a0f0c;color:#fff}button{background:#2e7d4f;color:#fff}
</style></head><body>
<div class="card"><h1>🥔 PatatasMC</h1>
<p>Status: <b class="green">${state.phase}</b></p>
<p>Address: <b>${esc(state.playitAddress ?: state.address ?: "—")}</b></p>
<p>${esc(ServerEngine.liveStats()).replace("\n", "<br>")}</p>
${if (message != null) "<p><b>$message</b></p>" else ""}
<form method="post"><input name="command" placeholder="Server command, e.g. say hello">
<input type="hidden" name="token" value="$token"><button>Send</button></form>
<p>Free forever, no ads, no account. Local Wi-Fi only.</p></div>
<div class="card"><h3>Console</h3><pre>$logs</pre></div>
</body></html>"""
    }

    private fun respond(out: OutputStream, code: Int, html: String) {
        val bytes = html.toByteArray(Charsets.UTF_8)
        // Token rides in ?token=, so: no-referrer stops it leaking
        // to any external link, no-store keeps the page (and its
        // hidden token field) out of browser caches.
        val head = "HTTP/1.1 $code OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
            "Referrer-Policy: no-referrer\r\nCache-Control: no-store\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray())
        out.write(bytes)
        out.flush()
    }
}

/**
 * Wake-on-join for auto-sleep: while the server sleeps, this listens
 * on 25565, answers server-list pings with "Sleeping — join to wake",
 * and a real login attempt starts the server again. Minimal Minecraft
 * protocol (handshake + status + login-start detection only).
 */
object WakeProxy {
    // Same cap as the dashboard: thread-per-connection was unbounded,
    // so anyone who can reach 25565 while sleeping could pile up
    // threads (each may allocate a 1 MB packet buffer) next to the
    // app. A status ping needs 1; 8 is plenty. Excess is closed at
    // accept, never queued -- a real join retries and wakes it.
    private val slots = Semaphore(8)
    @Volatile private var socket: ServerSocket? = null
    val isRunning: Boolean get() = socket?.isClosed == false

    fun start(serverName: String, log: (String) -> Unit, onWake: () -> Unit) {
        if (isRunning) return
        thread(name = "wake-proxy", isDaemon = true) {
            try {
                val server = ServerSocket(25565)
                socket = server
                log("Server sleeping. Join the address to wake it up.")
                while (!server.isClosed) {
                    val client = try { server.accept() } catch (_: Exception) { break }
                    if (!slots.tryAcquire()) {
                        try { client.close() } catch (_: Exception) {}
                        continue
                    }
                    try {
                        thread(isDaemon = true) {
                            try {
                                if (handle(client, serverName)) {
                                    log("Join attempt — waking the server…")
                                    stop()
                                    onWake()
                                }
                            } finally { slots.release() }
                        }
                    } catch (_: Throwable) {
                        slots.release()
                        try { client.close() } catch (_: Exception) {}
                    }
                }
            } catch (e: Exception) {
                log("Wake listener failed: ${e.message}")
            }
        }
    }

    fun stop() {
        try { socket?.close() } catch (_: Exception) {}
        socket = null
    }

    /** Returns true on a login attempt (wake), false for status ping. */
    private fun handle(client: Socket, serverName: String): Boolean {
        // 15s read deadline + MOTD/pong write time.
        val done = armConnectionCap(client, 25_000)
        try {
            client.soTimeout = 10_000
            val deadline = System.nanoTime() + 15_000_000_000L
            val input = client.getInputStream()
            val out = client.getOutputStream()
            // Handshake packet: length, id 0, protocol, host, port, next state
            val handshake = readPacket(input, client, deadline) ?: return false
            var pos = 0
            fun varInt(data: ByteArray): Int {
                var result = 0; var shift = 0
                while (pos < data.size) {
                    val b = data[pos++].toInt()
                    result = result or ((b and 0x7F) shl shift)
                    if (b and 0x80 == 0) break
                    shift += 7
                }
                return result
            }
            varInt(handshake) // packet id
            varInt(handshake) // protocol
            val hostLen = varInt(handshake)
            pos += hostLen + 2 // host + port
            val nextState = varInt(handshake)
            if (nextState == 2) {
                // Login: tell the player to reconnect in a minute, wake.
                val msg = """{"text":"Server is waking up — reconnect in about a minute!"}"""
                writePacket(out, 0, msg.toByteArray(Charsets.UTF_8), stringPrefix = true)
                return true
            }
            // Status request -> sleeping MOTD, then ping/pong echo.
            readPacket(input, client, deadline)
            // serverName is free user text: unescaped quotes/backslashes
            // made invalid JSON, so clients showed "can't connect"
            // instead of the sleeping MOTD.
            val json = """{"version":{"name":"Sleeping","protocol":-1},""" +
                """"players":{"max":20,"online":0},""" +
                """"description":{"text":"💤 ${jsonEscape(serverName)} is sleeping — join to wake it"}}"""
            writePacket(out, 0, json.toByteArray(Charsets.UTF_8), stringPrefix = true)
            val ping = readPacket(input, client, deadline)
            if (ping != null && ping.size >= 9) {
                val payload = ping.copyOfRange(1, 9)
                writePacket(out, 1, payload, stringPrefix = false)
            }
            return false
        } catch (_: Exception) {
            return false
        } finally {
            done.set(true)
            try { client.close() } catch (_: Exception) {}
        }
    }

    private fun jsonEscape(s: String): String = buildString(s.length) {
        for (c in s) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
        }
    }

    private fun readVarInt(
        input: InputStream, client: Socket, deadlineNanos: Long
    ): Int? {
        var result = 0; var shift = 0
        while (shift < 35) {
            armReadDeadline(client, deadlineNanos)
            val b = input.read()
            if (b < 0) return null
            result = result or ((b and 0x7F) shl shift)
            if (b and 0x80 == 0) return result
            shift += 7
        }
        return null
    }

    private fun readPacket(
        input: InputStream, client: Socket, deadlineNanos: Long
    ): ByteArray? {
        val len = readVarInt(input, client, deadlineNanos) ?: return null
        if (len <= 0 || len > 1_000_000) return null
        val data = ByteArray(len)
        var read = 0
        while (read < len) {
            armReadDeadline(client, deadlineNanos)
            val n = input.read(data, read, len - read)
            if (n < 0) return null
            read += n
        }
        return data
    }

    private fun varIntBytes(value: Int): ByteArray {
        var v = value
        val out = mutableListOf<Byte>()
        while (true) {
            if (v and 0x7F.inv() == 0) { out += v.toByte(); break }
            out += ((v and 0x7F) or 0x80).toByte()
            v = v ushr 7
        }
        return out.toByteArray()
    }

    private fun writePacket(
        out: OutputStream, id: Int, payload: ByteArray, stringPrefix: Boolean
    ) {
        val body = varIntBytes(id) +
            (if (stringPrefix) varIntBytes(payload.size) else ByteArray(0)) + payload
        out.write(varIntBytes(body.size))
        out.write(body)
        out.flush()
    }
}
