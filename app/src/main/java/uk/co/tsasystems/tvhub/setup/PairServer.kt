package uk.co.tsasystems.tvhub.setup

import android.util.Log
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.FormBody
import okhttp3.Request
import okhttp3.Response as OkResponse
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import uk.co.tsasystems.tvhub.core.DeviceState
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.ha.HaApi
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** What the pairing screen on the TV shows. */
object PairingState {
    val status = MutableStateFlow("Waiting for your phone…")
    val done = MutableStateFlow(false)
}

/**
 * Tiny web server that runs only while the pairing screen is open. The phone opens it from the QR code,
 * signs in to Home Assistant (HA's own login page, so MFA and password managers work), and HA sends
 * the phone back here with an authorisation code. The TV swaps the code for a session, creates its
 * own long-lived token, then closes the session. The phone page also takes the MQTT login.
 *
 * Every request must carry the one-time [code] shown in the QR code.
 */
class PairServer(port: Int, private val selfBase: String, private val code: String) : NanoHTTPD(port) {

    companion object {
        private const val TAG = "PairServer"
    }

    private val clientId get() = "$selfBase/"
    private val redirectUri get() = "$selfBase/callback"

    override fun serve(session: IHTTPSession): Response = try {
        route(session)
    } catch (e: Exception) {
        Log.w(TAG, "Request failed", e)
        page("Something went wrong", "<p>${esc(e.message ?: e.javaClass.simpleName)}</p><p><a href=\"/?code=$code\">Start again</a></p>")
    }

    private fun route(s: IHTTPSession): Response {
        if (s.method == Method.POST) s.parseBody(HashMap())
        val p = s.parameters.mapValues { it.value.firstOrNull() ?: "" }
        // HA sends the phone back to /callback with its own sign-in code in `code` and ours in `state`.
        val given = if (s.uri == "/callback") p["state"] else p["code"]
        if (given != code) {
            return NanoHTTPD.newFixedLengthResponse(Response.Status.FORBIDDEN, "text/plain", "Scan the QR code on the TV again.")
        }
        return when (s.uri) {
            "/" -> home()
            "/start" -> start(p)
            "/callback" -> callback(p)
            "/mqtt" -> mqtt(p)
            "/esphome" -> esphome()
            else -> NanoHTTPD.newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found")
        }
    }

    // ------------------------------------------------------------------ pages

    private fun home(): Response {
        PairingState.status.value = "Phone connected - sign in to Home Assistant on your phone"
        val signedIn = Prefs.haToken.isNotBlank()
        return page(
            "Connect ${esc(Prefs.deviceName)}",
            """
            <p>Sign in to Home Assistant on this phone. The TV then creates its own access token,
               which you can revoke later from your HA profile (Security &rarr; Long-lived access tokens).</p>
            <form method="get" action="/start">
              <input type="hidden" name="code" value="$code">
              <label>Home Assistant address (as the TV reaches it)</label>
              <input name="ha_url" value="${esc(Prefs.haUrl.ifBlank { "http://homeassistant.local:8123" })}" inputmode="url" autocapitalize="off">
              <button type="submit">Sign in with Home Assistant</button>
            </form>
            ${if (signedIn) "<p class=\"muted\">This TV already has a token. <a href=\"/callback?state=$code&amp;skip=1\">Skip to the integration choice</a></p>" else ""}
            """.trimIndent(),
        )
    }

    private fun start(p: Map<String, String>): Response {
        val url = (p["ha_url"] ?: "").trim().trimEnd('/')
        require(url.startsWith("http://") || url.startsWith("https://")) { "The address must start with http:// or https://" }
        Prefs.haUrl = url
        val authorize = "$url/auth/authorize?response_type=code" +
            "&client_id=${enc(clientId)}&redirect_uri=${enc(redirectUri)}&state=${enc(code)}"
        PairingState.status.value = "Signing in on your phone…"
        // A plain page that sends the browser on with a GET. (A 307 redirect after a form POST makes the
        // browser POST to HA's sign-in page, which answers 405.)
        val href = esc(authorize)
        return page(
            "Opening Home Assistant…",
            "<meta http-equiv=\"refresh\" content=\"0;url=$href\">" +
                "<script>location.replace(${JSONObject.quote(authorize)})</script>" +
                "<p><a href=\"$href\">Continue to the Home Assistant sign-in</a></p>",
        )
    }

