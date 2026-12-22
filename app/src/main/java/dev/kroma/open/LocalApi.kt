package dev.kroma.open

import android.content.Context
import android.net.ConnectivityManager
import android.net.LocalServerSocket
import android.net.NetworkCapabilities
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The local picture API (Settings, off by default): other apps on this phone (SillyTavern and the like) ask the app for a
 * picture over HTTP at 127.0.0.1:8081, or the whole network when "allow the network" is on too.
 *
 * Two forms of the same thing, written here from their public descriptions (no code taken):
 *  - the AUTOMATIC1111 WebUI's: what SillyTavern's "Stable Diffusion WebUI (AUTOMATIC1111)" source calls. The lists it reads
 *    (models, samplers, ...) hold the model on Metheus's screen only; POST /sdapi/v1/txt2img answers when the picture is done.
 *  - Local Dream's: GET /health, POST /generate answered as server-sent events (progress, then complete or error), the
 *    picture as bare RGB like theirs. GET /status, /props and /last.png answer as the community fork of Kroma that first
 *    had this API describes them in its docs, so the SillyTavern scripts made for it keep working.
 *
 * A request may name the model (the screen switches to it, as if picked there), its LoRAs, the steps, the size (fitted to
 * the model) and the seed; what it leaves out is what is on Metheus's screen. The sampling is always the screen's. The start picture and the references on the screen are left out,
 * and the content filter is the same as for the Generate button: a refused prompt, a blurred or discarded picture is an error
 * here, never the picture. One picture at a time: a request while a picture is being drawn is answered busy.
 */
object LocalApi {
    const val PORT = 8081
    /** the port it listens on: Settings may move it off 8081 when another app (Local Dream) holds that */
    @Volatile var port = PORT; private set
    fun portOf(prefs: android.content.SharedPreferences) = prefs.getInt("api_port", PORT).takeIf { it in 1024..65535 } ?: PORT

    class Req(val prompt: String, val w: Int, val h: Int, val seed: Long?, val steps: Int = 0, val model: String = "",
              val loras: List<Pair<String, Int>>? = null)
    /** One request's picture: [png] (the saved file, with its settings in it) or [err], when [latch] opens */
    class Task {
        @Volatile var png: ByteArray? = null; @Volatile var err: String? = null
        @Volatile var seed = 0L; @Volatile var w = 0; @Volatile var h = 0
        val latch = CountDownLatch(1); val t0 = System.currentTimeMillis()
        fun fail(e: String) = apply { err = e; latch.countDown() }
    }

    /** the activity whose screen a request draws with (set on its start, cleared when it goes) */
    @Volatile var act: MainActivity? = null
    private var server: ServerSocket? = null
    // Patch 9 (loopback bypass): the same HTTP API also on an abstract-namespace Unix socket
    // (@metheus_api, no IP stack / VPN routing involved) and on a guarded second TCP port
    // (port+1, bound to all interfaces but only peers that are this phone itself are served),
    // because on the test phone Termux -> 127.0.0.1 requests arrive but replies never return.
    private var localServer: LocalServerSocket? = null
    private var guardServer: ServerSocket? = null
    @Volatile private var ownIps: Set<String> = emptySet()
    const val LOCAL_NAME = "metheus_api"
    val on get() = server?.isClosed == false

