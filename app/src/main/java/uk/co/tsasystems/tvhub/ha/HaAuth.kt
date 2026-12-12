package uk.co.tsasystems.tvhub.ha

import okhttp3.FormBody
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import uk.co.tsasystems.tvhub.core.Prefs
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Home Assistant sign-in (OAuth authorisation-code flow, IndieAuth client ids) used by phone pairing
 * and by the remote admin. The client id is the TV's own address, which HA accepts for local IPs.
 */
object HaAuth {

    data class Session(val accessToken: String, val refreshToken: String)
    data class User(val id: String, val name: String, val isAdmin: Boolean)

    fun authorizeUrl(haUrl: String, clientId: String, redirectUri: String, state: String): String {
        fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
        return "$haUrl/auth/authorize?response_type=code&client_id=${enc(clientId)}" +
            "&redirect_uri=${enc(redirectUri)}&state=${enc(state)}"
    }

    /** Swaps an authorisation code for a session. Blocking. */
    fun exchange(code: String, clientId: String, haUrl: String): Session {
        val req = Request.Builder()
            .url("$haUrl/auth/token")
            .post(
                FormBody.Builder()
                    .add("grant_type", "authorization_code")
                    .add("code", code)
                    .add("client_id", clientId)
                    .build()
            )
            .build()
        HaApi.signInClient.newCall(req).execute().use { r ->
            val body = r.body?.string() ?: ""
            require(r.isSuccessful) { "Home Assistant rejected the sign-in (${r.code}): $body" }
            val o = JSONObject(body)
            return Session(o.getString("access_token"), o.optString("refresh_token"))
        }
    }

    /** Ends a session created by [exchange]. Best effort. */
    fun revoke(refreshToken: String, haUrl: String) {
        if (refreshToken.isBlank()) return
        runCatching {
            HaApi.signInClient.newCall(
                Request.Builder()
                    .url("$haUrl/auth/revoke")
                    .post(FormBody.Builder().add("token", refreshToken).build())
                    .build()
            ).execute().close()
        }
    }

    fun currentUser(accessToken: String, haUrl: String): User {
        val r = ws(accessToken, JSONObject().put("type", "auth/current_user"), haUrl) as JSONObject
        return User(r.optString("id"), r.optString("name"), r.optBoolean("is_admin"))
    }

    fun createLongLivedToken(accessToken: String, name: String, haUrl: String): String {
        val r = ws(
            accessToken,
            JSONObject().put("type", "auth/long_lived_access_token").put("client_name", name).put("lifespan", 3650),
            haUrl,
        )
        return (r as? String)?.takeIf { it.isNotBlank() } ?: error("Home Assistant returned no token")
    }

    /**
     * Runs several WebSocket commands on one connection and returns their results in order
     * (null where a command has no result). Blocking, 20 s timeout. Throws on the first failure.
     */
    fun wsAll(commands: List<JSONObject>): List<Any?> {
        val (haUrl, accessToken) = synchronized(Prefs) { Prefs.haUrl to Prefs.haToken }
        require(accessToken.isNotBlank() && haUrl.isNotBlank()) { "Pair the TV first" }
        val latch = CountDownLatch(1)
        val results = arrayOfNulls<Any>(commands.size)
        var received = 0
        var failure: String? = null
        val socket = HaApi.signInClient.newWebSocket(
            Request.Builder().url(haUrl.replaceFirst("http", "ws") + "/api/websocket").build(),
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val m = JSONObject(text)
                    when (m.optString("type")) {
                        "auth_required" -> webSocket.send(JSONObject().put("type", "auth").put("access_token", accessToken).toString())
                        "auth_ok" -> commands.forEachIndexed { i, c -> webSocket.send(JSONObject(c.toString()).put("id", i + 1).toString()) }
                        "auth_invalid" -> { failure = "Home Assistant refused the TV's sign-in"; latch.countDown() }
                        "result" -> {
                            val i = m.optInt("id") - 1
                            if (!m.optBoolean("success")) {
                                failure = m.optJSONObject("error")?.optString("message") ?: "Request failed"
                                latch.countDown()
                            } else if (i in results.indices) {
                                results[i] = m.opt("result")?.takeIf { it != JSONObject.NULL }
                                if (++received == commands.size) latch.countDown()
                            }
                        }
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    failure = t.message ?: "Couldn't reach Home Assistant"
                    latch.countDown()
                }
            },
        )
        val finished = try {
            latch.await(20, TimeUnit.SECONDS)
        } finally {
            socket.cancel()
        }
        failure?.let { throw IllegalStateException(it) }
        if (!finished) throw IllegalStateException("Timed out talking to Home Assistant")
        return results.toList()
    }

    /** Runs one WebSocket command and returns its `result`. Blocking, 20 s timeout. */
    private fun ws(accessToken: String, command: JSONObject, haUrl: String): Any {
        val latch = CountDownLatch(1)
        var result: Any? = null
        var failure: String? = null
        val socket = HaApi.signInClient.newWebSocket(
            Request.Builder().url(haUrl.replaceFirst("http", "ws") + "/api/websocket").build(),
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val m = JSONObject(text)
                    when (m.optString("type")) {
                        "auth_required" -> webSocket.send(JSONObject().put("type", "auth").put("access_token", accessToken).toString())
                        "auth_ok" -> webSocket.send(JSONObject(command.toString()).put("id", 1).toString())
                        "auth_invalid" -> { failure = "Sign-in session was refused"; latch.countDown() }
                        "result" -> {
                            if (m.optBoolean("success")) result = m.opt("result")
                            else failure = m.optJSONObject("error")?.optString("message") ?: "Request failed"
                            latch.countDown()
                        }
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    failure = t.message ?: "Couldn't reach Home Assistant"
                    latch.countDown()
                }
            },
        )
        latch.await(20, TimeUnit.SECONDS)
        socket.close(1000, null)
        return result ?: throw IllegalStateException(failure ?: "Timed out talking to Home Assistant")
    }
}
