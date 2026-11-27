package app.encrogram.core.names

import java.io.IOException
import java.io.InputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * `GET <base><label>.<suffix>.json` on our own web host (infra runbook 14.4), with the platform's [HttpsURLConnection]
 * only, never Telegram's network code: HTTPS only, no redirects followed, no caches, [TIMEOUT_MS] to connect and to
 * read. [base] was checked by the engine ([NamesClient.validBase]) and is checked again here, as is the file name
 * ([NamesClient.validFileName]), so nothing but `<base><label>.<suffix>.json` is ever fetched. The request settings are
 * the few lines of `BackupClient.open` this needs, copied (its timeouts are longer and its methods others). The URL holds
 * a label: never logged or put in an exception message.
 */
internal class HttpsNamesHost(private val base: String) : NamesHost {

    override fun <T> get(fileName: String, read: (code: Int, declaredLength: Long, body: InputStream?) -> T): T {
        if (!NamesClient.validBase(base) || !NamesClient.validFileName(fileName)) throw IOException("names address")
        val conn = URL(base + fileName).openConnection() as? HttpsURLConnection ?: throw IOException("not https")
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.setRequestProperty("Cache-Control", "no-store")
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("Accept-Encoding", "identity")
            val code = conn.responseCode
            // Only a 200 has a body worth reading; 404 and 429 say everything with their status.
            val body = if (code == 200) conn.inputStream else null
            return body.use { read(code, conn.contentLengthLong, it) }
        } finally {
            conn.disconnect()
        }
    }

    override fun toString() = "HttpsNamesHost"

    companion object {
        const val TIMEOUT_MS = 10_000
    }
}
