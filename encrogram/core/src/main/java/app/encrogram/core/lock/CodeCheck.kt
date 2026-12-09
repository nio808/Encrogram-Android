package app.encrogram.core.lock

import app.encrogram.core.backup.Kdf
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

/**
 * Check values for a secret typed into Secured (the passcode, the duress code; a group's password for K5): what is stored
 * instead of the secret, so the phone can tell a right answer without keeping it.
 *
 * value = PBKDF2-HMAC-SHA512(UTF-8 bytes of the code, a fresh random 16-byte salt, [Value.iterations], 32 bytes), with
 * [Kdf.pbkdf2HmacSha512] (reused as it is). The iteration count is stored with each value, so [ITERATIONS] can rise in a
 * later build while old values still verify. Compared in constant time ([MessageDigest.isEqual]).
 *
 * Codes arrive as [CharArray]s and are turned into bytes without a `String` ([utf8]); every byte array made here (the
 * UTF-8 copy, the derived value) is overwritten before it is let go. [Kdf]'s own working arrays and the HMAC key copy
 * inside `SecretKeySpec` are out of reach here. Nothing about the lock file lives in this object: pure, any thread.
 */
internal object CodeCheck {

    /** PBKDF2-HMAC-SHA512 rounds for a new value (OWASP's figure for this hash, 2023). */
    const val ITERATIONS = 210_000

    /** The most a stored value may ask for: a value that asks more is not one of ours (it would hang the check). */
    const val MAX_ITERATIONS = 5_000_000

    const val SALT_BYTES = 16
    const val VALUE_BYTES = 32

    /**
     * One stored check value. Immutable; the arrays are copied in and out. [toString] prints nothing. Two values are equal
     * when salt, rounds and value are.
     */
    class Value(salt: ByteArray, val iterations: Int, value: ByteArray) {
        private val saltCopy = salt.copyOf()
        private val valueCopy = value.copyOf()

        init {
            require(saltCopy.size == SALT_BYTES && valueCopy.size == VALUE_BYTES && iterations in 1..MAX_ITERATIONS) { "not a check value" }
        }

        val salt: ByteArray get() = saltCopy.copyOf()
        val value: ByteArray get() = valueCopy.copyOf()

        /** True when [code] is the secret this value was made from. [code] is only read. */
        fun matches(code: CharArray): Boolean {
            val derived = derive(code, saltCopy, iterations) ?: return false
            return try {
                MessageDigest.isEqual(derived, valueCopy)
            } finally {
                derived.fill(0)
            }
        }

        override fun equals(other: Any?): Boolean =
            other is Value && iterations == other.iterations && saltCopy.contentEquals(other.saltCopy) && valueCopy.contentEquals(other.valueCopy)

        override fun hashCode(): Int = saltCopy.contentHashCode() * 31 + iterations

        override fun toString() = "CodeCheck.Value"
    }

    /**
     * A new value for [code] with a fresh salt from [random]. [code] is only read.
     * @throws IllegalArgumentException when [code] is not [usable].
     */
    fun make(code: CharArray, random: (ByteArray) -> Unit, iterations: Int = ITERATIONS): Value {
        require(iterations in 1..MAX_ITERATIONS) { "iterations" }
        val salt = ByteArray(SALT_BYTES).also(random)
        val derived = derive(code, salt, iterations) ?: throw IllegalArgumentException("code not usable")
        return try {
            Value(salt, iterations, derived)
        } finally {
            derived.fill(0)
        }
    }

    /** True when [code] is the secret [check] was made from. [code] is only read. */
    fun matches(code: CharArray, check: Value): Boolean = check.matches(code)

    /**
     * A value that costs what a real one of [iterations] rounds costs to check, made of zeros: checked in place of a
     * duress code a phone doesn't have, its answer ignored, so an attempt takes as long either way ([LockMachine]).
     */
    fun decoy(iterations: Int): Value = Value(ByteArray(SALT_BYTES), iterations, ByteArray(VALUE_BYTES))

    /** True when [code] can be made into a value: not empty, and valid UTF-16 (no lone surrogate). */
    fun usable(code: CharArray): Boolean {
        val bytes = utf8(code) ?: return false
        return try {
            bytes.isNotEmpty()
        } finally {
            bytes.fill(0)
        }
    }

    /** The derived value, or null when [code] is empty or not valid UTF-16. Its UTF-8 copy is overwritten here. */
    private fun derive(code: CharArray, salt: ByteArray, iterations: Int): ByteArray? {
        val bytes = utf8(code) ?: return null
        return try {
            if (bytes.isEmpty()) null else Kdf.pbkdf2HmacSha512(bytes, salt, iterations, VALUE_BYTES)
        } finally {
            bytes.fill(0)
        }
    }

    /**
     * The UTF-8 bytes of [code], made without a `String`: the encoder writes into one buffer sized for the worst case (3
     * bytes per UTF-16 unit), so it never grows into copies that can't be overwritten; that buffer is overwritten before
     * returning. Null for text that isn't valid UTF-16 (refused, never replaced, so two different codes can't meet).
     */
    internal fun utf8(code: CharArray): ByteArray? {
        val encoder = Charsets.UTF_8.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val out = ByteBuffer.allocate(code.size * 3)
        return try {
            val encoded = encoder.encode(CharBuffer.wrap(code), out, true)
            if (!encoded.isUnderflow || !encoder.flush(out).isUnderflow) {
                null
            } else {
                val bytes = ByteArray(out.position())
                System.arraycopy(out.array(), 0, bytes, 0, bytes.size)
                bytes
            }
        } finally {
            out.array().fill(0)
        }
    }
}
