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

    fun clearSignIn(server: String) {
        val previous = origin(server) ?: return
        android.webkit.WebStorage.getInstance().deleteOrigin(previous)
    }

    /** JS that stores the HA token for the frontend, only on the HA origin. */
    private fun tokenScript(server: String, token: String, origin: String?): String? {
        if (origin == null || token.isBlank()) return null
        val tokens = JSONObject()
            .put("hassUrl", server)
            .put("clientId", "$origin/")
            .put("expires", 4_102_444_800_000L)
            .put("refresh_token", "")
            .put("access_token", token)
            .put("expires_in", 1800)
            .put("token_type", "Bearer")
        return """
            (function () {
              try {
                if (location.origin !== ${JSONObject.quote(origin)}) return;
                var wanted = ${JSONObject.quote(tokens.toString())};
                var cur = localStorage.getItem('hassTokens');
                var parsed = cur ? JSON.parse(cur) : null;
                if (!parsed || parsed.access_token !== ${JSONObject.quote(token)}) {
                  localStorage.setItem('hassTokens', wanted);
                }
              } catch (e) {}
            })();
        """.trimIndent()
    }

    /**
     * Hides Home Assistant's top bar and sidebar so a dashboard fills the TV (like kiosk mode).
     * The frontend keeps these in shadow DOM and re-renders them, so styles are re-applied as it changes.
     */
    private fun kioskScript(): String? {
        if (!Prefs.dashboardKiosk) return null
        val origin = origin(Prefs.haUrl) ?: return null
        return """
            (function () {
              if (location.origin !== ${JSONObject.quote(origin)} || window.__tvhubKiosk) return;
              window.__tvhubKiosk = true;
              function style(root, id, css) {
                if (!root || root.getElementById && root.getElementById(id)) return;
                var s = document.createElement('style'); s.id = id; s.textContent = css; root.appendChild(s);
              }
              function q(root, sel) { return root && root.querySelector ? root.querySelector(sel) : null; }
              function apply() {
                try {
                  var ha = document.querySelector('home-assistant');
                  var main = q(ha && ha.shadowRoot, 'home-assistant-main');
                  var mr = main && main.shadowRoot;
                  style(mr, 'tvhub-k1',
                    ':host,ha-drawer{--ha-sidebar-width:0px!important;--mdc-drawer-width:0px!important;--ha-top-app-bar-width:100%!important}' +
                    'ha-sidebar{display:none!important}');
                  var drawer = q(mr, 'ha-drawer');
                  style(drawer && drawer.shadowRoot, 'tvhub-k2',
                    '.sidebar-shell,.mdc-drawer,.mdc-drawer-scrim,wa-drawer{display:none!important}' +
                    '.app-content,.mdc-drawer-app-content{margin-inline-start:0!important;padding-inline-start:0!important;width:100%!important}');
                  if (drawer && drawer.open) drawer.open = false;
                  var panel = q(q(mr, 'partial-panel-resolver'), 'ha-panel-lovelace') || q(mr, 'ha-panel-lovelace');
                  var root = q(panel && panel.shadowRoot, 'hui-root');
                  var rr = root && root.shadowRoot;
                  style(rr, 'tvhub-k3',
                    '.header,.toolbar,app-header{display:none!important} :host{--header-height:0px!important}' +
                    ' #view,hui-view-container{padding-top:0!important;margin-top:0!important;min-height:100vh!important}');
                  if (root) root.style.setProperty('--header-height', '0px');
                } catch (e) {}
              }
              // Custom elements can upgrade after the page has loaded.
              apply();
              if (window.customElements) {
                ['home-assistant-main','ha-drawer','hui-root'].forEach(function(tag) {
                  customElements.whenDefined(tag).then(function(){ requestAnimationFrame(apply); });
                });
              }
              setInterval(apply, 800);
            })();
        """.trimIndent()
    }

    /**
     * Dashboard zoom: Home Assistant picks its number of columns from the page width, which on a
     * 1080p TV is only about 960 CSS pixels (2 columns). Below 100%, the page is told it is wider
     * (75% gives about 1280) and the TV scales it down to fit, so more columns appear.
     */
    private fun zoomScript(context: Context): String? {
        val zoom = Prefs.dashboardZoom
        if (zoom == 100) return null
        val dm = context.resources.displayMetrics
        val width = (maxOf(dm.widthPixels, dm.heightPixels) / dm.density * 100f / zoom).toInt()
        return """
            (function(){
              var c = 'width=$width';
              function fix(){
                try {
                  var m = document.querySelector('meta[name=viewport]');
                  if (!m) { m = document.createElement('meta'); m.name = 'viewport'; (document.head || document.documentElement).appendChild(m); }
                  if (m.getAttribute('content') !== c) m.setAttribute('content', c);
                } catch (e) {}
              }
              fix();
              document.addEventListener('DOMContentLoaded', fix);
              window.addEventListener('load', function(){ fix(); setTimeout(fix, 1000); });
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

        val (server, token) = synchronized(Prefs) { Prefs.haUrl to Prefs.haToken }
        val trustedOrigin = origin(server)
        val script = tokenScript(server, token, trustedOrigin)
        val docStart = script != null && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        if (docStart) {
            WebViewCompat.addDocumentStartJavaScript(wv, script!!, setOf(trustedOrigin!!))
        }

        val kiosk = kioskScript()
        if (kiosk != null && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(wv, "document.addEventListener('DOMContentLoaded', function(){ $kiosk });", setOf(trustedOrigin!!))
        }

        val zoom = zoomScript(context)
        if (zoom != null && trustedOrigin != null && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(wv, zoom, setOf(trustedOrigin))
        }

        wv.webChromeClient = WebChromeClient()
        wv.webViewClient = object : WebViewClient() {
            private var retriedAuth = false

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = false

            // Home Assistant changes pages without reloading; this catches those too.
            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                uk.co.tsasystems.tvhub.esphome.EspHomeServer.current?.pushStates()
            }

            override fun onPageFinished(view: WebView, url: String) {
                // Older WebViews without document-start scripts: if HA sent us to its login page,
                // store the token and go back to where we were heading.
                if (!docStart && script != null && origin(url) == trustedOrigin && url.contains("/auth/authorize") && !retriedAuth) {
                    retriedAuth = true
                    val redirect = Uri.parse(url).getQueryParameter("redirect_uri")
                    view.evaluateJavascript(script) {
                        view.loadUrl(redirect?.takeIf { origin(it) == trustedOrigin }?.let { extractTarget(it) } ?: server)
                    }
                    return
                }
                if (kiosk != null) view.evaluateJavascript(kiosk, null)
                if (zoom != null && origin(url) == trustedOrigin) view.evaluateJavascript(zoom, null)
                onPageReady?.invoke(url)
            }
        }
        return wv
    }

    /** HA's redirect_uri wraps the page we wanted in `?auth_callback=1`; strip it back out. */
    private fun extractTarget(redirect: String): String =
        redirect.substringBefore("?auth_callback").substringBefore("&auth_callback")
}
