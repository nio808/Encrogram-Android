package app.encrogram.core.names

import app.encrogram.core.api.LinkCheck
import app.encrogram.core.api.RelayConfig
import app.encrogram.core.api.SecuredError
import app.encrogram.core.internal.ErrorMapper
import app.encrogram.core.internal.SecuredLog
import app.encrogram.core.internal.SecuredLog.Ev
import java.util.concurrent.Executor

/**
 * `@names` as the engine runs them (route A, research/names.md section 3): this build's [suffix], the [thread] lookups
 * run on, and [resolve], the one step that turns a label into a usable link, so that `SecuredEngine.lookUpName` and
 * `SecuredEngine.myName` can never disagree on what a valid record is. Exists only when names are on ([create]).
 * Needs nothing from the chat core: [checkLink] is the engine's pure link check.
 */
internal class NameResolver private constructor(
    val suffix: String,
    private val client: NamesClient,
    /** One thread of its own ([NamesWiring.thread]): lookups run one after the other, off the engine thread. */
    val thread: Executor,
    private val checkLink: (String) -> LinkCheck,
) {

    sealed class Resolution {
        /** The record stands for the label and points at [link], a contact link on our relay. */
        class Found(val link: String) : Resolution() {
            override fun toString() = "NameResolver.Resolution.Found"
        }

        /** Nobody has the label (the host answered "not found"). */
        object Free : Resolution()

        /**
         * The host served a record for the label that [NameRules.check] refuses: [error] is readable. `lookUpName` fails
         * closed on it; for `myName` it doesn't validly point at the user's link ([NameRules.Record.Refused]).
         */
        class Refused(val error: SecuredError) : Resolution()

        /**
         * No usable answer: no answer, busy, a server error, or a body that isn't a record or is too large. [error] is
         * readable.
         */
        class Failed(val error: SecuredError) : Resolution()
    }

    /**
     * Blocking, on [thread]: GET the record of [label] (already a [app.encrogram.core.api.SecuredNames.label]), then
     * [NameRules.check]. Logs one fixed word per lookup, never the label, the name, the link or the record.
     */
    fun resolve(label: String): Resolution = when (val r = client.get(label, suffix)) {
        NamesClient.Result.NotFound -> {
            SecuredLog.i(Ev.NAMES, "lookup_free")
            Resolution.Free
        }
        is NamesClient.Result.Failed -> {
            SecuredLog.w(Ev.NAMES, "lookup_fail_" + r.failure.name.lowercase(), r.code.takeIf { it > 0 })
            Resolution.Failed(ErrorMapper.namesFailure(r.failure, r.code))
        }
        is NamesClient.Result.Found -> when (val c = NameRules.check(r.record, label, suffix, checkLink)) {
            is NameRules.Check.Usable -> {
                SecuredLog.i(Ev.NAMES, "lookup_found")
                Resolution.Found(c.link)
            }
            is NameRules.Check.Refused -> {
                SecuredLog.w(Ev.NAMES, "lookup_fail_" + c.why.name.lowercase())
                Resolution.Refused(ErrorMapper.nameRecordInvalid())
            }
        }
    }

    override fun toString() = "NameResolver"

    companion object {
        /** Null when [config] has no usable names address and suffix ([NameRules.suffixOf]): names are off. */
        fun create(config: RelayConfig, wiring: NamesWiring, checkLink: (String) -> LinkCheck): NameResolver? {
            val suffix = NameRules.suffixOf(config) ?: return null
            val base = config.namesBaseUrl ?: return null
            return NameResolver(suffix, NamesClient(wiring.host(base)), wiring.thread(), checkLink)
        }
    }
}
