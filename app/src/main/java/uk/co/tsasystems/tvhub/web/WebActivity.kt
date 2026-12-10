package uk.co.tsasystems.tvhub.web

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import android.webkit.WebView
import uk.co.tsasystems.tvhub.commands.CommandRouter
import java.lang.ref.WeakReference

/** Full-screen web page or HA dashboard. Back goes back in history, then closes. */
class WebActivity : Activity() {

    companion object {
        private const val EXTRA_URL = "url"
        private var current: WeakReference<WebActivity>? = null

        fun open(context: Context, url: String) {
            if (url.isBlank()) return
            val intent = Intent(context, WebActivity::class.java).putExtra(EXTRA_URL, url)
            CommandRouter.startActivity(context, intent)
        }

        fun reloadCurrent() {
            current?.get()?.webView?.reload()
        }
    }

    private lateinit var webView: WebView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        webView = HaWebView.create(this)
        setContentView(webView)
        current = WeakReference(this)
        load(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        load(intent)
    }

    private fun load(intent: Intent?) {
        intent?.getStringExtra(EXTRA_URL)?.let { webView.loadUrl(it) }
        webView.requestFocus()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && webView.canGoBack()) {
            webView.goBack()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        if (current?.get() === this) current = null
        webView.destroy()
        super.onDestroy()
    }
}
