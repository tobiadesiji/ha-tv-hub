package uk.co.tsasystems.tvhub.ha

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

/** Always decide on the parsed destination that OkHttp will actually use. */
object HaOrigin {
    private fun clean(url: HttpUrl) = url.username.isEmpty() && url.password.isEmpty()

    fun server(input: String): String {
        val url = input.trim().toHttpUrlOrNull()
        require(url != null && clean(url) && url.query == null && url.fragment == null) {
            "Enter the Home Assistant address without credentials, query or fragment."
        }
        return url.toString().trimEnd('/')
    }

    fun resource(target: String, base: String, token: String): Request.Builder {
        val root = base.toHttpUrlOrNull()
        val url = (if (target.startsWith("/")) base.trimEnd('/') + target else target).toHttpUrl()
        require(clean(url)) { "Embedded credentials are not supported" }
        return Request.Builder().url(url).apply {
            if (root != null && clean(root) && token.isNotBlank() &&
                root.scheme == url.scheme && root.host == url.host && root.port == url.port
            ) header("Authorization", "Bearer $token")
        }
    }
}