    private fun callback(p: Map<String, String>): Response {
        if (p["skip"] != "1") {
            val authCode = p["code"] ?: ""
            require(authCode.isNotBlank()) { "Home Assistant didn't send a sign-in code. Try again." }
            PairingState.status.value = "Creating this TV's access token…"
            val token = createToken(authCode)
            Prefs.haToken = token
            PairingState.status.value = "Signed in to Home Assistant ✓  Finish on your phone"
        }
        if (p["skip"] != "1" || p["mqtt"] != "1") {
            return page(
                "Signed in ✓",
                """
                <p>Last step: how should the TV appear in Home Assistant?</p>
                <form method="post" action="/esphome">
                  <input type="hidden" name="code" value="$code">
                  <button type="submit">Use the ESPHome integration (recommended)</button>
                </form>
                <p class="muted">No broker or login needed. Home Assistant finds the TV by itself:
                   accept it under Settings &rarr; Devices &amp; services &rarr; Discovered.</p>
                <p><a href="/callback?state=$code&amp;skip=1&amp;mqtt=1">Use MQTT instead</a></p>
                """.trimIndent(),
            )
        }
        return page(
            "MQTT login",
            """
            <p>The MQTT login the TV uses to appear in Home Assistant
               (any Home Assistant user works with the Mosquitto broker app).
            <form method="post" action="/mqtt">
              <input type="hidden" name="code" value="$code">
              <label>MQTT broker host (blank = same as Home Assistant)</label>
              <input name="mqtt_host" value="${esc(Prefs.getRaw(Prefs.MQTT_HOST))}" autocapitalize="off">
              <label>Port</label>
              <input name="mqtt_port" value="${Prefs.mqttPort}" inputmode="numeric">
              <label>Username</label>
              <input name="mqtt_user" value="${esc(Prefs.mqttUser)}" autocapitalize="off" autocomplete="username">
              <label>Password</label>
              <input name="mqtt_pass" type="password" autocomplete="current-password">
              <button type="submit">Connect</button>
            </form>
            """.trimIndent(),
        )
    }

    private fun esphome(): Response {
        Prefs.integration = "esphome"
        PairingState.status.value = "All set ✓  Add the TV in Home Assistant: Devices & services → Discovered"
        PairingState.done.value = true
        return page(
            "All set ✓",
            "<p>In Home Assistant open <b>Settings &rarr; Devices &amp; services</b>. Under <b>Discovered</b> you'll see " +
                "<b>${esc(Prefs.deviceName.removeSuffix(" TV Hub"))}</b> (ESPHome). Choose <b>Add</b>.</p>" +
                "<p class=\"muted\">You can close this page.</p>",
        )
    }

    private fun mqtt(p: Map<String, String>): Response {
        if (Prefs.integration == "esphome") Prefs.integration = "mqtt"
        Prefs.setRaw(Prefs.MQTT_HOST, p["mqtt_host"] ?: "")
        Prefs.setRaw(Prefs.MQTT_PORT, (p["mqtt_port"] ?: "").ifBlank { "1883" })
        Prefs.setRaw(Prefs.MQTT_USER, p["mqtt_user"] ?: "")
        (p["mqtt_pass"] ?: "").takeIf { it.isNotEmpty() }?.let { Prefs.setRaw(Prefs.MQTT_PASS, it) }
        PairingState.status.value = "Connecting to MQTT…"

        // The bridge restarts when these settings change; give it a moment to connect.
        val deadline = System.currentTimeMillis() + 12_000
        while (System.currentTimeMillis() < deadline && !DeviceState.mqttConnected.value) Thread.sleep(500)

        return if (DeviceState.mqttConnected.value) {
            PairingState.status.value = "All set ✓"
            PairingState.done.value = true
            page("All set ✓", "<p>${esc(Prefs.deviceName)} is connected to Home Assistant. You can close this page.</p>")
        } else {
            PairingState.status.value = "MQTT didn't connect - check the login on your phone"
            page(
                "MQTT didn't connect",
                "<p>Home Assistant sign-in worked, but the MQTT broker refused the login or couldn't be reached.</p>" +
                    "<p><a href=\"/callback?state=$code&amp;skip=1&amp;mqtt=1\">Try the MQTT login again</a></p>",
            )
        }
    }