    @Synchronized fun start(lan: Boolean, at: Int = PORT, ctx: Context? = null): Boolean {
        port = at
        stop()
        return runCatching {
            val s = ServerSocket(); s.reuseAddress = true
            s.bind(InetSocketAddress(if (lan) InetAddress.getByName("0.0.0.0") else InetAddress.getByName("127.0.0.1"), port))
            server = s
            thread(name = "kroma-api", isDaemon = true) {
                while (!s.isClosed) {
                    val c = runCatching { s.accept() }.getOrNull() ?: break
                    Logs.add("local API accepted ${c.remoteSocketAddress}")
                    thread(name = "kroma-api-client", isDaemon = true) {
                        runCatching { serve(c) }.onFailure {
                            Logs.add("local API request failed: ${it.javaClass.simpleName}: ${it.message}")
                        }
                    }
                }
            }
            // Diagnostic only: verify that this app process can connect to its own HTTP listener and read the reply.
            // Use real CRLF delimiters and stop at Content-Length; do not wait for EOF/connection teardown.
            thread(name = "kroma-api-loopback-selftest", isDaemon = true) {
                val startedAt = System.currentTimeMillis()
                runCatching {
                    Socket().use { probe ->
                        probe.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 3000)
                        probe.soTimeout = 10_000
                        val request = "GET /health HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n"
                        val requestBytes = request.toByteArray(Charsets.ISO_8859_1)
                        Logs.add("local API selftest connected at " + System.currentTimeMillis() + " readTimeout=" + probe.soTimeout + " requestBytes=" + requestBytes.size + " crlfTerminated=" + request.endsWith("\r\n\r\n"))
                        probe.getOutputStream().write(requestBytes)
                        probe.getOutputStream().flush()
                        Logs.add("local API selftest request written at " + System.currentTimeMillis())
                        val input = BufferedInputStream(probe.getInputStream())
                        val status = readLine(input) ?: throw java.io.IOException("empty HTTP status line")
                        Logs.add("local API selftest status received at " + System.currentTimeMillis() + ": " + status)
                        var contentLength = -1
                        while (true) {
                            val header = readLine(input) ?: throw java.io.IOException("EOF while reading response headers")
                            if (header.isEmpty()) break
                            val colon = header.indexOf(':')
                            if (colon > 0 && header.substring(0, colon).equals("Content-Length", true)) {
                                contentLength = header.substring(colon + 1).trim().toIntOrNull() ?: -1
                            }
                        }
                        Logs.add("local API selftest headers complete at " + System.currentTimeMillis() + " contentLength=" + contentLength)
                        if (contentLength < 0) throw java.io.IOException("missing or invalid Content-Length")
                        val body = ByteArray(contentLength)
                        var offset = 0
                        while (offset < body.size) {
                            val count = input.read(body, offset, body.size - offset)
                            if (count < 0) throw java.io.IOException("EOF in response body after " + offset + "/" + contentLength + " bytes")
                            offset += count
                        }
                        Logs.add("local API selftest received bytes=" + (status.toByteArray(Charsets.ISO_8859_1).size + contentLength) + " status=" + status + " bodyBytes=" + offset + " elapsedMs=" + (System.currentTimeMillis() - startedAt))
                    }
                }.onFailure {
                    Logs.add("local API selftest failed at " + System.currentTimeMillis() + " elapsedMs=" + (System.currentTimeMillis() - startedAt) + ": " + it.javaClass.simpleName + ": " + it.message)
                }
            }
            logNetworks(ctx)
            startAbstract()
            if (!lan) startGuarded()
            reverseProbe()
            Logs.add("local API on ${if (lan) "0.0.0.0" else "127.0.0.1"}:$port"); true
        }.getOrElse { Logs.add("local API could not start: ${it.message}"); false }
    }
    @Synchronized fun stop() {
        server?.let { runCatching { it.close() }; Logs.add("local API off") }; server = null
        localServer?.let { runCatching { it.close() } }; localServer = null
        guardServer?.let { runCatching { it.close() } }; guardServer = null
    }

    /** Every network the system shows this app, with transports: is a VPN the active network, and what else exists? */
    private fun logNetworks(ctx: Context?) {
        if (ctx == null) { Logs.add("local API networks: no context"); return }
        runCatching {
            Logs.add("local API app targetSdk=${ctx.applicationInfo.targetSdkVersion} sdk=${android.os.Build.VERSION.SDK_INT}")
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
            val ips = mutableSetOf<String>()
            for (n in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(n)
                val lp = cm.getLinkProperties(n)
                val transports = listOf(
                    NetworkCapabilities.TRANSPORT_WIFI to "wifi", NetworkCapabilities.TRANSPORT_CELLULAR to "cell",
                    NetworkCapabilities.TRANSPORT_VPN to "vpn", NetworkCapabilities.TRANSPORT_ETHERNET to "eth",
                ).filter { caps?.hasTransport(it.first) == true }.joinToString("+") { it.second }
                val addrs = lp?.linkAddresses?.map { it.address.hostAddress ?: "?" } ?: emptyList()
                addrs.filter { ':' !in it }.forEach { ips += it }
                Logs.add("local API network $n transports=$transports iface=${lp?.interfaceName} addrs=$addrs active=${n == cm.activeNetwork}")
            }
            ownIps = ips
            Logs.add("local API own IPv4 addresses: $ips")
        }.onFailure { Logs.add("local API networks failed: ${it.javaClass.simpleName}: ${it.message}") }
    }

    /** Abstract-namespace Unix socket: same HTTP, but no IP routing, so a VPN cannot swallow the reply. */
    private fun startAbstract() {
        runCatching {
            val ls = LocalServerSocket(LOCAL_NAME); localServer = ls
            Logs.add("local API abstract socket @$LOCAL_NAME listening")
            thread(name = "kroma-api-abstract", isDaemon = true) {
                while (true) {
                    val c = runCatching { ls.accept() }.getOrNull() ?: break
                    thread(name = "kroma-api-abstract-client", isDaemon = true) {
                        val peer = runCatching { c.peerCredentials }.getOrNull()
                        Logs.add("local API abstract accepted peer uid=${peer?.uid} pid=${peer?.pid}")
                        runCatching {
                            c.soTimeout = 30_000
                            serveStreams(c.inputStream, c.outputStream, "abstract", { ms -> runCatching { c.soTimeout = ms } }) {
                                runCatching { c.shutdownOutput() }
                            }
                        }.onFailure { Logs.add("local API abstract request failed: ${it.javaClass.simpleName}: ${it.message}") }
                        runCatching { c.close() }
                    }
                }
            }
        }.onFailure { Logs.add("local API abstract socket could not start: ${it.javaClass.simpleName}: ${it.message}") }
    }

    /**
     * Second TCP listener on port+1 via the phone's own interface addresses (e.g. its Wi-Fi IP).
     * Bound to all interfaces only so the phone can reach itself that way; any peer that is not
     * this phone (loopback or one of its own addresses) is dropped before a byte is read.
     */
    private fun startGuarded() {
        runCatching {
            val gs = ServerSocket(); gs.reuseAddress = true
            gs.bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), port + 1))
            guardServer = gs
            Logs.add("local API guarded self-only listener on 0.0.0.0:${port + 1} (own ips $ownIps)")
            thread(name = "kroma-api-guarded", isDaemon = true) {
                while (!gs.isClosed) {
                    val c = runCatching { gs.accept() }.getOrNull() ?: break
                    val peerIp = (c.remoteSocketAddress as? InetSocketAddress)?.address?.hostAddress ?: "?"
                    if (peerIp != "127.0.0.1" && peerIp !in ownIps) {
                        Logs.add("local API guarded dropped non-self peer $peerIp")
                        runCatching { c.close() }; continue
                    }
                    Logs.add("local API guarded accepted self peer $peerIp")
                    thread(name = "kroma-api-guarded-client", isDaemon = true) {
                        runCatching { serve(c) }.onFailure {
                            Logs.add("local API guarded request failed: ${it.javaClass.simpleName}: ${it.message}")
                        }
                    }
                }
            }
        }.onFailure { Logs.add("local API guarded listener could not start: ${it.javaClass.simpleName}: ${it.message}") }
    }

    /** Reverse direction check: can this app read a reply from a server in another app (Termux on 8765)? */
    private fun reverseProbe() {
        thread(name = "kroma-api-reverse-probe", isDaemon = true) {
            val t0 = System.currentTimeMillis()
            runCatching {
                Socket().use { probe ->
                    probe.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 8765), 3000)
                    probe.soTimeout = 5000
                    probe.getOutputStream().write("GET / HTTP/1.0\r\nHost: 127.0.0.1\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                    probe.getOutputStream().flush()
                    val first = readLine(BufferedInputStream(probe.getInputStream()))
                    Logs.add("local API reverse probe 127.0.0.1:8765 first line: $first elapsedMs=${System.currentTimeMillis() - t0}")
                }
            }.onFailure {
                Logs.add("local API reverse probe 127.0.0.1:8765 failed (only meaningful if a Termux server is running there): ${it.javaClass.simpleName}: ${it.message}")
            }
        }
    }

    // Diagnostic snapshot only: do not alter socket options or routing while investigating loopback replies.
    private fun socketDiagnostics(sock: Socket): String = buildString {
        append("local=${runCatching { sock.localSocketAddress }.getOrNull()}")
        append(" remote=${runCatching { sock.remoteSocketAddress }.getOrNull()}")
        append(" bound=${sock.isBound} connected=${sock.isConnected} closed=${sock.isClosed}")
        append(" inputShutdown=${sock.isInputShutdown} outputShutdown=${sock.isOutputShutdown}")
        append(" localPort=${runCatching { sock.localPort }.getOrDefault(-1)} remotePort=${runCatching { sock.port }.getOrDefault(-1)}")
        append(" sendBuffer=${runCatching { sock.sendBufferSize }.getOrDefault(-1)} receiveBuffer=${runCatching { sock.receiveBufferSize }.getOrDefault(-1)}")
        append(" tcpNoDelay=${runCatching { sock.tcpNoDelay }.getOrDefault(false)} keepAlive=${runCatching { sock.keepAlive }.getOrDefault(false)}")
        append(" soLinger=${runCatching { sock.soLinger }.getOrDefault(-1)} channel=${runCatching { sock.channel }.getOrNull()}")
    }

    // ------------------------------------------------------------------ HTTP (one request a connection)

    private fun readLine(i: InputStream): String? {
        val b = StringBuilder(); while (true) { val c = i.read(); if (c < 0) return if (b.isEmpty()) null else b.toString()
            if (c == '\n'.code) return b.toString().trimEnd('\r'); if (b.length > 16384) return null; b.append(c.toChar()) }
    }

    private fun serve(c: Socket) = c.use { sock ->
        sock.soTimeout = 30_000
        sock.tcpNoDelay = true
        Logs.add("local API accepted socket details: ${socketDiagnostics(sock)}")
        serveStreams(sock.getInputStream(), sock.getOutputStream(), "tcp ${sock.remoteSocketAddress}",
            { ms -> sock.soTimeout = ms }) {
            // Connection: close is already advertised. Half-close the write side explicitly so the peer gets
            // a TCP FIN after the response bytes, rather than relying only on close() at the end of use{}.
            runCatching { sock.shutdownOutput(); Logs.add("local API output shutdown complete") }
                .onFailure { Logs.add("local API output shutdown failed: ${it.javaClass.simpleName}: ${it.message}") }
        }
    }

    /** One HTTP request over any stream pair: TCP loopback, the guarded self-only port, or the abstract socket. */
    private fun serveStreams(rawIn: InputStream, out: OutputStream, label: String,
                             setTimeout: (Int) -> Unit, shutdown: () -> Unit) {
        val inp = BufferedInputStream(rawIn)
        val requestLine = readLine(inp) ?: run {
            Logs.add("local API ($label): empty request")
            return
        }
        Logs.add("local API ($label) request line received")
        val parts = requestLine.split(" ")
        if (parts.size < 2) {
            Logs.add("local API ($label): malformed request line")
            return
        }
        var len = 0; var chunked = false
        while (true) { val h = readLine(inp) ?: break; if (h.isEmpty()) break
            val k = h.indexOf(':'); if (k <= 0) continue
            val name = h.substring(0, k).trim(); val v = h.substring(k + 1).trim()
            if (name.equals("content-length", true)) len = v.toIntOrNull() ?: 0
            if (name.equals("transfer-encoding", true) && v.contains("chunked", true)) chunked = true
            if (name.equals("expect", true) && v.equals("100-continue", true)) { out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.ISO_8859_1)); out.flush() } }
        Logs.add("local API ($label) headers read; body length=$len chunked=$chunked")
        val buf = java.io.ByteArrayOutputStream()
        fun take(n: Int): Boolean { if (buf.size() + n > 64 shl 20) return false; val b = ByteArray(n); var got = 0
            while (got < n) { val r = inp.read(b, got, n - got); if (r < 0) break; got += r }; buf.write(b, 0, got); return true }
        val fits = if (!chunked) take(len) else run { var ok = true
            while (true) { val n = (readLine(inp) ?: break).substringBefore(';').trim().toIntOrNull(16) ?: break
                if (n == 0) { readLine(inp); break }; if (!take(n)) { ok = false; break }; readLine(inp) }; ok }
        if (!fits) { send(out, 413, err("request too large")); shutdown(); return }
        setTimeout(0)       // a picture takes minutes
        val method = parts[0].uppercase()
        val path = parts[1].substringBefore('?').trimEnd('/').ifEmpty { "/" }
        Logs.add("local API ($label) routing $method $path")
        route(method, path, buf.toString("UTF-8"), out)
        Logs.add("local API ($label) route returned for $method $path")
        shutdown()
        Logs.add("local API ($label) response sent for $method $path")
    }

    private fun head(code: Int, type: String, len: Long?) = buildString {
        append("HTTP/1.1 $code ${when (code) { 200 -> "OK"; 204 -> "No Content"; 400 -> "Bad Request"; 404 -> "Not Found"; 409 -> "Conflict"
            413 -> "Payload Too Large"; 501 -> "Not Implemented"; 503 -> "Service Unavailable"; else -> "Error" }}\r\n")
        append("Content-Type: $type\r\n"); if (len != null) append("Content-Length: $len\r\n")
        // a page in a browser (SillyTavern's own scripts) may call it too
        append("Access-Control-Allow-Origin: *\r\nAccess-Control-Allow-Headers: *\r\nAccess-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
        append("Cache-Control: no-cache\r\nConnection: close\r\n\r\n")
    }
    private fun send(out: OutputStream, code: Int, body: String, type: String = "application/json") {
        val b = body.toByteArray(Charsets.UTF_8)
        var stage = "prepare"
        Logs.add("local API send begin code=$code bytes=${b.size}")
        try {
            val h = head(code, "$type; charset=utf-8", b.size.toLong()).toByteArray(Charsets.ISO_8859_1)
            val response = ByteArray(h.size + b.size)
            System.arraycopy(h, 0, response, 0, h.size)
            System.arraycopy(b, 0, response, h.size, b.size)
            stage = "response"
            Logs.add("local API send combined begin bytes=${response.size} headers=${h.size} body=${b.size}")
            out.write(response)
            Logs.add("local API send combined written")
            stage = "flush"
            out.flush()
            Logs.add("local API send flush complete")
        } catch (e: Exception) {
            Logs.add("local API send failed at $stage: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
    }
    private fun err(m: String) = JSONObject().put("error", m).put("detail", m).toString()

    private fun modelName(): String = act?.apiModel?.invoke() ?: "Metheus"

    private fun route(method: String, path: String, body: String, out: OutputStream) {
        if (method == "OPTIONS") { out.write(head(204, "text/plain", 0).toByteArray(Charsets.ISO_8859_1)); out.flush(); return }
        val get = method == "GET"
        when {
            get && path == "/" -> send(out, 200, "Metheus local picture API\n\nGET  /health\nPOST /generate  (Local Dream form, server-sent events)\n" +
                "GET  /sdapi/v1/options, /sdapi/v1/sd-models, /sdapi/v1/progress\nPOST /sdapi/v1/txt2img  (AUTOMATIC1111 form)\nPOST /sdapi/v1/interrupt\n\n" +
                "Draws with the model, LoRAs and steps on Metheus's screen.\n", "text/plain")
            get && path == "/status" -> send(out, 200, JSONObject().put("status", "ok").put("app", "Metheus").put("version", BuildConfig.VERSION_NAME)
                .put("port", port).put("activity", act != null).put("busy", act?.running == true).put("generating", act?.running == true).toString())
            get && path == "/props" -> send(out, 200, (act?.apiProps?.invoke() ?: JSONObject()).toString())
            get && path == "/last.png" -> { val f = act?.lastFile?.takeIf { it.isFile }
                if (f == null) send(out, 404, err("no picture yet")) else { val b = f.readBytes()
                    out.write(head(200, "image/png", b.size.toLong()).toByteArray(Charsets.ISO_8859_1)); out.write(b); out.flush() } }
            get && (path == "/health" || path == "/internal/ping") -> send(out, 200, JSONObject().put("status", "ok").toString())
            path == "/sdapi/v1/options" -> send(out, 200, if (get) JSONObject().put("sd_model_checkpoint", modelName()).put("sd_vae", "Automatic")
                .put("CLIP_stop_at_last_layers", 1).toString() else "{}")     // a model chosen there is not taken: the screen's draws
            get && path == "/sdapi/v1/sd-models" -> send(out, 200, JSONArray().put(JSONObject().put("title", modelName()).put("model_name", modelName())
                .put("hash", JSONObject.NULL).put("sha256", JSONObject.NULL).put("filename", modelName()).put("config", JSONObject.NULL)).toString())
            get && path == "/sdapi/v1/samplers" -> send(out, 200, JSONArray().put(JSONObject().put("name", "Euler").put("aliases", JSONArray().put("euler")).put("options", JSONObject())).toString())
            get && path == "/sdapi/v1/schedulers" -> send(out, 200, JSONArray().put(JSONObject().put("name", "automatic").put("label", "Automatic")).toString())
            get && path == "/sdapi/v1/embeddings" -> send(out, 200, JSONObject().put("loaded", JSONObject()).put("skipped", JSONObject()).toString())
            get && path.startsWith("/sdapi/v1/") && path.substringAfterLast('/') in setOf("upscalers", "latent-upscale-modes", "sd-vae", "sd-modules",
                "loras", "prompt-styles", "hypernetworks", "face-restorers", "realesrgan-models", "scripts") -> send(out, 200, "[]")
            get && path == "/sdapi/v1/progress" -> send(out, 200, progress().toString())
            !get && (path == "/sdapi/v1/interrupt" || path == "/sdapi/v1/skip") -> { interrupt(); send(out, 200, "{}") }
            !get && path == "/sdapi/v1/txt2img" -> txt2img(body, out)
            !get && path == "/sdapi/v1/img2img" -> send(out, 501, err("Metheus's local API makes new pictures only (txt2img)"))
            !get && path == "/generate" -> generateSse(body, out)
            else -> send(out, 404, err("not found: $method $path"))
        }
    }

    private fun progress(): JSONObject {
        val a = act; val busy = a?.running == true && a.apiTask != null
        val i = a?.stepNow ?: -1; val n = a?.stepsNow ?: 0
        return JSONObject().put("progress", if (busy && n > 0 && i >= 0) ((i + 1).toDouble() / n).coerceIn(0.0, 1.0) else 0.0).put("eta_relative", 0.0)
            .put("state", JSONObject().put("job_count", if (busy) 1 else 0).put("sampling_step", (i + 1).coerceAtLeast(0)).put("sampling_steps", n).put("interrupted", false))
            .put("current_image", JSONObject.NULL).put("textinfo", JSONObject.NULL)
    }
    /** the busy answer as the fork's docs give it (a script may look for "busy") */
    private const val BUSY = "busy: another generation is running"

    /** a PNG as bare RGB, 3 bytes a pixel row by row, as Local Dream and the fork send the picture */
    private fun rgb(png: ByteArray): ByteArray? {
        val bm = android.graphics.BitmapFactory.decodeByteArray(png, 0, png.size) ?: return null
        val w = bm.width; val h = bm.height; val px = IntArray(w); val o = ByteArray(w * h * 3); var k = 0
        for (y in 0 until h) { bm.getPixels(px, 0, w, 0, y, w, 1)
            for (c in px) { o[k++] = (c shr 16).toByte(); o[k++] = (c shr 8).toByte(); o[k++] = c.toByte() } }
        bm.recycle(); return o
    }

    private fun interrupt() { val a = act ?: return; if (a.running && a.apiTask != null) { a.stopRequested = true; Engine.abort(true) } }

    private fun parse(body: String): Req? = runCatching { JSONObject(body) }.getOrNull()?.let { o ->
        val p = o.optString("prompt").trim(); if (p.isEmpty()) return null
        var w = o.optInt("width", 0); var h = o.optInt("height", 0)
        // Local Dream's "size": one side for a square
        if (w <= 0 || h <= 0) o.optInt("size", 0).takeIf { it > 0 }?.let { w = it; h = it }
        // "loras": ["name"] (strength 100) or [{"name": ..., "pct": 80}]; left out, the screen's LoRAs for that model
        val l = o.optJSONArray("loras")?.let { a -> (0 until a.length()).mapNotNull { i -> when (val e = a.opt(i)) {
            is String -> e.takeIf { it.isNotBlank() }?.let { it to 100 }
            is JSONObject -> e.optString("name").takeIf { it.isNotBlank() }?.let { it to e.optInt("pct", 100).coerceIn(-1000, 1000) }
            else -> null } } }
        Req(p, w, h, o.optLong("seed", -1L).takeIf { it >= 0 }, o.optInt("steps", 0), o.optString("model").trim().lowercase(), l)
    }

    /** Starts the picture on the screen's thread; the task fails at once when it cannot start (busy, no model, the prompt refused) */
    private fun begin(r: Req): Task {
        val a = act ?: return Task().fail("Metheus is not open: open the app (it can stay in the background)")
        val t = Task()
        synchronized(this) { if (a.running || a.apiTask != null) return t.fail(BUSY); a.apiTask = t }
        val ready = CountDownLatch(1); var e: String? = "Metheus's main screen is not open"
        a.runOnUiThread { e = runCatching { a.apiGo?.invoke(r) ?: return@runCatching null }.getOrElse { it.message ?: it.javaClass.simpleName }
            .let { if (a.apiGo == null) "Metheus's main screen is not open" else it }; ready.countDown() }
        if (!ready.await(20, TimeUnit.SECONDS)) e = "Metheus did not answer"
        e?.let { a.apiTask = null; t.fail(it) }
        return t
    }

    private fun txt2img(body: String, out: OutputStream) {
        val r = parse(body) ?: return send(out, 400, err("no prompt"))
        val t = begin(r); t.latch.await()
        val png = t.png ?: return send(out, if (t.err == BUSY) 409 else 500, err(t.err ?: "no picture"))
        val info = JSONObject().put("prompt", r.prompt).put("seed", t.seed).put("width", t.w).put("height", t.h).put("sd_model_name", modelName())
        send(out, 200, JSONObject().put("images", JSONArray().put(android.util.Base64.encodeToString(png, android.util.Base64.NO_WRAP)))
            .put("parameters", JSONObject()).put("info", info.toString()).toString())
    }

    private fun generateSse(body: String, out: OutputStream) {
        val r = parse(body) ?: return send(out, 400, err("no prompt"))
        out.write(head(200, "text/event-stream", null).toByteArray(Charsets.ISO_8859_1)); out.flush()
        // the kind is in the data too ("type"): the scripts read only the data lines
        fun event(name: String, o: JSONObject) { o.put("type", name); out.write("event: $name\ndata: $o\n\n".toByteArray(Charsets.UTF_8)); out.flush() }
        val t = begin(r)
        var last = -2
        while (!t.latch.await(700, TimeUnit.MILLISECONDS)) {
            val a = act ?: break; val i = a.stepNow
            // the asker gone (the write fails): the picture is stopped, as Local Dream does
            if (i != last) { last = i; if (runCatching { a.stepsNow.let { n -> val s = (i + 1).coerceAtLeast(0)
                event("progress", JSONObject().put("step", s).put("total_steps", n).put("percent", if (n > 0) s * 100 / n else 0)) } }.isFailure) { interrupt(); t.latch.await(); return } }
        }
        val raw = t.png?.let { rgb(it) }
        if (raw == null) event("error", JSONObject().put("message", t.err ?: "no picture"))
        else event("complete", JSONObject().put("image", android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP)).put("format", "rgb")
            .put("seed", t.seed).put("width", t.w).put("height", t.h).put("generation_time_ms", System.currentTimeMillis() - t.t0))
    }
}
