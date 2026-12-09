package app.encrogram.core.background

// Portions adapted from SimpleX Chat, apps/multiplatform/android/.../SimplexService.kt, Copyright SimpleX Chat Ltd,
// licensed under AGPL-3.0; modifications by Encrogram. SimplexService itself is based on the robertohuertas.com
// foreground-service tutorial and ntfy-android SubscriberService.kt (Apache-2.0).

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import app.encrogram.core.api.EngineState
import app.encrogram.core.api.GroupEvent
import app.encrogram.core.api.SecuredEngine
import app.encrogram.core.api.SecuredListener
import app.encrogram.core.api.SecuredMessage
import app.encrogram.core.api.isGroupChatId
import app.encrogram.core.internal.SecuredLog
import app.encrogram.core.wipe.WipeLatch

/**
 * Keeps the process at foreground priority so the engine's relay connections stay open (the same idea as
 * SimpleX's service), and turns incoming messages and new contact requests (D12) into notifications. It starts the engine (idempotent) but never
 * stops it: the UI may be using it. While Secured is locked (NEEDS_PLAN) it stops itself and [PlanPause] brings it back.
 * While "Erase Secured on this phone" runs ([WipeLatch]) it stops itself and doesn't start.
 */
class SecuredService : Service() {

    private var engine: SecuredEngine? = null
    private var listener: SecuredListener? = null
    private var stopped = false
    private var foregroundStarted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val wipesAtStart = SecuredBackground.wipeCount()
        // "Erase Secured on this phone" runs ([WipeLatch]): the service doesn't come up (safeStop keeps Android's rule).
        if (WipeLatch.closed) {
            safeStop()
            return
        }
        if (!startForegroundNow()) return
        val e = SecuredBackground.engineProvider()
        if (e == null) {
            safeStop()
            return
        }
        val l = object : SecuredListener {
            // G3: locked, nothing is received: the service stops until the engine is up again ([PlanPause]). The current
            // state comes first (addListener), so a service started for an engine already locked stops at once.
            override fun onStateChanged(state: EngineState) {
                // A wipe stops the engine (STARTING): the service goes too, and nothing brings it back but the user
                // turning background receiving on again (its flag goes with the wipe).
                if (stopsForWipe(wipesAtStart, SecuredBackground.wipeCount(), WipeLatch.closed)) {
                    SecuredLog.i(SecuredLog.Ev.BG_SERVICE_STARTED, "stopped_for_wipe")
                    safeStop()
                    return
                }
                if (PlanPause.serviceWanted(state)) return
                try {
                    PlanPause.resumeWhenUnlocked(applicationContext, e)
                    SecuredLog.i(SecuredLog.Ev.BG_SERVICE_STARTED, "paused_locked")
                } catch (t: Throwable) {
                    SecuredLog.crash(SecuredLog.Ev.BG_START_REFUSED, t)
                }
                safeStop()
            }

            override fun onMessageReceived(message: SecuredMessage) {
                // A throw here would reach the engine's event loop (A10): log the class only and carry on.
                try {
                    onIncoming(message, e)
                } catch (t: Throwable) {
                    SecuredLog.crash(SecuredLog.Ev.BG_NOTIFY_FAILED, t)
                }
            }

            override fun onContactRequestReceived(requestId: Long) {
                try {
                    val config = SecuredBackground.config ?: return
                    SecuredNotifier.onContactRequest(applicationContext, config, requestId)
                } catch (t: Throwable) {
                    SecuredLog.crash(SecuredLog.Ev.BG_NOTIFY_FAILED, t)
                }
            }

            // An answered request (accepted or rejected, here or on the list) leaves the notification.
            override fun onContactRequestsChanged() {
                try {
                    val waiting = e.contactRequests().mapTo(HashSet()) { it.requestId }
                    SecuredNotifier.onRequestsChanged(applicationContext, SecuredBackground.config, waiting)
                } catch (t: Throwable) {
                    SecuredLog.crash(SecuredLog.Ev.BG_NOTIFY_FAILED, t)
                }
            }
        }
        engine = e
        listener = l
        try {
            e.start()
            e.addListener(l)
            SecuredLog.i(SecuredLog.Ev.BG_SERVICE_STARTED)
        } catch (t: Throwable) {
            SecuredLog.crash(SecuredLog.Ev.START_FAILED, t)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (WipeLatch.closed) {
            safeStop()
            return START_NOT_STICKY
        }
        // A started service must call startForeground again on every start, or Android may kill the app.
        if (stopped || !startForegroundNow()) return START_NOT_STICKY
        return START_STICKY
    }