    // ------------------------------------------------------------------ HA auth

    /** Swaps the sign-in code for a session, creates a long-lived token, then ends the session. */
    private fun createToken(authCode: String): String {
        val tokenResp = HaApi.http.newCall(
            Request.Builder()
                .url("${Prefs.haUrl}/auth/token")
                .post(
                    FormBody.Builder()
                        .add("grant_type", "authorization_code")
                        .add("code", authCode)
                        .add("client_id", clientId)
                        .build()
                )
                .build()
        ).execute().use { r ->
            val body = r.body?.string() ?: ""
            require(r.isSuccessful) { "Home Assistant rejected the sign-in (${r.code}): $body" }
            JSONObject(body)
        }
        val access = tokenResp.getString("access_token")
        val refresh = tokenResp.optString("refresh_token")

        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.UK).format(Date())
        val longLived = longLivedToken(access, "HA TV Hub · ${Prefs.deviceName} · $stamp")

        // The long-lived token is all the TV needs; end the short sign-in session.
        if (refresh.isNotBlank()) runCatching {
            HaApi.http.newCall(
                Request.Builder()
                    .url("${Prefs.haUrl}/auth/revoke")
                    .post(FormBody.Builder().add("token", refresh).build())
                    .build()
            ).execute().close()
        }
        return longLived
    }

    private fun longLivedToken(accessToken: String, name: String): String {
        val latch = CountDownLatch(1)
        var result: String? = null
        var error: String? = null
        val ws = HaApi.http.newWebSocket(
            Request.Builder().url(Prefs.haUrl.replaceFirst("http", "ws") + "/api/websocket").build(),
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val m = JSONObject(text)
                    when (m.optString("type")) {
                        "auth_required" -> webSocket.send(JSONObject().put("type", "auth").put("access_token", accessToken).toString())
                        "auth_ok" -> webSocket.send(
                            JSONObject()
                                .put("id", 1)
                                .put("type", "auth/long_lived_access_token")
                                .put("client_name", name)
                                .put("lifespan", 3650)
                                .toString()
                        )
                        "auth_invalid" -> { error = "Sign-in session was refused"; latch.countDown() }
                        "result" -> {
                            if (m.optBoolean("success")) result = m.optString("result")
                            else error = m.optJSONObject("error")?.optString("message") ?: "Token creation failed"
                            latch.countDown()
                        }
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: OkResponse?) {
                    error = t.message ?: "Couldn't reach Home Assistant"
                    latch.countDown()
                }
            },
        )
        latch.await(20, TimeUnit.SECONDS)
        ws.close(1000, null)
        return result?.takeIf { it.isNotBlank() } ?: throw IllegalStateException(error ?: "Timed out creating the token")
    }

    // ------------------------------------------------------------------ helpers

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun page(title: String, body: String): Response = NanoHTTPD.newFixedLengthResponse(
        Response.Status.OK,
        "text/html; charset=utf-8",
        """
        <!doctype html><html><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <title>HA TV Hub</title>
        <style>
          body{font-family:-apple-system,system-ui,Segoe UI,Roboto,sans-serif;background:#0b1424;color:#fff;margin:0;padding:24px;}
          main{max-width:460px;margin:0 auto}
          h1{font-size:24px;margin:8px 0 12px} p{line-height:1.45;color:#d6deea}
          label{display:block;margin:16px 0 6px;font-size:14px;color:#a9b6c9}
          input{width:100%;box-sizing:border-box;padding:12px;border-radius:10px;border:1px solid #2a3a55;background:#121d31;color:#fff;font-size:16px}
          button{margin-top:22px;width:100%;padding:14px;border:0;border-radius:12px;background:#5ac8fa;color:#08111f;font-size:17px;font-weight:600}
          a{color:#5ac8fa} .muted{color:#8796ad;font-size:14px}
          .brand{color:#5ac8fa;font-weight:600;letter-spacing:.02em}
        </style></head>
        <body><main><div class="brand">HA TV Hub</div><h1>$title</h1>$body</main></body></html>
        """.trimIndent(),
    )
}
