package app.encrogram.core.plan

import app.encrogram.core.api.GuestPasses
import app.encrogram.core.api.PlanListener
import app.encrogram.core.api.PlanStatus
import app.encrogram.core.api.SecuredCallback
import app.encrogram.core.api.SecuredError
import app.encrogram.core.api.SecuredPlan
import app.encrogram.core.api.SecuredResult
import app.encrogram.core.internal.MainThread
import app.encrogram.core.internal.SafeDelivery
import java.util.concurrent.CopyOnWriteArraySet

/**
 * The plan of a build with no activation server (no `PlanConfig.baseUrl` at all; an address that can't be used is
 * [MisconfiguredPlan], locked): Secured is open as before. Always
 * [PlanStatus.NOT_REQUIRED]; its relay access is `RelayAccess.OPEN` (`SecuredPlans.accessOf`). Touches no file, no
 * Keystore and no network. Calls that only make sense with a plan answer [SecuredError.Kind.NOT_ALLOWED].
 */
internal class NotRequiredPlan(private val main: MainThread) : SecuredPlan {

    private val listeners = CopyOnWriteArraySet<PlanListener>()

    override fun required(): Boolean = false

    override fun status(): PlanStatus = PlanStatus.NOT_REQUIRED

    override fun addListener(listener: PlanListener) {
        listeners.add(listener)
        main.post { if (listeners.contains(listener)) SafeDelivery.one { listener.onPlanChanged(PlanStatus.NOT_REQUIRED) } }
    }

    override fun removeListener(listener: PlanListener) {
        listeners.remove(listener)
    }

    override fun activate(code: String, callback: SecuredCallback<PlanStatus>) = reply(callback, notUsed())

    override fun refresh(callback: SecuredCallback<PlanStatus>) = reply(callback, SecuredResult.Ok(PlanStatus.NOT_REQUIRED))

    override fun guestPasses(callback: SecuredCallback<GuestPasses>) = reply(callback, notUsed())

    override fun createGuestPass(callback: SecuredCallback<GuestPasses>) = reply(callback, notUsed())

    override fun removeFromThisPhone(callback: SecuredCallback<Unit>) = reply(callback, SecuredResult.Ok(Unit))

    override fun toString() = "NotRequiredPlan"

    private fun notUsed() = SecuredResult.Err(SecuredError(SecuredError.Kind.NOT_ALLOWED, PlanMessages.NOT_USED))

    private fun <T> reply(callback: SecuredCallback<T>, result: SecuredResult<T>) {
        main.post { SafeDelivery.one { callback.onResult(result) } }
    }
}
