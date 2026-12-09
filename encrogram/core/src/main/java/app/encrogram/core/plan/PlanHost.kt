package app.encrogram.core.plan

import java.io.IOException
import java.io.InputStream

/** The only three calls the app makes to the activation server (docs/plan-protocol.md §4, §6, §7). Nothing else is ever fetched. */
internal enum class PlanPath(val wire: String) {
    ACTIVATE("activate"),
    PASSES("passes"),
    RELEASE("release"),
}

/**
 * Our activation server as [PlanClient] uses it: one `POST <base><path>` with a JSON body. [HttpsPlanHost] in
 * production (its comment has the rules); a scripted fake in tests, so the status, the body cap and the parsing run on
 * the production path there too. Blocking: the plan thread only. The body holds the code and the device token, and the
 * answer the relay passwords: never logged.
 */
internal interface PlanHost {
    /**
     * POST [body] to `<base><path.wire>`. [read] gets the HTTP status, the declared body length (-1 when unknown) and the
     * answer's body (the error body for a 4xx or 5xx, which carries the error code; null when there is none); its result
     * is returned and the connection is closed afterwards.
     * @throws IOException when there was no answer.
     */
    @Throws(IOException::class)
    fun <T> post(path: PlanPath, body: ByteArray, read: (code: Int, declaredLength: Long, body: InputStream?) -> T): T
}
