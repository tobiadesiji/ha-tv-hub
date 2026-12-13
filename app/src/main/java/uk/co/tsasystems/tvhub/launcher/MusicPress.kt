package uk.co.tsasystems.tvhub.launcher

/** A remote gesture belongs to the card that received the original key down. */
internal class MusicPress {
    enum class Action { PLAY, PICK }

    private var key: Int? = null
    private var started = 0L
    private var held = false

    fun down(code: Int, time: Long, repeat: Int, longPress: Boolean) {
        if (repeat == 0) {
            key = code
            started = time
            held = false
        }
        if (key == code && longPress) held = true
    }

    fun up(code: Int, time: Long, cancelled: Boolean, timeout: Int): Action? {
        if (key != code) return null
        cancel()
        if (cancelled) return null
        return if (held || time - started >= timeout) Action.PICK else Action.PLAY
    }

    fun cancel() {
        key = null
    }
}
