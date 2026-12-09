package app.encrogram.core.internal

import app.encrogram.core.backup.Kdf
import app.encrogram.core.lock.CodeCheck
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * A group's "password to join" (research/locks-and-duress.md §3.3): its invite link locked with the group password, so
 * the link can't be opened without it. It locks the invite only. Pure: no store, no log, no network; any thread, but slow
 * (key stretching), so never on the main thread.
 *
 * THIS IS A WIRE FORMAT: every phone (and the iOS app) must open the links others made. Never change a constant here;
 * a new form gets a new prefix (`p2.`).
 *
 * ```
 * locked link = https://<host>/g#p1.<base64url without padding of payload>     (LinkChecker.lockedGroupLink reads it)
 * payload     = salt (16) | nonce (12) | AES-256-GCM(key, nonce, token) with its 16-byte tag; no associated data
 * token       = the plain link's fragment as ASCII: everything after '#' in https://<host>/g#<token>
 * key         = HKDF-SHA256(ikm = PBKDF2-HMAC-SHA512(UTF-8(password), salt, 210 000 rounds, 32 bytes),
 *                           salt = none, info = "encrogram group link v1", 32 bytes)
 * ```
 *
 * Reuse: [CodeCheck] only makes and verifies check values (its stretching is private), so the stretch here is the same
 * [Kdf.pbkdf2HmacSha512] over the same UTF-8 bytes ([CodeCheck.utf8]); the rounds are this format's own [ITERATIONS], so a
 * later rise of [CodeCheck.ITERATIONS] never breaks a link already shared. AES-GCM as in `backup/Envelope`.
 *
 * The host stays outside the ciphertext: a locked link moved to another host opens to a plain link on that host, which
 * the normal link check ([LinkChecker.analyze]) then refuses unless that host is ours too.
 *
 * Secrets: every key byte array made here (the password's UTF-8 copy, the stretched bytes, the key, the token copy) is
 * overwritten in `finally`. The copies inside `SecretKeySpec` and [Kdf]'s HMAC are out of reach, as in [CodeCheck]. The
 * caller owns [lock]'s and [open]'s password and overwrites it. Exception messages are fixed words, never a link.
 */
internal object GroupLinkLock {

    /** PBKDF2-HMAC-SHA512 rounds of `p1.` links (OWASP's figure, the same as [CodeCheck.ITERATIONS] today). */
    const val ITERATIONS = 210_000
    const val SALT_BYTES = 16
    const val NONCE_BYTES = 12
    const val TAG_BYTES = 16
    private const val KEY_BYTES = 32

    /** HKDF info for the link key. */
    const val INFO = "encrogram group link v1"

    private val RANDOM = SecureRandom()

    /** Bytes [lock] adds to the token. */
    private const val OVERHEAD = SALT_BYTES + NONCE_BYTES + TAG_BYTES

    /**
     * True when [plainLink] can be locked: a plain https group link ([LinkChecker.plainGroupLink]) short enough for
     * [LinkChecker.LOCKED_MAX_BYTES]. A full link (a group link made without a short link) or a `simplex:` link can't be.
     */
    fun lockable(plainLink: String): Boolean {
        val plain = LinkChecker.plainGroupLink(plainLink) ?: return false
        return plain.token.length + OVERHEAD <= LinkChecker.LOCKED_MAX_BYTES
    }

    /**
     * [plainLink] locked with [password]: a new salt and nonce each time, so two locks of one link differ. The result
     * checks as [app.encrogram.core.api.LinkCheck.NeedsPassword] on the same host. [password] is only read.
     *
     * @param random fills the salt and the nonce (tests); [iterations] is for tests only: every real link uses [ITERATIONS].
     * @throws IllegalArgumentException when [plainLink] is not [lockable] or [password] is empty or not valid text
     *   ([CodeCheck.usable]). Check both first: the message is fixed words.
     */
    fun lock(
        plainLink: String,
        password: CharArray,
        random: (ByteArray) -> Unit = { RANDOM.nextBytes(it) },
        iterations: Int = ITERATIONS,
    ): String {
        val plain = LinkChecker.plainGroupLink(plainLink) ?: throw IllegalArgumentException("not a plain group link")
        require(plain.token.length + OVERHEAD <= LinkChecker.LOCKED_MAX_BYTES) { "group link too long to lock" }
        val salt = ByteArray(SALT_BYTES).also(random)
        val nonce = ByteArray(NONCE_BYTES).also(random)
        val key = key(password, salt, iterations) ?: throw IllegalArgumentException("password not usable")
        val token = plain.token.toByteArray(Charsets.US_ASCII)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, nonce))
            val sealed = cipher.doFinal(token)
            return LinkChecker.lockedGroupLinkText(plain.host, salt + nonce + sealed)
        } finally {
            key.fill(0)
            token.fill(0)
        }
    }

    /**
     * The plain group link inside [lockedLink], on the locked link's host, or null: not a whole locked link
     * ([LinkChecker.lockedGroupLink]), a wrong password (the GCM tag says so), changed bytes, or a token that isn't a
     * group link's fragment. The result is a secret: never log it or hand it to a screen. [password] is only read.
     *
     * @param iterations tests only: every real link uses [ITERATIONS].
     */
    fun open(lockedLink: String, password: CharArray, iterations: Int = ITERATIONS): String? {
        val locked = LinkChecker.lockedGroupLink(lockedLink) ?: return null
        val p = locked.payload
        val key = key(password, p.copyOfRange(0, SALT_BYTES), iterations) ?: return null
        val token = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, p, SALT_BYTES, NONCE_BYTES))
            cipher.doFinal(p, SALT_BYTES + NONCE_BYTES, p.size - SALT_BYTES - NONCE_BYTES)
        } catch (e: GeneralSecurityException) {
            // AEADBadTagException: the wrong password, or bytes changed on the way.
            return null
        } finally {
            key.fill(0)
        }
        try {
            // Printable ASCII only, like any link we pass on (a space would split the engine's command).
            if (token.any { it < 0x21 || it > 0x7E }) return null
            val plain = "https://${locked.host}/g#" + String(token, Charsets.US_ASCII)
            return plain.takeIf { LinkChecker.plainGroupLink(it) != null }
        } finally {
            token.fill(0)
        }
    }

    /** The link key for [password] and [salt], or null when [password] is empty or not valid text. */
    private fun key(password: CharArray, salt: ByteArray, iterations: Int): ByteArray? {
        require(iterations >= 1) { "iterations" }
        val bytes = CodeCheck.utf8(password) ?: return null
        try {
            if (bytes.isEmpty()) return null
            val stretched = Kdf.pbkdf2HmacSha512(bytes, salt, iterations, KEY_BYTES)
            try {
                return Kdf.hkdfSha256(stretched, null, INFO.toByteArray(Charsets.US_ASCII), KEY_BYTES)
            } finally {
                stretched.fill(0)
            }
        } finally {
            bytes.fill(0)
        }
    }
}
