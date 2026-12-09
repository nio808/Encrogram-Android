package app.encrogram.core.plan

import app.encrogram.core.api.GuestPasses
import app.encrogram.core.api.PlanListener
import app.encrogram.core.api.PlanStatus
import app.encrogram.core.api.RelayAccess
import app.encrogram.core.api.RelayGrant
import app.encrogram.core.api.SecuredCallback
import app.encrogram.core.api.SecuredError
import app.encrogram.core.api.SecuredPlan
import app.encrogram.core.api.SecuredResult
import app.encrogram.core.internal.MainThread
import app.encrogram.core.internal.SafeDelivery
import java.util.concurrent.CopyOnWriteArraySet

/**
 * The plan of a build that names an activation address but can't use it: the address isn't a usable
 * `https://host/.../` one ([PlanClient.validBase]), or none of its keys parses ([GrantVerifier.hasUsableKey]).
 *
 * Such a build has already cut the relay passwords out of its addresses (that is what naming an address means), so
 * opening Secured with no plan would be wrong, and no code could ever be checked. So it is locked for good: required,
 * always [PlanStatus.NO_PLAN], no grant, and every call that needs our server says to update the app. Removing the plan
 * answers Ok (there is nothing on this phone to remove). Touches no file, no Keystore and no network; the grant never
 * changes, so the engine's listener is never called.
 */
internal class MisconfiguredPlan(private val main: MainThread) : SecuredPlan, RelayAccess {

    private val listeners = CopyOnWriteArraySet<PlanListener>()

    init {
        PlanLog.w("misconfigured")
    }

    // ---- SecuredPlan ----

    override fun required(): Boolean = true

    override fun status(): PlanStatus = PlanStatus.NO_PLAN

    override fun addListener(listener: PlanListener) {
        listeners.add(listener)
        main.post { if (listeners.contains(listener)) SafeDelivery.one { listener.onPlanChanged(PlanStatus.NO_PLAN) } }
    }

    override fun removeListener(listener: PlanListener) {
        listeners.remove(listener)
    }

    override fun activate(code: String, callback: SecuredCallback<PlanStatus>) = reply(callback, cantCheck())

    override fun refresh(callback: SecuredCallback<PlanStatus>) = reply(callback, cantCheck())

    override fun guestPasses(callback: SecuredCallback<GuestPasses>) = reply(callback, cantCheck())

    override fun createGuestPass(callback: SecuredCallback<GuestPasses>) = reply(callback, cantCheck())

    override fun removeFromThisPhone(callback: SecuredCallback<Unit>) = reply(callback, SecuredResult.Ok(Unit))

    // ---- RelayAccess ----

    override fun fromPlan(): Boolean = true

    override fun grant(): RelayGrant? = null

    override fun setListener(onChange: Runnable?) = Unit

    override fun toString() = "MisconfiguredPlan"

    private fun cantCheck() = SecuredResult.Err(SecuredError(SecuredError.Kind.NOT_ALLOWED, PlanMessages.CANT_CHECK))

    private fun <T> reply(callback: SecuredCallback<T>, result: SecuredResult<T>) {
        main.post { SafeDelivery.one { callback.onResult(result) } }
    }
}
