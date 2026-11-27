package app.encrogram.core.background

/**
 * Every text decision of a Secured notification, pure so a JVM test can pin it down.
 * HIDDEN mode only: nothing here takes a message, a contact or group name or a text. Counts are all it knows.
 */
internal object NotificationText {

    const val TITLE = "Secured"
    const val SERVICE_TITLE = "Encrogram Secured"
    const val SERVICE_TEXT = "Receiving Secured messages in the background"  // not "connected": shown in every engine state
    const val GROUP_NAME = "Encrogram Secured"
    const val MESSAGES_CHANNEL_NAME = "Secured messages"
    const val SERVICE_CHANNEL_NAME = "Secured connection"
    const val HIDE_ACTION = "Hide"

    // ---- OWNER WORDING (D12) -------------------------------------------------------------------------------------------
    // A new contact request joins the one combined notification. The request texts below (REQUEST_*, the "with requests"
    // join, PUBLIC_REQUEST_TEXT) are placeholders in the app's usual style, waiting for the owner's wording. Change them
    // here only: BackgroundTextTest pins the shapes, never a name. Lock screen: PUBLIC_REQUEST_TEXT names the kind of
    // event ("contact request"); a neutral alternative is to show PUBLIC_TEXT for both, or "New Secured activity".

    /** A request alone: "New contact request", "3 new contact requests". */
    private fun requestText(requests: Int): String = if (requests == 1) "New contact request" else "$requests new contact requests"

    /** A request next to messages: "1 contact request", "3 contact requests". */
    private fun requestTail(requests: Int): String = if (requests == 1) "1 contact request" else "$requests contact requests"

    /** Lock-screen version when only requests are new: no counts at all. */
    const val PUBLIC_REQUEST_TEXT = "New Secured contact request"
    // ---- end of OWNER WORDING ------------------------------------------------------------------------------------------

    /**
     * The one combined text. [total] unseen messages over [chats] chats, and [requests] new contact requests; the text
     * never says who or what. "1 new message", "5 new messages", "5 new messages in 3 chats", "New contact request",
     * "5 new messages in 3 chats, 1 contact request". Only requests: never "1 new message".
     */
    fun combinedText(total: Int, chats: Int, requests: Int = 0): String {
        if (requests > 0 && total < 1) return requestText(requests)
        val n = if (total < 1) 1 else total
        val base = if (n == 1) "1 new message" else "$n new messages"
        val messages = if (chats > 1) "$base in $chats chats" else base
        return if (requests > 0) "$messages, ${requestTail(requests)}" else messages
    }

    /** Lock-screen version: no counts at all. */
    const val PUBLIC_TEXT = "New Secured message"

    /** The lock-screen text for [total] unseen messages and [requests] new contact requests. */
    fun publicText(total: Int, requests: Int): String = if (total < 1 && requests > 0) PUBLIC_REQUEST_TEXT else PUBLIC_TEXT

    /** Id of the single combined message notification (posted with our own tag, so Telegram's untagged ids cannot clash). */
    const val MESSAGES_ID = 1

    /** Id of the foreground-service notification (untagged, large so it stays clear of Telegram's small ids). */
    const val SERVICE_ID = 0x454E43
}
