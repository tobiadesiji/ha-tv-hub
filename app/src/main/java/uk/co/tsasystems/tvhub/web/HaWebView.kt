package uk.co.tsasystems.tvhub.web

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import uk.co.tsasystems.tvhub.core.Prefs

/**
 * WebView set up for Home Assistant dashboards: signs in with the long-lived token by
 * writing `hassTokens` into the frontend's localStorage before the page loads.
 */
object HaWebView {

    private fun origin(url: String): String? {
        val u = Uri.parse(url)
        val scheme = u.scheme ?: return null
        val host = u.host ?: return null
        return if (u.port == -1) "$scheme://$host" else "$scheme://$host:${u.port}"
    }

    /** JS that stores the HA token for the frontend, only on the HA origin. */
    private fun tokenScript(): String? {
        if (!Prefs.haConfigured) return null
        val origin = origin(Prefs.haUrl) ?: return null
        val tokens = JSONObject()
            .put("hassUrl", Prefs.haUrl)
            .put("clientId", "$origin/")
            .put("expires", 4_102_444_800_000L)
            .put("refresh_token", "")
            .put("access_token", Prefs.haToken)
            .put("expires_in", 1800)
            .put("token_type", "Bearer")
        return """
            (function () {
              try {
                if (location.origin !== ${JSONObject.quote(origin)}) return;
                var wanted = ${JSONObject.quote(tokens.toString())};
                var cur = localStorage.getItem('hassTokens');
                var parsed = cur ? JSON.parse(cur) : null;
                if (!parsed || parsed.access_token !== ${JSONObject.quote(Prefs.haToken)}) {
                  localStorage.setItem('hassTokens', wanted);
                }
              } catch (e) {}
            })();
        """.trimIndent()
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun create(context: Context, onPageReady: ((String) -> Unit)? = null): WebView {
        val wv = WebView(context)
        wv.setBackgroundColor(Color.BLACK)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = false
        }
        wv.isFocusable = true
        wv.isFocusableInTouchMode = true

        val script = tokenScript()
        val docStart = script != null && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        if (docStart) {
            WebViewCompat.addDocumentStartJavaScript(wv, script!!, setOf("*"))
        }

        wv.webChromeClient = WebChromeClient()
        wv.webViewClient = object : WebViewClient() {
            private var retriedAuth = false

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = false

            override fun onPageFinished(view: WebView, url: String) {
                // Older WebViews without document-start scripts: if HA sent us to its login page,
                // store the token and go back to where we were heading.
                if (!docStart && script != null && url.contains("/auth/authorize") && !retriedAuth) {
                    retriedAuth = true
                    val redirect = Uri.parse(url).getQueryParameter("redirect_uri")
                    view.evaluateJavascript(script) {
                        view.loadUrl(redirect?.let { extractTarget(it) } ?: Prefs.haUrl)
                    }
                    return
                }
                onPageReady?.invoke(url)
            }
        }
        return wv
    }

    /** HA's redirect_uri wraps the page we wanted in `?auth_callback=1`; strip it back out. */
    private fun extractTarget(redirect: String): String =
        redirect.substringBefore("?auth_callback").substringBefore("&auth_callback")
}
