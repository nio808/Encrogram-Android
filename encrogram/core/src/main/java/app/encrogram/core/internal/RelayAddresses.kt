package app.encrogram.core.internal

import app.encrogram.core.api.RelayConfig
import app.encrogram.core.api.RelayGrant

/**
 * The relay addresses the engine hands the core: the build's addresses with the plan's passwords written in.
 *
 * Pure and stateless. The result holds passwords, so it lives only as long as the call that sends it to the core;
 * its [toString] prints counts, never addresses. Everything that identifies a relay (LinkChecker, ConnectPlan, our own
 * SMP, allowed hosts) keeps using the build's [RelayConfig]: a password is a basic-auth token for making queues and
 * uploading files, not part of the relay's identity ([ServerAddress.sameRelayExact] ignores it).
 *
 * Format (simplexmq Protocol.hs, ProtoServerWithAuth): `scheme://keyHash[:password]@host[,host...][:port]`. A password
 * is printable ASCII without spaces, '@', ':' or '/' (BasicAuth's parser), at most [MAX_PASSWORD] characters.
 */
internal object RelayAddresses {

    const val MAX_PASSWORD = 255

    /** The SMP and XFTP addresses to send to the core. Holds passwords: never log the lists. */
    class Effective(val smp: List<String>, val xftp: List<String>) {
        override fun toString(): String = "Effective(smp=${smp.size}, xftp=${xftp.size})"
    }

    /**
     * The effective addresses for [config] under [grant]. A null password leaves that protocol's addresses as written.
     * Null when a password can't be written into an address (wrong characters, or an address that doesn't parse):
     * the caller fails closed rather than handing the core something it would read differently.
     */
    fun effective(config: RelayConfig, grant: RelayGrant): Effective? {
        val smp = config.smpServers.map { withPassword(it, grant.smpPassword) ?: return null }
        val xftp = config.xftpServers.map { withPassword(it, grant.xftpPassword) ?: return null }
        return Effective(smp, xftp)
    }

    /**
     * [address] with [password] as its basic-auth part, replacing any password already written. A null password returns
     * [address] unchanged. Null when the password is invalid or the address doesn't parse, or when the result would not
     * read back as the same relay with exactly that password.
     */
    fun withPassword(address: String, password: String?): String? {
        if (password == null) return address
        if (!validPassword(password)) return null
        val written = ServerAddress.parse(address) ?: return null
        val s = address.trim()
        val rest = s.substring(s.indexOf("://") + 3)
        val hostPart = rest.substring(rest.lastIndexOf('@') + 1)
        val out = written.scheme + "://" + written.keyHash + ":" + password + "@" + hostPart
        val back = ServerAddress.parse(out) ?: return null
        if (!back.sameRelayExact(written) || passwordOf(out) != password) return null
        return out
    }

    /** BasicAuth's rule (Protocol.hs): printable, no space, no '@', ':' or '/'; here also ASCII and length-capped. */
    fun validPassword(password: String): Boolean =
        password.isNotEmpty() && password.length <= MAX_PASSWORD &&
            password.all { it in '!'..'~' && it != '@' && it != ':' && it != '/' }

    /** The password written in [address], or null when it has none or doesn't parse. Never log the result. */
    fun passwordOf(address: String?): String? {
        val parsed = ServerAddress.parse(address) ?: return null
        val s = parsed.raw
        val rest = s.substring(s.indexOf("://") + 3)
        val userInfo = rest.substring(0, rest.lastIndexOf('@'))
        val colon = userInfo.indexOf(':')
        if (colon < 0) return null
        return userInfo.substring(colon + 1).ifEmpty { null }
    }

    /** True when [address] carries a password. */
    fun hasPassword(address: String?): Boolean = passwordOf(address) != null
}
