package app.encrogram.core.names

import app.encrogram.core.api.LinkCheck
import app.encrogram.core.api.MyName
import app.encrogram.core.api.RelayConfig
import app.encrogram.core.api.SecuredNames
import app.encrogram.core.internal.LinkChecker

/**
 * `@names` decisions, all pure (no Android, no network, no engine state): whether this build has names, whether a
 * record may be used, and which [MyName] the phone is in. Fail closed: anything not clearly allowed is refused.
 */
internal object NameRules {

    /**
     * The suffix when [config] has a usable names address ([NamesClient.validBase]) and suffix ([NamesClient.validSuffix]),
     * else null: names are off, and nothing else changes.
     */
    fun suffixOf(config: RelayConfig): String? =
        config.namesSuffix?.takeIf { NamesClient.validBase(config.namesBaseUrl) && NamesClient.validSuffix(it) }

    /** Why a record may not be used (log words; the user sees one sentence for all of them). */
    enum class Refusal { WRONG_NAME, NOT_A_CONTACT_LINK, FOREIGN_LINK, DAMAGED_LINK }

    sealed class Check {
        /** The record stands for the label; [link] is its contact link, trimmed. */
        class Usable(val link: String) : Check() {
            override fun toString() = "NameRules.Check.Usable"
        }

        data class Refused(val why: Refusal) : Check()
    }

    /**
     * May [record] stand for [label]? Its `name` must be exactly [SecuredNames.fullName] of [label] and [suffix], and its
     * link a short contact link (`/a#`, https or `simplex:`: never a one-time invite, a group link or a full link) with a
     * whole key that [checkLink] approves (our relay, as for any pasted link).
     */
    fun check(record: NamesClient.Record, label: String, suffix: String, checkLink: (String) -> LinkCheck): Check {
        if (record.name != SecuredNames.fullName(label, suffix)) return Check.Refused(Refusal.WRONG_NAME)
        val link = record.contact.trim()
        if (!LinkChecker.isShortContactLink(link)) return Check.Refused(Refusal.NOT_A_CONTACT_LINK)
        if (checkLink(link) != LinkCheck.Approved) return Check.Refused(Refusal.FOREIGN_LINK)
        if (LinkChecker.hasDamagedKey(link)) return Check.Refused(Refusal.DAMAGED_LINK)
        return Check.Usable(link)
    }

    // ---- MyName: Off -> NoLink -> None -> (the record) Requested | Active | Elsewhere ----------------------------------
    // [MyName.Off] is decided first, from the config alone (before the engine even has to run); then these two steps.

    /** Where [beforeRecord] leaves [MyName]: settled, or waiting for the record of [ReadRecord.label]. */
    sealed class MyNameStep {
        class Known(val state: MyName) : MyNameStep()

        class ReadRecord(val label: String) : MyNameStep() {
            override fun toString() = "NameRules.MyNameStep.ReadRecord"
        }
    }

    /**
     * Before any server is asked: [MyName.NoLink] without a personal link, [MyName.None] without a stored label, else the
     * record of the stored label must be read ([afterRecord]).
     */
    fun beforeRecord(hasLink: Boolean, label: String?): MyNameStep = when {
        !hasLink -> MyNameStep.Known(MyName.NoLink)
        label == null -> MyNameStep.Known(MyName.None)
        else -> MyNameStep.ReadRecord(label)
    }

    /**
     * Once the record of [label] is read: nobody has it ([recordLink] null) is [MyName.Requested]; it points at
     * [myLink] (the same short link, [LinkChecker.sameShortLink]) is [MyName.Active]; it points anywhere else, or this
     * phone's link has no short form on our relay ([myLink] null), is [MyName.Elsewhere].
     */
    fun afterRecord(label: String, myLink: String?, recordLink: String?): MyName = when {
        recordLink == null -> MyName.Requested(label)
        LinkChecker.sameShortLink(recordLink, myLink) -> MyName.Active(label)
        else -> MyName.Elsewhere(label)
    }

    /** The log word of a [MyName] state: never its label. */
    fun logWord(state: MyName): String = when (state) {
        MyName.Off -> "my_name_off"
        MyName.NoLink -> "my_name_no_link"
        MyName.None -> "my_name_none"
        is MyName.Requested -> "my_name_requested"
        is MyName.Active -> "my_name_active"
        is MyName.Elsewhere -> "my_name_elsewhere"
    }
}
