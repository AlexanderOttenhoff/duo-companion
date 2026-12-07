package net.ottenhoff.duocompanion

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import androidx.activity.ComponentActivity
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

/** Connect screen: scan the console's QR code; a typed address under Advanced. */
class MainActivity : ComponentActivity() {

    private val prefs by lazy { getSharedPreferences("viewer", Context.MODE_PRIVATE) }
    private lateinit var message: TextView
    private lateinit var reconnect: Button
    private lateinit var stats: CheckBox

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        message = findViewById(R.id.message)
        reconnect = findViewById(R.id.reconnect)
        stats = findViewById(R.id.stats)

        stats.isChecked = prefs.getBoolean("stats", false)
        stats.setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("stats", on).apply() }

        findViewById<Button>(R.id.scan).setOnClickListener { scan() }
        reconnect.setOnClickListener { ConsoleAddress.load(prefs)?.let { open(it) } }

        findViewById<TextView>(R.id.advancedToggle).setOnClickListener {
            showAdvanced(findViewById<View>(R.id.advanced).visibility != View.VISIBLE)
        }
        val address = findViewById<EditText>(R.id.address)
        val token = findViewById<EditText>(R.id.token)
        address.setText(prefs.getString("typed_address", ""))
        token.setText(prefs.getString("typed_token", ""))
        findViewById<Button>(R.id.connect).setOnClickListener {
            val t = ConsoleAddress.fromTyped(address.text.toString(), token.text.toString())
            if (t == null) {
                message.text = "That isn't an address (examples: 192.168.1.20, 192.168.1.20:8765)."
                return@setOnClickListener
            }
            prefs.edit().putString("typed_address", address.text.toString().trim())
                .putString("typed_token", token.text.toString().trim()).apply()
            open(t)
        }
    }

    override fun onPostCreate(savedInstanceState: Bundle?) {
        super.onPostCreate(savedInstanceState)
        if (savedInstanceState == null) handleExtras(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleExtras(intent)
    }

    /** From the viewer's "Scan a new code" / "Advanced" buttons */
    private fun handleExtras(i: Intent) {
        if (i.getBooleanExtra(EXTRA_ADVANCED, false)) showAdvanced(true)
        if (i.getBooleanExtra(EXTRA_SCAN, false)) scan()
        i.removeExtra(EXTRA_SCAN)
        i.removeExtra(EXTRA_ADVANCED)
    }

    private fun showAdvanced(show: Boolean) {
        findViewById<View>(R.id.advanced).visibility = if (show) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.advancedToggle).text = if (show) "Advanced ▾" else "Advanced ▸"
    }

    override fun onResume() {
        super.onResume()
        val last = ConsoleAddress.load(prefs)
        reconnect.visibility = if (last != null) View.VISIBLE else View.GONE
        if (last != null) reconnect.text = "Reconnect to ${last.label}"
    }

    private fun scan() {
        message.text = ""
        val options = GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .enableAutoZoom()
            .build()
        GmsBarcodeScanning.getClient(this, options).startScan()
            .addOnSuccessListener { code ->
                val t = ConsoleAddress.fromQr(code.rawValue ?: "")
                if (t == null) message.text = "That isn't a console's companion code."
                else open(t)
            }
            .addOnFailureListener { e -> message.text = "Couldn't scan: ${e.message ?: e.javaClass.simpleName}" }
    }

    private fun open(t: ConsoleAddress) {
        message.text = ""
        t.save(prefs)
        startActivity(
            Intent(this, ViewerActivity::class.java)
                .putExtra(ViewerActivity.EXTRA_HOST, t.host)
                .putExtra(ViewerActivity.EXTRA_PORT, t.port)
                .putExtra(ViewerActivity.EXTRA_TOKEN, t.token)
                .putExtra(ViewerActivity.EXTRA_STATS, stats.isChecked)
        )
    }

    companion object {
        const val EXTRA_SCAN = "scan"
        const val EXTRA_ADVANCED = "advanced"
    }
}
