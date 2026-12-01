package app.booth.audio

/**
 * Tells, while a session records, whether the phone-audio track is really receiving sound. Pure: fed twice a second.
 *
 * Android gives a capturing app no way to ask "does this player forbid capture?". A player that does simply arrives
 * as exact zeros. What can be known: whether some app is playing media right now, and whether the capture holds any
 * sound. Media playing and exact zeros for [blockedAfterMs] means the player is not being captured.
 */
class CaptureWatch(private val blockedAfterMs: Long = 2500, private val receivingWithinMs: Long = 2000) {
    enum class State {
        /** Nothing is playing (or it has only just started). */
        WAITING,
        /** Sound is arriving in the capture. */
        RECEIVING,
        /** An app is playing media and the capture stays at exact zero: that player cannot be captured. */
        BLOCKED,
        /** Android ended the capture. */
        REVOKED,
    }

    var state = State.WAITING; private set
    private var playingSilentSince = -1L
    /** Total time spent in BLOCKED (ms), for the take's notes. */
    var blockedMs = 0L; private set
    private var lastAt = -1L
    /** True once: the moment BLOCKED is entered, so the caller can vibrate and warn exactly once per episode. */
    var justBlocked = false; private set

    /**
     * @param nowMs any steady clock
     * @param silentForMs how long the capture has held no sound (Long.MAX_VALUE: never any)
     * @param otherPlaying an app other than rec_booth is playing media
     */
    fun update(nowMs: Long, silentForMs: Long, otherPlaying: Boolean, revoked: Boolean): State {
        justBlocked = false
        if (state == State.BLOCKED && lastAt >= 0) blockedMs += nowMs - lastAt
        lastAt = nowMs
        if (revoked) { state = State.REVOKED; return state }
        if (state == State.REVOKED) return state
        if (silentForMs <= receivingWithinMs) {
            playingSilentSince = -1
            state = State.RECEIVING
            return state
        }
        if (!otherPlaying) { playingSilentSince = -1; state = State.WAITING; return state }
        if (playingSilentSince < 0) playingSilentSince = nowMs
        val was = state
        state = if (nowMs - playingSilentSince >= blockedAfterMs) State.BLOCKED else if (was == State.BLOCKED) State.BLOCKED else State.WAITING
        if (state == State.BLOCKED && was != State.BLOCKED) justBlocked = true
        return state
    }
}
