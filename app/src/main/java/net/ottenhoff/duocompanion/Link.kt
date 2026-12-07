package net.ottenhoff.duocompanion

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * The connection to a console's phone bridge (docs/PROTOCOL.md, v1). Everything here runs on the main thread except
 * frame decoding, which runs on OkHttp's reader thread. It reconnects by itself until [stop].
 *
 * Presence: the link exists only while the viewer is started, so after `welcome` it says `view shown` and pings every
 * 500 ms; [stop] says `view shown:false` and `bye`. Touches are sent only while welcomed, never queued.
 */
class Link(private val target: ConsoleAddress, private val clientName: String, private val listener: Listener) {

    enum class State { CONNECTING, CONNECTED, WAITING }

    interface Listener {
        fun onState(state: State, detail: String)
        fun onWelcome(welcome: JSONObject)
        /** Draw the box now: the link acknowledges it as soon as this returns. */
        fun onBox(box: Box)
        fun onClear()
        fun onGame(state: String)
        fun onHaptic(amplitude: Float, ms: Int, respectSystem: Boolean, kind: Int)
        /** The console refused us for good (wrong or missing token): the link has stopped. */
        fun onRefused(code: String, message: String)
        fun onStats(line: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)   // our JSON ping notices a dead link (QUIET_MS)
        .build()

    private var ws: WebSocket? = null
    private var gen = 0               // which socket a callback belongs to
    private var running = false
    private var welcomed = false
    private var everWelcomed = false  // a game welcomed us before: a later game welcome is a reconnect, ask for the whole page
    private var retryMs = RETRY_FIRST_MS
    private var lastHeard = 0L
    private var panelW = 0
    private var panelH = 0
    private var pingId = 0
    private val pingSent = HashMap<Int, Long>()

    /** Bumped on every welcome, -1 while not welcomed: a finger belongs to the connection its down was sent on. */
    var epoch = -1
        private set
    private var epochs = 0

    // statistics, one line a second
    private var tick = 0
    private var frames = 0
    private var wholes = 0
    private var bytesIn = 0L
    private var rttSum = 0L
    private var rttN = 0
    private var pageW = 0
    private var pageH = 0

    fun start() {
        if (running) return
        running = true
        connect()
        main.postDelayed(pinger, PING_MS)
    }

    fun stop() {
        if (!running) return
        running = false
        main.removeCallbacksAndMessages(null)
        val s = ws
        if (s != null && welcomed) {
            send(JSONObject().put("t", "view").put("shown", false))
            send(JSONObject().put("t", "bye"))
        }
        s?.close(1000, null)
        ws = null
        gen++
        welcomed = false
        epoch = -1
    }

    /** The viewer's drawing area in pixels: told now if welcomed, else right after the next welcome. */
    fun setPanel(w: Int, h: Int) {
        if (w <= 0 || h <= 0 || (w == panelW && h == panelH)) return
        panelW = w; panelH = h
        if (welcomed) sendPanel()
    }

    /** `touch` with these fingers; false (and nothing sent) while the link is down. */
    fun sendTouch(fingers: JSONArray): Boolean {
        if (!welcomed) return false
        return send(JSONObject().put("t", "touch").put("fingers", fingers))
    }

