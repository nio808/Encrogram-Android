package app.encrogram.android;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BillingController;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.MessagesController;
import org.telegram.ui.LaunchActivity;

import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;

import app.encrogram.core.background.NotificationConfig;
import app.encrogram.core.api.SecuredDiagnostics;
import app.encrogram.core.api.SecuredPlan;
import app.encrogram.core.api.SecuredPlans;
import app.encrogram.core.background.SecuredBackground;
import app.encrogram.secured.SecuredUi;
import org.telegram.utils.twidget.WidgetEngineService;

/**
 * Encrogram's Application. Replaces upstream's ApplicationLoaderImpl (which lives in TMessagesProj_App).
 *
 * Startup order matters:
 *  1. make Telegram's static context available (BuildVars' static initialiser reads preferences through it),
 *  2. set identity values that Telegram reads later (API id/hash are non-final static fields),
 *  3. install the Secured UI hook registry, then
 *  4. let Telegram initialise.
 */
public class EncrogramApplication extends ApplicationLoader {

    @Override
    protected String onGetApplicationId() {
        return BuildConfig.APPLICATION_ID;
    }

    @Override
    public void onCreate() {
        // Telegram 13.4's HTML-widget engine runs in an isolated ":widgets" process (no files, network or accounts)
        // that starts this class too. Telegram's own onCreate returns early there; so must every Secured start.
        if (WidgetEngineService.isEngineProcess()) {
            super.onCreate();
            return;
        }
        // Same two assignments ApplicationLoader.onCreate() makes first; needed before BuildVars is touched.
        applicationLoaderInstance = this;
        applicationContext = getApplicationContext();

        applyIdentity();
        // Before Telegram reads its cached language packs: our app name must not come back as "Telegram".
        BrandStrings.stripCachedPacks();
        // First of all Secured: a wipe that a dead process left is finished here, before any store is opened.
        SecuredUi.setWipe(EngineBootstrap.wipe(this));
        // The paid gate (no plan address in the build: a "not required" plan, and nothing changes). Before the engine can
        // be asked for, so its first start already knows whether Secured is unlocked.
        final SecuredPlan plan = EngineBootstrap.plan(this);
        SecuredUi.setPlan(plan);
        // Secured's own passcode and duress code: a peer of the plan, so it works whatever state the engine is in.
        SecuredUi.setLock(EngineBootstrap.lock(this));
        SecuredUi.install(this, EngineBootstrap::create);
        SecuredUi.setReportAddress(BuildConfig.SECURED_ABUSE_EMAIL);
        SecuredUi.setPrivacyUrl(BuildConfig.SECURED_PRIVACY_URL);
        SecuredBackground.install(this, SecuredUi::engine, new NotificationConfig(
                R.drawable.notification, Color.parseColor("#4A4FD6"), this::openChatIntent));
        try {
            if (SecuredBackground.isEnabled(this)) SecuredBackground.start(this);
        } catch (Throwable ignored) {
            // Android may refuse a foreground start from the background; the next launch or boot retries.
        }
        // Picks up a renewal or a relay password change when the stored plan is due for a check. Never needed for the
        // plan to keep working, and never locks Secured when it fails.
        SecuredPlans.refreshIfDue(plan);

        super.onCreate();
        BrandStrings.install();
        quietCutPermissionPrompts();
        installDiagnostics();

        if (BuildConfig.DEBUG) {
            // A13: log slow or leaky work in debug builds only.
            android.os.StrictMode.setThreadPolicy(new android.os.StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads().detectDiskWrites().detectNetwork().penaltyLog().build());
            android.os.StrictMode.setVmPolicy(new android.os.StrictMode.VmPolicy.Builder()
                    .detectLeakedClosableObjects().penaltyLog().build());
        }
    }

    /**
     * P1: sign-in by flash call or missed call is cut from the manifest (no call log or phone state). The first time,
     * Telegram's sign-in explains those permissions in a dialog, but with them gone the system can only say no, so
     * the dialog misleads. Marking it as already shown (the same two flags Telegram sets after showing it,
     * LoginActivity "firstlogin" and "firstloginshow") lets sign-in ask the system directly; it answers "denied" at
     * once, with no dialog, and sign-in goes on with an SMS or Telegram code. Reads and writes one local pref only.
     */
    private static void quietCutPermissionPrompts() {
        try {
            final SharedPreferences p = MessagesController.getGlobalMainSettings();
            if (p.getBoolean("firstlogin", true) || p.getBoolean("firstloginshow", true)) {
                p.edit().putBoolean("firstlogin", false).putBoolean("firstloginshow", false).apply();
            }
        } catch (Throwable ignored) {
            // A pref we can't read only means Telegram's own explanation shows once.
        }
    }

    /**
     * A5: opt-in crash lines. Installed after Telegram's own setup so we wrap whatever handler is there. It only
     * writes (class names and our own frames, never messages) when the tester turned Diagnostics on, and always
     * hands the crash on to the previous handler.
     */
    private void installDiagnostics() {
        try {
            SecuredDiagnostics.INSTANCE.install(this);
        } catch (Throwable ignored) {
        }
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        final android.content.Context app = this;
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
                if (SecuredDiagnostics.INSTANCE.isEnabled(app)) SecuredDiagnostics.INSTANCE.recordCrash(app, throwable);
            } catch (Throwable ignored) {
                // Never let diagnostics hide the real crash.
            }
            if (previous != null) previous.uncaughtException(thread, throwable);
        });
    }

    /** Tap intent of a Secured notification: only the local chat id, no text. Same CLEAR_TOP style as Telegram's own. */
    private Intent openChatIntent(Long chatId) {
        final Intent intent = new Intent(this, LaunchActivity.class);
        intent.setAction("app.encrogram.secured.OPEN_CHAT");
        if (chatId != null) intent.putExtra("secured_chat_id", chatId.longValue());
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return intent;
    }

    private static void applyIdentity() {
        // Our own Telegram API id/hash, when the owner has put them in encrogram/local.properties.
        // Otherwise upstream's sample values stay (local testing only; never ship that).
        if (BuildConfig.TELEGRAM_API_ID > 0 && !BuildConfig.TELEGRAM_API_HASH.isEmpty()) {
            BuildVars.APP_ID = BuildConfig.TELEGRAM_API_ID;
            BuildVars.APP_HASH = BuildConfig.TELEGRAM_API_HASH;
        }
        // These only work for upstream's official package names.
        BuildVars.SUPPORTS_PASSKEYS = false;
        BuildVars.IS_BILLING_UNAVAILABLE = true;
        // No Play Billing connection at start (L11): Telegram's startConnection() binds the Play Store's billing service
        // and its library logs every result to Google (firebaselogging.googleapis.com, ~40 s after launch). Our package
        // has no Play products anyway; this makes useInvoiceBilling() true, so startConnection() skips the bind.
        BillingController.billingClientEmpty = true;
        // Debug builds of Telegram show a "Test Backend" box on login and write request logs to disk; Encrogram wants neither.
        BuildVars.DEBUG_VERSION = false;
        BuildVars.LOGS_ENABLED = false;
        // Also turns off Telegram's ?enablelogs / ?sendlogs deep links, which debug builds otherwise keep.
        BuildVars.DEBUG_PRIVATE_VERSION = false;
    }
}
