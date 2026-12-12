package uk.co.tsasystems.tvhub.setup

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import uk.co.tsasystems.tvhub.commands.CommandRouter
import uk.co.tsasystems.tvhub.core.Prefs
import java.net.Inet4Address
import java.util.UUID

/**
 * "Pair with your phone" screen: shows a QR code that opens [PairServer] on the phone.
 * Opens by itself when the TV has no Home Assistant token yet, or from Settings.
 */
class PairActivity : ComponentActivity() {

    companion object {
        private const val TAG = "PairActivity"
        private const val PORT = 8765

        fun open(context: Context) {
            val intent = Intent(context, PairActivity::class.java)
            if (context is android.app.Activity) context.startActivity(intent)
            else CommandRouter.startActivity(context, intent)
        }
    }

    private var server: PairServer? = null
    private var discovery: HaDiscovery? = null
    private var retryJob: kotlinx.coroutines.Job? = null
    private var confirmJob: kotlinx.coroutines.Job? = null
    private var dialog: android.app.AlertDialog? = null
    private lateinit var qr: ImageView
    private lateinit var urlText: TextView
    private lateinit var status: TextView

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        PairingState.done.value = false
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(64), dp(48), dp(64), dp(48))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(11, 20, 36), Color.rgb(6, 10, 18)),
            )
        }

        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun line(t: String, sp: Float, alpha: Int = 255, bold: Boolean = false, top: Int = 0) = TextView(this).apply {
            text = t
            setTextColor(Color.argb(alpha, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(top), 0, 0)
        }
        column.addView(line("HA TV Hub", 16f, 180, bold = true).apply { setTextColor(Color.rgb(90, 200, 250)) })
        column.addView(line("Connect ${Prefs.deviceName.removeSuffix(" TV Hub")} to Home Assistant", 30f, bold = true, top = 6))
        column.addView(line("1.  Scan the code with your phone (same Wi-Fi as the TV)", 19f, 225, top = 26))
        column.addView(line("2.  Confirm the server on this TV, then sign in on your phone", 19f, 225, top = 10))
        column.addView(line("3.  Finish on your phone. TV remote control is optional.", 19f, 225, top = 10))
        urlText = line("", 16f, 150, top = 26)
        column.addView(urlText)
        status = line(PairingState.status.value, 20f, 255, bold = true, top = 26).apply {
            setTextColor(Color.rgb(90, 200, 250))
        }
        column.addView(status)
        column.addView(line("Back to close", 14f, 110, top = 26))

        qr = ImageView(this).apply {
            setBackgroundColor(Color.WHITE)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }

        root.addView(column, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(qr, LinearLayout.LayoutParams(dp(320), dp(320)).apply { marginStart = dp(48) })
        setContentView(root)

        lifecycleScope.launch {
            PairingState.status.collect { status.text = it }
        }
        lifecycleScope.launch {
            PairingState.done.collect { done ->
                if (done) {
                    delay(3000)
                    finish()
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        startServer()
    }

    override fun onStop() {
        retryJob?.cancel()
        confirmJob?.cancel()
        dialog?.dismiss()
        dialog = null
        discovery?.stop()
        discovery = null
        server?.attempt?.close()
        server?.stop()
        server = null
        super.onStop()
    }

    private fun startServer() {
        qr.setImageDrawable(null)
        urlText.text = ""
        val ip = localIp()
        if (ip == null) {
            PairingState.status.value = "The TV isn't on a network - check Wi-Fi or Ethernet"
            retryJob = lifecycleScope.launch {
                delay(3000)
                startServer()
            }
            return
        }
        val code = UUID.randomUUID().toString()
        val nearby = HaDiscovery(applicationContext)
        discovery = nearby
        nearby.start()
        PairingState.done.value = false
        PairingState.status.value = "Waiting for your phone…"

        for (port in PORT..PORT + 5) {
            try {
                val base = "http://$ip:$port"
                val s = PairServer(port, base, code, nearby::addresses)
                s.start(10_000, false)
                server = s
                confirmJob = lifecycleScope.launch {
                    s.confirmation.collect { login ->
                        dialog?.dismiss()
                        if (login == null) return@collect
                        dialog = android.app.AlertDialog.Builder(this@PairActivity)
                            .setTitle("Connect to Home Assistant?")
                            .setMessage("Check that this is your server before signing in.\n\n" + login.server)
                            .setPositiveButton("Connect") { _, _ -> s.attempt.answer(login, true) }
                            .setNegativeButton("Cancel") { _, _ -> s.attempt.answer(login, false) }
                            .setOnCancelListener { s.attempt.answer(login, false) }
                            .show()
                    }
                }
                val url = "$base/?code=$code"
                urlText.text = "Code valid for 10 minutes · $ip"
                qr.setImageBitmap(qrBitmap(url, dp(292)))
                return
            } catch (e: Exception) {
                Log.w(TAG, "Port $port unavailable: ${e.message}")
            }
        }
        PairingState.status.value = "Couldn't start the pairing server"
    }

    private fun localIp(): String? = uk.co.tsasystems.tvhub.core.Net.localIp(this)

    private fun qrBitmap(text: String, size: Int): Bitmap {
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 0))
        val pixels = IntArray(size * size)
        for (y in 0 until size) for (x in 0 until size) {
            pixels[y * size + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
        }
        return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
    }
}
