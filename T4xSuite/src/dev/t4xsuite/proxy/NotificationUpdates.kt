package dev.t4xsuite.proxy

/** Mode is encoded in the copy. Channel, flags, icons and both intents are fixed across modes. */
internal data class NotificationContent(val title: String, val text: String, val details: String)

/** Uptime deadlines for stats only. Explicit lifecycle refreshes always bypass the deadline. */
internal class NotificationUpdates(private val checkIntervalMs: Long) {
    private var last: NotificationContent? = null
    private var nextCheck = 0L

    fun delayMillis(now: Long) = (nextCheck - now).coerceAtLeast(0L)

    fun checked(now: Long) { nextCheck = now + checkIntervalMs }

    fun changed(content: NotificationContent) = content != last

    fun posted(content: NotificationContent, now: Long) {
        last = content
        nextCheck = now + 2_000L
    }

    fun reset() {
        last = null
        nextCheck = 0L
    }
}
