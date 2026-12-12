package uk.co.tsasystems.tvhub.setup

import java.util.UUID

/** A phone login can only use the exact address approved on the TV, once. */
class PairAttempt(private val clock: () -> Long = System::currentTimeMillis) {
    data class Login(val server: String, val state: String, val started: Long)
    private var pending: Login? = null
    private var approved = false
    private var exchanged = false
    private var closed = false

    @Synchronized fun begin(server: String): Login {
        check(!closed)
        approved = false
        exchanged = false
        return Login(server, UUID.randomUUID().toString(), clock()).also { pending = it }
    }

    private fun valid(login: Login) = pending == login && clock() - login.started in 0L..600_000L

    @Synchronized fun answer(login: Login, allow: Boolean) {
        if (!valid(login)) return
        approved = allow
        if (!allow) pending = null
    }

    @Synchronized fun poll(state: String): Login? {
        val login = requireNotNull(pending) { "Pairing cancelled" }
        require(valid(login) && state == login.state && !exchanged) { "Scan the QR code again" }
        return login.takeIf { approved }
    }

    @Synchronized fun claim(state: String): Login {
        val login = requireNotNull(poll(state)) { "Confirm on the TV first" }
        exchanged = true
        return login
    }

    @Synchronized fun finish(login: Login, save: () -> Unit) {
        require(valid(login) && exchanged && approved) { "Pairing expired" }
        pending = null
        save()
    }

    @Synchronized fun close() { closed = true; pending = null }
}
