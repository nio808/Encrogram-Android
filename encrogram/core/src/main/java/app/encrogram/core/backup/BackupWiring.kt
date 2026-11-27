package app.encrogram.core.backup

/**
 * Our backup server as the engine uses it: `PUT | GET | HEAD | DELETE <base><backupId>`. [BackupClient] in production
 * (HTTPS, its comment has the rules); a test fake through [BackupWiring]. Blocking: the backup thread only. The id is a
 * secret: never logged.
 */
internal interface BackupServer {
    /** Stores [body] dated [dateSeconds] and returns the stored copy's tag. */
    @Throws(BackupClient.HttpFailure::class)
    fun put(id: String, body: ByteArray, dateSeconds: Long): String

    /** The stored envelope and its tag; [BackupClient.Failure.NOT_FOUND] when there is none. */
    @Throws(BackupClient.HttpFailure::class)
    fun get(id: String): BackupClient.Download

    /** Is a copy stored, and with which tag? Never throws: no answer is [BackupClient.Probe.Failed]. */
    fun head(id: String): BackupClient.Probe

    /** Deletes the stored envelope; already gone counts as success. */
    @Throws(BackupClient.HttpFailure::class)
    fun delete(id: String)
}

/**
 * The 12-word backup's two outside pieces, chosen once when the engine is built (D9): its server ([BackupServer], null
 * when the build has no backup address) and the box that seals its bookkeeping ([BackupStore.Box]). Production takes
 * [BackupClient] on the configured HTTPS address and the Keystore key behind [KeyVault.metaBox]; engine tests pass a
 * fake server and a plain box, so the backup paths of "turn off backup" and "Delete Secured profile" run on the JVM.
 */
internal class BackupWiring(
    val server: (baseUrl: String?) -> BackupServer?,
    val box: (KeyVault) -> BackupStore.Box,
) {
    companion object {
        val PRODUCTION = BackupWiring({ BackupClient.create(it) }, { it.metaBox() })
    }
}