    override fun onDestroy() {
        // The engine keeps running: only its listener goes.
        listener?.let { l -> try { engine?.removeListener(l) } catch (_: Throwable) {} }
        listener = null
        super.onDestroy()
    }

    private fun onIncoming(message: SecuredMessage, e: SecuredEngine) {
        if (!notifies(message)) return
        val config = SecuredBackground.config ?: return
        if (SecuredBackground.isChatOnScreen(message.chatId)) return
        if (e.chats().firstOrNull { it.chatId == message.chatId }?.muted == true && !notifiesWhenMuted(message)) return
        SecuredNotifier.onIncoming(applicationContext, config, message.chatId)
    }

    /** Returns false (and stops the service) when Android refuses a foreground start. */
    private fun startForegroundNow(): Boolean {
        val config = SecuredBackground.config
        if (config == null) {
            safeStop()
            return false
        }
        return try {
            val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING else 0
            ServiceCompat.startForeground(this, NotificationText.SERVICE_ID, SecuredNotifier.serviceNotification(this, config), type)
            foregroundStarted = true
            true
        } catch (t: Throwable) {   // ForegroundServiceStartNotAllowedException and SecurityException
            SecuredLog.crash(SecuredLog.Ev.BG_START_REFUSED, t)
            safeStop()
            false
        }
    }

    private fun safeStop() {
        if (stopped) return
        stopped = true
        // Stopping before startForeground can crash on Android 8+ (A16), so post a notification first, as SimpleX does.
        if (!foregroundStarted) {
            try {
                val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING else 0
                val config = SecuredBackground.config
                val note = if (config != null) SecuredNotifier.serviceNotification(this, config) else SecuredNotifier.bareServiceNotification(this)
                ServiceCompat.startForeground(this, NotificationText.SERVICE_ID, note, type)
                foregroundStarted = true
            } catch (t: Throwable) {   // Android refused: nothing was shown, so there is nothing to remove
                SecuredLog.crash(SecuredLog.Ev.BG_START_REFUSED, t)
            }
        }
        try {
            if (foregroundStarted) ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {}
        stopSelf()
    }

    internal companion object {
        /**
         * Incoming messages notify, in 1:1 chats and groups alike (same hidden text, NotificationText). Of the service
         * rows only an invitation to you does: the INVITED row in the inviter's 1:1 chat (rcvGroupInvitation). In a
         * group, INVITED means "X was invited" (memberAdded, invitedViaGroupLink) and, like "X joined", never notifies
         * (review #5). Our own rows (sent invitations, "You left") are outgoing. A group's history, sent when we joined,
         * never notifies (G11, [SecuredMessage.history]). Nor does a message from a member blocked by you or by an admin
         * ([SecuredMessage.blockedSender], P11). A member report reaches moderators as a row of the group and notifies
         * like a message: it asks them to act, and the notification text is the same hidden one.
         */
        fun notifies(message: SecuredMessage): Boolean {
            if (message.outgoing || message.history || message.blockedSender) return false
            val event = message.event ?: return true
            return event.kind == GroupEvent.Kind.INVITED && !isGroupChatId(message.chatId)
        }

        /** In a muted group, a message that mentions you (or replies to you) still notifies, as in SimpleX and Telegram. */
        fun notifiesWhenMuted(message: SecuredMessage): Boolean = message.mentionsMe && isGroupChatId(message.chatId)

        /**
         * Whether a state call means "a wipe took Secured away": a wipe began since this service started ([wipesAtStart]
         * against [wipesNow], [SecuredBackground.wipeCount]), or one runs now. The count, not only the latch: the main
         * thread can deliver the engine's STARTING after a short wipe has opened the latch again.
         */
        fun stopsForWipe(wipesAtStart: Int, wipesNow: Int, latchClosed: Boolean): Boolean = latchClosed || wipesNow != wipesAtStart
    }
}
