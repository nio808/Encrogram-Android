package app.encrogram.core.api

import java.util.Locale

/**
 * `@names`, route A (research/names.md section 3; owner 28 Nov 2026: "Yes, @names first").
 *
 * A name is a public record on our own web host, `GET <namesBaseUrl><label>.<suffix>.json` (infra runbook 14.4),
 * that points at someone's personal link ("My link") on our relay. The app shows `@label`; the full name
 * `label.suffix` exists only on the wire. A name is not an identity and proves nothing about a person: whoever owns
 * the link behind it gets the request, and requests are still accepted by hand. Lookups go to our host only (never a
 * relay, never Telegram, never a public SimpleX directory).
 *
 * Pure Kotlin: no Android, no network. The engine and the UI read names through this one object, so both agree on
 * what a name is.
 */
object SecuredNames {

    /** Shortest label (infra `NAMES_MIN_LEN`). */
    const val MIN_LEN = 3

    /** Longest label: one DNS label. */
    const val MAX_LEN = 63

    private val LABEL = Regex("^[a-z0-9](?:[a-z0-9]|-(?=[a-z0-9])){0,62}$")

    /**
     * What the user typed, as a label: `@Alice`, `alice`, `alice.<suffix>` (any case, spaces around) -> `alice`.
     * Null when it isn't a name: a link, other characters (ASCII letters, digits and single hyphens inside only), too
     * short or too long, or a dotted name with another suffix. [suffix] null or empty: only `@label` and `label` are read.
     */
    @JvmStatic
    fun label(input: String?, suffix: String?): String? {
        var s = (input ?: return null).trim().lowercase(Locale.ROOT).trimEnd('.')
        if (s.startsWith("@")) s = s.substring(1)
        val sfx = suffix?.trim()?.lowercase(Locale.ROOT)?.trimEnd('.')?.ifEmpty { null }
        if (sfx != null && s.endsWith(".$sfx")) s = s.substring(0, s.length - sfx.length - 1)
        if (s.length < MIN_LEN || s.length > MAX_LEN) return null
        return if (LABEL.matches(s)) s else null
    }

    /**
     * True when [input] is meant as a name rather than a link, so the Connect sheet takes the name path: it starts with
     * `@`, or it has none of `:` `/` `#` `?`. Says nothing about validity: [label] decides that.
     */
    @JvmStatic
    fun looksLikeName(input: String?): Boolean {
        val s = input?.trim() ?: return false
        if (s.isEmpty()) return false
        return s.startsWith("@") || s.none { it == ':' || it == '/' || it == '#' || it == '?' }
    }

    /** How a label is shown: `@alice`. */
    @JvmStatic
    fun display(label: String): String = "@$label"

    /** The full name on the wire and in the record: `alice.<suffix>`. */
    @JvmStatic
    fun fullName(label: String, suffix: String): String = "$label.${suffix.trim().lowercase(Locale.ROOT).trimEnd('.')}"
}

/** The answer of [SecuredEngine.lookUpName]. Labels are public names, links are public links: still never logged. */
sealed class NameLookup {
    abstract val label: String

    /**
     * [label] points at [link]: a contact link on our relay ([SecuredEngine.checkLink] approved it). Connect with
     * [SecuredEngine.connect], the normal path (the plan and our-relay checks run there as for any pasted link).
     */
    data class Found(override val label: String, val link: String) : NameLookup() {
        override fun toString() = "NameLookup.Found"
    }

    /** No one has [label] (the host answered "not found"). */
    data class Free(override val label: String) : NameLookup() {
        override fun toString() = "NameLookup.Free"
    }
}

/**
 * Your own `@name`, as far as this phone knows ([SecuredEngine.myName]). In v1 a name is given by request (the user
 * mails the label and their link; the owner approves it with `infra/scripts/names.sh approve`), so this phone only
 * remembers which label it asked for and checks the public record against its personal link.
 */
sealed class MyName {
    /** Names are off in this build (no names host or suffix): every `@name` entry stays hidden. */
    object Off : MyName()

    /** No personal link: a name needs one. */
    object NoLink : MyName()

    /** No name asked for on this phone. */
    object None : MyName()

    /** You asked for [label]; nobody has it yet (not approved yet). */
    data class Requested(val label: String) : MyName() {
        override fun toString() = "MyName.Requested"
    }

    /** [label] points at your personal link: people can find you as `@label`. */
    data class Active(val label: String) : MyName() {
        override fun toString() = "MyName.Active"
    }

    /** You asked for [label], but it points at another link (someone else has it, or your link changed since). */
    data class Elsewhere(val label: String) : MyName() {
        override fun toString() = "MyName.Elsewhere"
    }
}
