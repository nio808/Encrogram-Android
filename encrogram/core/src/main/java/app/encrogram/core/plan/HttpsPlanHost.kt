package app.encrogram.core.plan

import java.io.IOException
import java.io.InputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * `POST <base>activate | passes | release` on our activation server (docs/plan-protocol.md §1), with the platform's
 * [HttpsURLConnection] only, never Telegram's network code: HTTPS only, no redirects followed, no caches, [TIMEOUT_MS] to
 * connect and for each read, at most [DEADLINE_MS] for the whole request ([PlanDeadline]), a request body of at most
 * [PlanClient.MAX_REQUEST_BYTES]. [base] was checked by the factory ([PlanClient.validBase]) and is checked again here
 * before anything connects; the path is one of three fixed words ([PlanPath]).
 *
 * A request the deadline cuts throws, so [PlanClient] reads it as no answer: a failed call never locks (protocol §1, §5),
 * and the one plan thread is free again within [DEADLINE_MS] however slowly an answer drips. The `User-Agent` is the fixed
 * [USER_AGENT]: the platform's default names the phone's model and build, and the server learns only the code, the device
 * token and the IP address (§1).
 *
 * A small copy of [app.encrogram.core.names.HttpsNamesHost]'s settings, with POST, `Content-Type: application/json`, and
 * the error body read too: a 4xx carries the error code the app acts on (§5). The answer's size cap is
 * [PlanClient.answer]'s. The URL, the body and the answer are never logged or put in an exception message.
 */
internal class HttpsPlanHost(private val base: String) : PlanHost {

    override fun <T> post(path: PlanPath, body: ByteArray, read: (code: Int, declaredLength: Long, body: InputStream?) -> T): T {
        if (!PlanClient.validBase(base)) throw IOException("plan address")
        if (body.size > PlanClient.MAX_REQUEST_BYTES) throw IOException("plan request too large")
        val conn = URL(base + path.wire).openConnection() as? HttpsURLConnection ?: throw IOException("not https")
        // Armed before anything goes out, so connecting, writing and reading all count towards the one deadline.
        val deadline = PlanDeadline(DEADLINE_MS, PlanDeadline.WATCHDOG) { conn.disconnect() }
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(body.size)
            conn.setRequestProperty("User-Agent", USER_AGENT)
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("Cache-Control", "no-store")
            conn.setRequestProperty("Accept-Encoding", "identity")
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            // getInputStream throws for a 4xx or 5xx; the error code is in the error body (which may be absent).
            val answer = if (code in 200..299) conn.inputStream else conn.errorStream
            val result = answer.use { read(code, conn.contentLengthLong, it) }
            // Cut while it was read: whatever the closed stream handed over is never kept. No answer, never a refusal.
            if (!deadline.end()) throw IOException("plan deadline")
            return result
        } finally {
            deadline.end()
            conn.disconnect()
        }
    }

    override fun toString() = "HttpsPlanHost"

    companion object {
        const val TIMEOUT_MS = 10_000

        /** The most one request may take, connecting, sending and reading together ([PlanDeadline]). */
        const val DEADLINE_MS = 30_000L

        /** A fixed word in place of the platform's default, which names the phone's model and Android build (§1). */
        const val USER_AGENT = "Encrogram"
    }
}
