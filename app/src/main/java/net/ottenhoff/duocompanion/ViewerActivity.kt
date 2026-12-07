package net.ottenhoff.duocompanion

import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject

/** The companion page, full screen, while connected to one console. Started: linked and shown; stopped: link closed. */
class ViewerActivity : ComponentActivity(), Link.Listener {

    private lateinit var target: ConsoleAddress
    private lateinit var page: PageView
    private lateinit var status: TextView
    private lateinit var statusBox: LinearLayout
    private lateinit var exits: LinearLayout
    private lateinit var stats: TextView
    private lateinit var controls: LinearLayout
    private val controlsBar = RectF()
    private lateinit var haptics: Haptics
    private var link: Link? = null

    private var linkState = Link.State.CONNECTING
    private var linkDetail = ""
    /** The console's game as it last told us: "none" (the launcher's lobby), "starting", "resumed", "suspended"; null before a welcome */
    private var gameState: String? = null
    private var refusal: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        target = ConsoleAddress(
            intent.getStringExtra(EXTRA_HOST) ?: run { finish(); return },
            intent.getIntExtra(EXTRA_PORT, ConsoleAddress.DEFAULT_PORT),
            intent.getStringExtra(EXTRA_TOKEN),
        )
        haptics = Haptics(this)

        page = PageView(this)
        page.onPanel = { w, h -> link?.setPanel(w, h) }
        page.sendTouch = { fingers -> link?.sendTouch(fingers) ?: false }
        page.epoch = { link?.epoch ?: -1 }
        page.onBar = { bar, side -> placeControls(bar, side) }

        // Rotate, in the bar the letterbox leaves beside (landscape) or above (portrait) the page; Back is the system's own (its bar stays shown)
        controls = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            orientation = if (resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            addView(roundButton("\u27F3", "Rotate") { rotate() })
        }
        controls.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> centreControls() }
        requestedOrientation = orientationPref()

        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
        }
        // A way out of every state that isn't the live page: scan a new code, or the connect screen's Advanced
        exits = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 24, 0, 0)
            addView(Button(context).apply { text = "Scan a new code"; setOnClickListener { backToConnect(scan = true) } })
            addView(Button(context).apply { text = "Advanced"; setOnClickListener { backToConnect(advanced = true) } })
        }
        statusBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xB0000000.toInt())
            setPadding(32, 24, 32, 24)
            addView(status, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { gravity = Gravity.CENTER_HORIZONTAL })
            addView(exits, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { gravity = Gravity.CENTER_HORIZONTAL })
        }
        stats = TextView(this).apply {
            setTextColor(0xFFB0F0B0.toInt())
            setBackgroundColor(0x80000000.toInt())
            textSize = 11f
            setPadding(12, 6, 12, 6)
            visibility = if (intent.getBooleanExtra(EXTRA_STATS, false)) View.VISIBLE else View.GONE
        }
        setContentView(FrameLayout(this).apply {
            addView(page, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(statusBox, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
            addView(stats, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START))
            addView(controls, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        })

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.statusBars())   // the navigation bar stays: system Back, in the black beside the page
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        updateStatus()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Before the new layout pass: the buttons' column or row matches the bar the page will leave
        controls.orientation = if (newConfig.orientation == Configuration.ORIENTATION_PORTRAIT) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
    }

    override fun onStart() {
        super.onStart()
        if (refusal != null) return
        link = Link(target, Build.MODEL ?: "phone", this).also {
            if (page.width > 0) it.setPanel(page.width, page.height)
            it.start()
        }
    }

    override fun onStop() {
        link?.stop()
        link = null
        super.onStop()
    }

    // ---- Link.Listener (main thread) ----

    override fun onState(state: Link.State, detail: String) {
        linkState = state
        linkDetail = detail
        updateStatus()
    }

    override fun onWelcome(welcome: JSONObject) {
        // An older console sends no game state: a game it is, running
        gameState = welcome.optJSONObject("game")?.optString("state")?.ifEmpty { null } ?: "resumed"
        if (gameState == "none") {
            page.reset()   // the launcher's lobby: no page until a game starts
        } else {
            welcome.optJSONObject("canvas")?.let { page.ensurePage(it.optInt("w"), it.optInt("h")) }
        }
    }

    override fun onBox(box: Box) {
        val first = !page.showsPage
        page.applyBox(box)
        if (first) updateStatus()
    }

    override fun onClear() = page.clear()

    override fun onGame(state: String) {
        gameState = state
        if (state == "starting") page.reset()   // the lobby closes next; the game's bridge answers on the same port
        updateStatus()
    }

    override fun onHaptic(amplitude: Float, ms: Int, respectSystem: Boolean, kind: Int) =
        haptics.play(amplitude, ms, respectSystem)

    override fun onRefused(code: String, message: String) {
        refusal = if (code == "token") "The console didn't accept this code. Scan the code it shows now."
        else message.ifEmpty { code }
        link = null
        updateStatus()
    }

    override fun onStats(line: String) {
        stats.text = line
    }

    private fun updateStatus() {
        // Between the lobby and a game (and back) the link drops by design: say what is happening, not "lost"
        val text = refusal ?: when {
            gameState == "none" && linkState != Link.State.CONNECTING -> "Waiting for a game on the console…"
            gameState == "starting" -> "A game is starting…"
            linkState == Link.State.CONNECTING -> "Connecting to ${target.label}…"
            linkState == Link.State.WAITING -> "Reconnecting to the console ($linkDetail)…"
            gameState == "suspended" -> "The game is paused on the console"
            !page.showsPage -> "Connected. Waiting for the companion's page…"
            else -> null
        }
        status.text = text ?: ""
        statusBox.visibility = if (text == null) View.GONE else View.VISIBLE
        // Leaving is offered wherever no live page shows (a paused game still shows its page)
        exits.visibility = if (text != null && gameState != "suspended") View.VISIBLE else View.GONE
    }

    private fun roundButton(glyph: String, label: String, onClick: () -> Unit): TextView {
        val d = resources.displayMetrics.density
        val size = (48 * d).toInt()
        return TextView(this).apply {
            text = glyph
            contentDescription = label
            textSize = 22f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x33FFFFFF) }
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(size, size).apply { val m = (8 * d).toInt(); setMargins(m, m, m, m) }
        }
    }

    /** The buttons centred in the bar: a column down a side bar, a row across a top bar */
    private fun placeControls(bar: RectF, side: Boolean) {
        controlsBar.set(bar)
        val o = if (side) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        // This runs inside the page's layout pass, where a request to re-measure is lost: ask again once the pass is over
        if (controls.orientation != o) { controls.orientation = o; controls.post { controls.requestLayout() } }
        centreControls()
    }

    private fun centreControls() {
        if (controls.width == 0) return
        controls.translationX = controlsBar.centerX() - controls.width / 2f
        controls.translationY = controlsBar.centerY() - controls.height / 2f
    }

    /** Landscape unless the Rotate button chose portrait; from the sensor either way, so a phone locked to portrait still turns */
    private fun orientationPref(): Int =
        if (getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_PORTRAIT, false)) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE

    private fun rotate() {
        val portrait = requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_PORTRAIT, portrait).apply()
        requestedOrientation = orientationPref()
    }

    private fun backToConnect(scan: Boolean = false, advanced: Boolean = false) {
        link?.stop()
        link = null
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(MainActivity.EXTRA_SCAN, scan)
                .putExtra(MainActivity.EXTRA_ADVANCED, advanced)
        )
        finish()
    }

    companion object {
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_STATS = "stats"
        private const val PREFS = "viewer"
        private const val KEY_PORTRAIT = "portrait"
    }
}
