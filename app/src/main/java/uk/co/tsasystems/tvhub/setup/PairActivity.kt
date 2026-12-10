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
import kotlin.random.Random

/**
 * "Pair with your phone" screen: shows a QR code that opens [PairServer] on the phone.
 * Opens by itself when the TV has no Home Assistant token yet, or from Settings.
 */
class PairActivity : ComponentActivity() {

    companion object {
        private const val TAG = "PairActivity"
        private const val PORT = 8765

        fun open(context: Context) = CommandRouter.startActivity(context, Intent(context, PairActivity::class.java))
    }

    private var server: PairServer? = null
    private lateinit var qr: ImageView
    private lateinit var urlText: TextView
    private lateinit var status: TextView

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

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
        column.addView(line("2.  Sign in to Home Assistant on your phone", 19f, 225, top = 10))
        column.addView(line("3.  Enter the MQTT login on the same page", 19f, 225, top = 10))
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
        server?.stop()
        server = null
        super.onStop()
    }

    private fun startServer() {
        val ip = localIp()
        if (ip == null) {
            PairingState.status.value = "The TV isn't on a network - check Wi-Fi or Ethernet"
            return
        }
        val code = (100000 + Random.nextInt(900000)).toString()
        PairingState.done.value = false
        PairingState.status.value = "Waiting for your phone…"

        for (port in PORT..PORT + 5) {
            try {
                val base = "http://$ip:$port"
                val s = PairServer(port, base, code)
                s.start(10_000, false)
                server = s
                val url = "$base/?code=$code"
                urlText.text = "Or open  $url"
                qr.setImageBitmap(qrBitmap(url, dp(292)))
                return
            } catch (e: Exception) {
                Log.w(TAG, "Port $port unavailable: ${e.message}")
            }
        }
        PairingState.status.value = "Couldn't start the pairing server"
    }

    private fun localIp(): String? {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return null
        val lp = cm.getLinkProperties(cm.activeNetwork) ?: return null
        return lp.linkAddresses
            .map { it.address }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
    }

    private fun qrBitmap(text: String, size: Int): Bitmap {
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 0))
        val pixels = IntArray(size * size)
        for (y in 0 until size) for (x in 0 until size) {
            pixels[y * size + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
        }
        return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
    }
}
