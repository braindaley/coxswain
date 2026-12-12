package svenmeier.coxswain.compose.workout

/** Monotonic display clock; incoming packets may correct it down, never rewind it. */
internal class RestCountdown {
    private var lastTime: Long? = null
    private var lowestReport = Int.MAX_VALUE
    private var remaining = 0L
    private var wasPaused = false

    fun update(reportedSeconds: Int, paused: Boolean, nowMillis: Long): Int {
        val previousTime = lastTime
        lowestReport = minOf(lowestReport, reportedSeconds.coerceAtLeast(0))
        val upper = lowestReport * 1000L
        // Smooth packet jitter for one second. Only recorded progress can end rest.
        val lower = if (lowestReport > 0) maxOf(1000L, upper - 1000L) else 0L
        if (previousTime == null) remaining = upper
        else if (!wasPaused) remaining -= (nowMillis - previousTime).coerceAtLeast(0)
        remaining = remaining.coerceIn(lower, upper)
        lastTime = nowMillis
        wasPaused = paused
        return ((remaining.coerceAtLeast(0) + 999) / 1000).toInt()
    }
}
