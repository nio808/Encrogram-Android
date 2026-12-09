package app.encrogram.core.api

import android.content.Context
import app.encrogram.core.plan.GrantVerifier
import app.encrogram.core.plan.MisconfiguredPlan
import app.encrogram.core.plan.NotRequiredPlan
import app.encrogram.core.plan.PlanClient
import app.encrogram.core.plan.PlanService
import app.encrogram.core.plan.PlanWiring
import java.io.File

/**
 * Factory for the process-wide plan ([SecuredPlan]), the same shape as [SecuredEngines]. The app builds it first, then
 * the engine with [accessOf] of it:
 *
 * ```
 * SecuredPlan plan = SecuredPlans.create(context, new PlanConfig(baseUrl, PlanConfig.parseKeys(keys)));
 * SecuredEngine engine = SecuredEngines.create(context, relayConfig, SecuredPlans.accessOf(plan));
 * SecuredPlans.refreshIfDue(plan);   // at each app start
 * ```
 *
 * Creating it is cheap: the plan file is read on the plan's own thread, and the first [SecuredPlan.status] or
 * [RelayAccess.grant] waits for that read.
 */
object SecuredPlans {

    private var instance: SecuredPlan? = null
    private var instanceBaseUrl: String? = null
    private var instanceKeys: Map<String, String>? = null

    /**
     * Returns the single plan, creating it on the first call. Three kinds, by [PlanConfig] ([build]):
     * - no [PlanConfig.baseUrl]: a plan that is never required, status [PlanStatus.NOT_REQUIRED], access [RelayAccess.OPEN];
     * - an address that isn't a usable `https://host/.../` one, or no key that parses: locked for good (required,
     *   [PlanStatus.NO_PLAN], no grant), because the build's relay addresses already carry no password;
     * - otherwise the real plan.
     *
     * A second call with the same base and keys returns the same plan; different ones throw [IllegalStateException]
     * ([PlanConfig] has no `equals`, so the two fields are compared).
     */
    @JvmStatic
    @Synchronized
    fun create(context: Context, config: PlanConfig): SecuredPlan {
        instance?.let { existing ->
            check(instanceBaseUrl == config.baseUrl && instanceKeys == config.keys) { "Secured plan already exists with a different config" }
            return existing
        }
        val app = context.applicationContext ?: context
        val plan = build(app.noBackupFilesDir, config, PlanWiring.PRODUCTION)
        // "Erase Secured on this phone" takes the real plan with it ([SecuredWipes]); the other two hold nothing.
        if (plan is PlanService) SecuredWipes.register(plan.wipePart)
        instance = plan
        instanceBaseUrl = config.baseUrl
        instanceKeys = config.keys
        return plan
    }

    /**
     * [create]'s choice, without the process-wide instance: tests pass their own folder and wiring. Only a build with no
     * address at all is open: once an address is named, a mistake in it or in the keys locks ([MisconfiguredPlan]).
     */
    internal fun build(noBackupDir: File, config: PlanConfig, wiring: PlanWiring): SecuredPlan {
        val base = config.baseUrl ?: return NotRequiredPlan(wiring.main())
        if (!PlanClient.validBase(base) || !GrantVerifier.hasUsableKey(config.keys)) return MisconfiguredPlan(wiring.main())
        return PlanService(File(noBackupDir, PlanService.DIR), base, config.keys, wiring)
    }

    /** The plan if [create] has been called in this process, else null. */
    @JvmStatic
    @Synchronized
    fun current(): SecuredPlan? = instance

    /**
     * What the engine may use of our relays under [plan] (pass it to `SecuredEngines.create`): the plan itself for a
     * build with the gate (also a locked, misconfigured one), [RelayAccess.OPEN] for one without. Any other
     * [SecuredPlan] (a screen's fake) is refused rather than opened.
     */
    @JvmStatic
    fun accessOf(plan: SecuredPlan): RelayAccess = when (plan) {
        is PlanService -> plan
        is MisconfiguredPlan -> plan
        is NotRequiredPlan -> RelayAccess.OPEN
        else -> throw IllegalArgumentException("not a plan from SecuredPlans.create")
    }

    /**
     * At each app start: asks our activation server again when it is worth it (the stored grant is older than its
     * refresh period, the plan has ended, or the stored grant no longer verifies), to pick up a renewal, a password
     * change or an end. The plan's own timer does the same while the process lives. Does nothing with no plan or no
     * gate; never locks on a failure.
     */
    @JvmStatic
    fun refreshIfDue(plan: SecuredPlan) {
        (plan as? PlanService)?.refreshIfDue()
    }
}