    private fun connect() {
        val g = ++gen
        welcomed = false
        epoch = -1
        listener.onState(State.CONNECTING, target.label)
        val req = try {
            Request.Builder().url(target.url).build()
        } catch (e: IllegalArgumentException) {
            running = false
            listener.onRefused("address", "Not a usable address: ${target.label}")
            return
        }
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                main.post { if (g == gen) opened() }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                main.post { if (g == gen) onText(text) }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val box = try {
                    Box.parse(bytes.toByteArray())
                } catch (e: Exception) {
                    main.post { if (g == gen) lost("a bad frame (${e.message})") }
                    return
                }
                if (box != null) main.post { if (g == gen) onBox(box) }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                main.post { if (g == gen) lost(if (reason.isNotEmpty()) "closed: $reason" else "closed by the console") }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                main.post { if (g == gen) lost(t.message ?: t.javaClass.simpleName) }
            }
        })
    }

    private fun opened() {
        lastHeard = SystemClock.elapsedRealtime()
        val hello = JSONObject()
            .put("t", "hello")
            .put("proto", 1)
            .put("client", JSONObject().put("name", clientName).put("app", "duo-companion"))
            .put("caps", JSONObject().put("encodings", JSONArray().put("qoi").put("raw")).put("ack", true))
        target.token?.let { hello.put("k", it) }
        // The drawing area already in hello, so the console has it before the first frame; panel messages follow on changes
        if (panelW > 0 && panelH > 0) hello.put("panel", JSONObject().put("w", panelW).put("h", panelH))
        send(hello)
    }

    private fun onText(text: String) {
        lastHeard = SystemClock.elapsedRealtime()
        val m = try { JSONObject(text) } catch (e: Exception) { return }
        when (m.optString("t")) {
            "welcome" -> {
                welcomed = true
                epoch = ++epochs
                retryMs = RETRY_FIRST_MS
                // A game's bridge after an earlier game welcome: ask for the whole page. Not to the launcher's lobby
                // (game state "none"), which has no page and ignores frame messages.
                val inGame = m.optJSONObject("game")?.optString("state") != "none"
                if (inGame && everWelcomed) send(JSONObject().put("t", "frame.full"))
                if (inGame) everWelcomed = true
                m.optJSONObject("canvas")?.let { pageW = it.optInt("w"); pageH = it.optInt("h") }
                listener.onWelcome(m)
                listener.onState(State.CONNECTED, target.label)
                sendPanel()
                send(JSONObject().put("t", "view").put("shown", true))
            }
            "pong" -> pingSent.remove(m.optInt("id", -1))?.let { rttSum += SystemClock.elapsedRealtime() - it; rttN++ }
            "frame.clear" -> listener.onClear()
            "game" -> listener.onGame(m.optString("state"))
            "haptic" -> listener.onHaptic(
                m.optDouble("amplitude", 1.0).toFloat(), m.optInt("ms", 20),
                m.optBoolean("respect_system", true), m.optInt("kind", 0),
            )
            "error" -> {
                val code = m.optString("code")
                if (code == "token") {   // docs/PROTOCOL.md: a missing or stale token is final; scan the code again
                    stop()
                    listener.onRefused(code, m.optString("message"))
                }
            }
            "bye" -> lost("the console said bye")
        }
    }

    private fun onBox(box: Box) {
        if (!welcomed) return
        listener.onBox(box)
        send(JSONObject().put("t", "frame.ack").put("seq", box.seq))
        frames++
        if (box.whole) wholes++
        bytesIn += box.wireBytes
        pageW = box.pw; pageH = box.ph
    }

    private fun lost(why: String) {
        ws?.cancel()
        ws = null
        gen++
        welcomed = false
        epoch = -1
        pingSent.clear()
        if (!running) return
        listener.onState(State.WAITING, why)
        main.postDelayed({ if (running) connect() }, retryMs)
        retryMs = (retryMs * 2).coerceAtMost(RETRY_MAX_MS)
    }

    private val pinger = object : Runnable {
        override fun run() {
            if (!running) return
            val now = SystemClock.elapsedRealtime()
            if (welcomed) {
                if (now - lastHeard > QUIET_MS) {
                    lost("no answer for ${QUIET_MS / 1000} s")
                } else {
                    pingSent[++pingId] = now
                    if (pingSent.size > 16) pingSent.remove(pingSent.keys.min())
                    send(JSONObject().put("t", "ping").put("id", pingId))
                }
            }
            if (++tick % 2 == 0) {
                val rtt = if (rttN > 0) " · ping ${rttSum / rttN} ms" else ""
                listener.onStats("$frames frames/s ($wholes whole) · ${bytesIn / 1024} kB/s$rtt · page ${pageW}×$pageH")
                frames = 0; wholes = 0; bytesIn = 0; rttSum = 0; rttN = 0
            }
            main.postDelayed(this, PING_MS)
        }
    }

    private fun sendPanel() {
        if (panelW > 0 && panelH > 0) send(JSONObject().put("t", "panel").put("w", panelW).put("h", panelH))
    }

    private fun send(m: JSONObject): Boolean = ws?.send(m.toString()) ?: false

    companion object {
        private const val PING_MS = 500L        // the console counts a showing viewer gone 1.5 s after its last message
        private const val QUIET_MS = 3000L      // pongs come every 500 ms; this long without anything is a dead link
        private const val RETRY_FIRST_MS = 500L
        private const val RETRY_MAX_MS = 4000L
    }
}
