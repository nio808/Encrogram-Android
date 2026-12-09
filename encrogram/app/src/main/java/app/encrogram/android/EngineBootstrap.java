package app.encrogram.android;

import android.content.Context;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import app.encrogram.core.api.PlanConfig;
import app.encrogram.core.api.RelayConfig;
import app.encrogram.core.api.SecuredEngine;
import app.encrogram.core.api.SecuredEngines;
import app.encrogram.core.api.SecuredLock;
import app.encrogram.core.api.SecuredLocks;
import app.encrogram.core.api.SecuredPlan;
import app.encrogram.core.api.SecuredPlans;
import app.encrogram.core.api.SecuredWipe;
import app.encrogram.core.api.SecuredWipes;
import app.encrogram.secured.SecuredUi;

/**
 * The one place where the app builds the Secured engine. Reads our relay addresses from BuildConfig
 * (written from encrogram/local.properties) and derives the allowed relay hosts from them. The backup base URL
 * and the @names base URL and suffix come from encrogram/secured.properties (SECURED_BACKUP_BASE_URL,
 * SECURED_NAMES_BASE_URL, SECURED_NAMES_SUFFIX); empty means null (that feature is off).
 * If the factory in :encrogram-core changes shape, only this class needs adjusting.
 *
 * Paid gate (docs/plan-protocol.md): {@link #plan} builds the one plan from SECURED_PLAN_BASE_URL and SECURED_PLAN_KEYS.
 * With an address, the build has already cut the relay passwords out of the two server addresses (app/build.gradle),
 * and the engine gets them from the plan at each start. With no address the plan is "not required" and everything is
 * as before.
 */
final class EngineBootstrap {

    private EngineBootstrap() {}

    /** The process's plan; cheap, and safe to call more than once (same settings, same object). */
    static SecuredPlan plan(Context context) {
        return SecuredPlans.create(context.getApplicationContext(),
                new PlanConfig(emptyToNull(BuildConfig.SECURED_PLAN_BASE_URL), PlanConfig.parseKeys(BuildConfig.SECURED_PLAN_KEYS)));
    }

    /**
     * "Erase Secured on this phone" (duress code, forgot passcode). Must be the FIRST Secured call of the process: it
     * finishes a wipe that a dead process left before any store is opened. Cheap when there is nothing to finish. The
     * backup address (the engine's, below) lets it send what an erase of everything still owes on our server, with no
     * engine and no Telegram (F9).
     */
    static SecuredWipe wipe(Context context) {
        return SecuredWipes.install(context.getApplicationContext(), Collections.singletonList(SecuredUi.UI_PREFS),
                emptyToNull(BuildConfig.SECURED_BACKUP_URL));
    }

    /** The process's lock (Secured passcode, duress code, groups opened with their password); cheap, same object each call. */
    static SecuredLock lock(Context context) {
        return SecuredLocks.create(context.getApplicationContext());
    }

    static SecuredEngine create(Context context) {
        final List<String> smp = splitServers(BuildConfig.SECURED_SMP_SERVER);
        final List<String> xftp = splitServers(BuildConfig.SECURED_XFTP_SERVER);
        final Set<String> hosts = new LinkedHashSet<>();
        for (String s : smp) addHost(hosts, s);
        for (String s : xftp) addHost(hosts, s);
        final String backupUrl = emptyToNull(BuildConfig.SECURED_BACKUP_URL);
        final String namesUrl = emptyToNull(BuildConfig.SECURED_NAMES_BASE_URL);
        final String namesSuffix = emptyToNull(BuildConfig.SECURED_NAMES_SUFFIX);
        return SecuredEngines.create(context.getApplicationContext(),
                new RelayConfig(smp, xftp, new ArrayList<>(hosts), backupUrl, namesUrl, namesSuffix),
                SecuredPlans.accessOf(plan(context)), SecuredLocks.accessOf(lock(context)));
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    /** smp://fingerprint[:password]@host[:port] and xftp://... : the host after the last '@'. */
    private static void addHost(Set<String> hosts, String server) {
        final String host = hostOf(server);
        if (host != null) hosts.add(host);
    }

    /** Lower-cased host of an smp:// or xftp:// address, or null when malformed (the engine then fails closed). */
    static String hostOf(String server) {
        String rest = server;
        final int scheme = rest.indexOf("://");
        if (scheme >= 0) rest = rest.substring(scheme + 3);
        final int at = rest.lastIndexOf('@');
        if (at >= 0) rest = rest.substring(at + 1);
        // Several hosts for one server may be comma separated inside the address; split_servers already handled that.
        try {
            final String host = new URI("smp://" + rest).getHost();
            if (host != null && !host.isEmpty()) return host.toLowerCase(java.util.Locale.ROOT);
        } catch (Exception ignored) {
            // A malformed address yields no allowed host.
        }
        return null;
    }

    /** Servers may be separated by commas, semicolons, spaces or newlines. */
    static List<String> splitServers(String value) {
        final List<String> out = new ArrayList<>();
        if (value == null) return out;
        for (String part : value.split("[,;\\s]+")) {
            final String p = part.trim();
            if (!p.isEmpty()) out.add(p);
        }
        return out;
    }
}
