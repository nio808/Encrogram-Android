package app.encrogram.core.names

import app.encrogram.core.internal.media.MediaCoordinator
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.Executor

/**
 * Our names host as [NamesClient] uses it: one GET of a file below the configured base. [HttpsNamesHost] in production
 * (HTTPS to our own web host; its comment has the rules); a scripted fake in engine tests, through [NamesWiring], so the
 * status, body cap and record parsing run on the production path there too. Blocking: the names thread only. The file
 * name holds a label: never logged.
 */
internal interface NamesHost {
    /**
     * GET `<base><fileName>`. [read] gets the HTTP status, the declared body length (-1 when unknown) and the body (null
     * unless the status is 200); its result is returned and the connection is closed afterwards.
     * @throws IOException when there was no answer.
     */
    @Throws(IOException::class)
    fun <T> get(fileName: String, read: (code: Int, declaredLength: Long, body: InputStream?) -> T): T
}

/**
 * The two outside pieces of `@names`, chosen once when the engine is built: the host (built only when the engine found
 * a usable names address and suffix in its config, [NameRules.suffixOf]) and the one thread lookups run on. Production:
 * [HttpsNamesHost] and a thread of its own, created at the first lookup, so a lookup never waits behind a backup upload
 * or a relay command (and never holds one up). Engine tests pass a fake host and a counted thread.
 */
internal class NamesWiring(
    val host: (baseUrl: String) -> NamesHost,
    val thread: () -> Executor,
) {
    companion object {
        val PRODUCTION = NamesWiring({ HttpsNamesHost(it) }, { MediaCoordinator.lazyThread("encrogram-secured-names") })
    }
}
