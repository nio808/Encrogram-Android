package app.encrogram.core.internal

import org.json.JSONObject

/**
 * B7, "Keep messages": the core's per-profile chat item TTL. Messages older than it are deleted on this phone, in every
 * chat; the core runs the expiry itself (Commands.hs at v7.1.4: APISetChatItemTTL :1909-1918, which expires at once
 * when the new time is shorter; parser :6859-6861).
 *  - set: `/_ttl <userId> <seconds>` (0 keeps everything) -> `cmdOk`;
 *  - read: `/_ttl <userId>` -> `chatItemTTL {chatItemTTL: seconds | null}` (Controller.hs:843; 0 or null: keep all,
 *    Store/Messages.hs:3578-3581).
 * Pure; the engine sends the commands. A per-chat TTL (`/_ttl <userId> @c <n>`) overrides this one; Encrogram sets none.
 */
internal object Retention {

    const val DAY_SECONDS = 86_400L

    /** Longest the setting goes (about ten years); the UI offers a week, a month and a year. */
    const val MAX_DAYS = 3_650

    fun valid(days: Int?): Boolean = days == null || days in 1..MAX_DAYS

    /** [days] null: keep all. Callers check [valid] first. */
    fun setCommand(userId: Long, days: Int?): String {
        require(valid(days)) { "days out of range" }
        return "/_ttl $userId ${(days ?: 0).toLong() * DAY_SECONDS}"
    }

    fun getCommand(userId: Long): String = "/_ttl $userId"

    /**
     * The `chatItemTTL` result -> whole days, or null for keep all (0, null or absent). A time the core holds that is not
     * whole days (set by another app) rounds down, never below one day.
     */
    fun daysOf(body: JSONObject): Int? {
        if (!body.has("chatItemTTL") || body.isNull("chatItemTTL")) return null
        val seconds = body.optLong("chatItemTTL", 0L)
        if (seconds <= 0L) return null
        return (seconds / DAY_SECONDS).coerceIn(1L, MAX_DAYS.toLong()).toInt()
    }
}
