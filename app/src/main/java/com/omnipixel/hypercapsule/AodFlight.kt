package com.omnipixel.hypercapsule

import android.os.SystemClock

/**
 * Locking with music in the island (owner, 2026-12-02): instead of the island shrinking into the
 * camera and the always-on player's art rising out of the bottom bar, the island itself travels
 * down into the AOD player's art circle (OPPO style only).
 *
 * The island window sits above the lock screen, so the whole flight is drawn there (OppoIsland
 * flyToAod): the pill (or the expanded media card) moves to the centre while it closes around its
 * album art, the art grows into a circle where the AOD player's glow will be, and when that glow
 * comes in (LockPlayer's glow gate) the art dissolves into it. The lock side opens the AOD player
 * with its own cover hidden and fades the title / artist in around the circle.
 *
 * Hand-off: when the island is hidden by the screen going off (keyguard / dozing / screen off), the
 * controller offers the activity it was showing ([offer]); the lock side ([accept]) says whether the
 * AOD player will take it. The accepted [plan] is read by the island's hide (flight instead of the
 * tuck) and by LockPlayer.sleep (open in island mode instead of lifting out of the bar).
 * Main thread only.
 */
object AodFlight {
    class Plan(val id: String, val at: Long)

    /** Lock side: will the AOD player take this activity (music, lock screen + player on, AOD on)? */
    @Volatile var accept: ((LiveActivity) -> Boolean)? = null
    /** Lock side: why the last [accept] said no (for the log). */
    @Volatile var whyNot: (() -> String)? = null
    /** Why the last offer was declined (for the log). */
    @Volatile var declinedWhy = ""; private set
    /** Lock side: the AOD art circle on screen right now: centre x, centre y, diameter (px). */
    @Volatile var target: (() -> FloatArray?)? = null
    /** Lock side: the AOD glow's level (0..1): the art dissolves into it as it comes in. */
    @Volatile var glow: (() -> Float)? = null
    /** Lock side: the AOD player is open for the flight's activity (else the art doesn't wait for a glow). */
    @Volatile var playerOpen: (() -> Boolean)? = null
    /**
     * Lock side: when the panel's switch into its low-power doze mode is still to come and the glow waits for it
     * (uptime ms, 0 = none). Locking from home / an app that is stock's ~4 s: the art must be gone before it
     * (a picture on screen through that switch steps, qa3), and the glow only comes in after it.
     */
    @Volatile var panelSwitchAt: (() -> Long)? = null

    @Volatile var plan: Plan? = null; private set
    /** The island is drawing a flight (the AOD panel switch counts it as motion). */
    @Volatile var flying = false
    /** The screen woke (or the lock side gave up) mid-flight: the island fades what's left away. */
    @Volatile var aborted = false
    /** The art is waiting at the AOD circle (landed, not dissolving yet). */
    @Volatile var holding = false
    /** Aborted by a wake while [holding]: the player's cover takes over in place at once (the island's art just goes). */
    @Volatile var handBack = false
    /** A plan was accepted but the island couldn't fly (nothing of it on screen): the lock side shows its own cover. */
    @Volatile var failed = false
    /** Lock side: uptime when the player's cover last drew as the circle taking over from the art (wake while holding). */
    @Volatile var coverDrawnAt = 0L
    /** Uptime of the flight's first frame (0 = none yet). */
    @Volatile var startedAt = 0L
    @Volatile var last = "none"
    /** Why the island's hide could not fly the last plan (for the log). */
    @Volatile var notFlown = ""

    /** A plan younger than this is still good (the island's hide / the lock's sleep come within ~100 ms). */
    private const val FRESH_MS = 1500L

    /** The island is going away for the screen going off while showing [a]: may it fly? */
    fun offer(a: LiveActivity): Boolean {
        val acc = accept
        var threw: Throwable? = null
        val ok = runCatching { acc?.invoke(a) == true }.getOrElse { threw = it; false }
        declinedWhy = when {
            ok -> ""
            acc == null -> "no lock side (lock screen not started)"
            threw != null -> "accept threw $threw"
            else -> runCatching { whyNot?.invoke() }.getOrNull() ?: "?"
        }
        plan = if (ok) Plan(a.id, SystemClock.uptimeMillis()) else null
        aborted = false; failed = false; handBack = false
        last = "offer ${a.id.take(24)} ${if (ok) "accepted" else "declined"}"
        return ok
    }

    /** The plan for [id] if it is still fresh. */
    fun planFor(id: String?): Plan? = plan?.takeIf { (id == null || it.id == id) && SystemClock.uptimeMillis() - it.at < FRESH_MS }

    /** The plan if any is fresh (the lock side looks for its activity by this id). */
    fun current(): Plan? = planFor(null)

    /** Used up (the island flew, or decided not to). */
    fun consume() { plan = null }

    /** The screen came back on (or the player closed) during the flight. */
    fun abort(why: String, handBack: Boolean = false) {
        if (flying || plan != null) last = "abort: $why"
        plan = null
        if (flying) { this.handBack = handBack; aborted = true }
    }

    fun debug() = "flying=$flying aborted=$aborted failed=$failed plan=${plan?.id?.take(20)} last=$last"
}
