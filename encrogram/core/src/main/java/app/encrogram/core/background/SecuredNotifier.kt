package app.encrogram.core.background

// Portions adapted from SimpleX Chat, apps/multiplatform/android/.../SimplexService.kt, Copyright SimpleX Chat Ltd,
// licensed under AGPL-3.0; modifications by Encrogram. SimplexService itself is based on the robertohuertas.com
// foreground-service tutorial and ntfy-android SubscriberService.kt (Apache-2.0).

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.encrogram.core.internal.SecuredLog

/**
 * Posts Secured's own notifications. Hidden mode only: title "Secured", one combined notification ("5 new messages in 3 chats",
 * new contact requests included, D12), never a sender, a requester or message text (see [NotificationText]). It uses only chat ids and counts; it cannot see Telegram's
 * NotificationsController and Telegram cannot see it.
 */
internal object SecuredNotifier {

    private const val TAG = "encrogram_secured"
    private const val GROUP_ID = "encrogram_secured"
    const val MESSAGES_CHANNEL = "encrogram_secured_messages"
    const val SERVICE_CHANNEL = "encrogram_secured_service"

    private fun manager(context: Context) = context.getSystemService(NotificationManager::class.java)

    @Volatile private var channelsReady = false

    /** Once per process (A9): channels survive until the app is cleared, and re-creating them is an IPC per message. */
    fun ensureChannels(context: Context) {
        if (channelsReady) return
        val nm = manager(context)
        nm.createNotificationChannelGroup(NotificationChannelGroup(GROUP_ID, NotificationText.GROUP_NAME))
        nm.createNotificationChannel(
            NotificationChannel(MESSAGES_CHANNEL, NotificationText.MESSAGES_CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH)
                .apply { group = GROUP_ID },
        )
        nm.createNotificationChannel(
            NotificationChannel(SERVICE_CHANNEL, NotificationText.SERVICE_CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW).apply {
                group = GROUP_ID
                setShowBadge(false)
            },
        )
        channelsReady = true
    }

    private fun tap(context: Context, config: NotificationConfig, chatId: Long?, requestCode: Int): PendingIntent =
        PendingIntent.getActivity(
            context, requestCode,
            config.openIntent(chatId).putExtra(SecuredBackground.EXTRA_OPEN_TOKEN, BackgroundState.openToken(context)),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /** Silent, ongoing, no counts or names. "Hide" opens the channel's system settings (SimpleX's pattern). */
    fun serviceNotification(context: Context, config: NotificationConfig): Notification {
        serviceNote?.let { return it }
        return buildServiceNotification(context, config).also { serviceNote = it }
    }

    @Volatile private var serviceNote: Notification? = null

    /**
     * A bare service notification for the case with no [NotificationConfig]: Android needs startForeground before the
     * service may stop (A16), and with no config there is no icon or tap target to show. No text beyond the service title.
     */
    fun bareServiceNotification(context: Context): Notification {
        ensureChannels(context)
        return NotificationCompat.Builder(context, SERVICE_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)   // monochrome: an adaptive launcher icon can crash SystemUI on 8.0
            .setContentTitle(NotificationText.SERVICE_TITLE)
            .setSilent(true)
            .build()
    }

    private fun buildServiceNotification(context: Context, config: NotificationConfig): Notification {
        ensureChannels(context)
        val hide = PendingIntent.getActivity(
            context, 0,
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, SERVICE_CHANNEL)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(context, SERVICE_CHANNEL)
            .setSmallIcon(config.smallIconRes)
            .setColor(config.accentColor)
            .setContentTitle(NotificationText.SERVICE_TITLE)
            .setContentText(NotificationText.SERVICE_TEXT)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(tap(context, config, null, NotificationText.SERVICE_ID))
            .addAction(0, NotificationText.HIDE_ACTION, hide)
            .build()
    }

    private val unread = UnreadTracker()
    private val burst = NotifyBurst()
    private val main = Handler(Looper.getMainLooper())
    private var pendingFlush: Runnable? = null
    /** Android lists a new notification a moment after notify(): "not shown" just after a post is not a swipe. */
    private var lastPostMs = 0L
    private const val SHOW_GRACE_MS = 2_000L

    private fun swipedAway(context: Context) =
        android.os.SystemClock.elapsedRealtime() - lastPostMs > SHOW_GRACE_MS && !isShown(context)

    private fun cancelBurst() {
        burst.cancel()
        pendingFlush?.let { main.removeCallbacks(it) }
        pendingFlush = null
    }

    /**
     * One more unseen incoming message in [chatId]. Counts at once; the one combined notification is posted on the main
     * thread once per burst, [NotifyBurst.WINDOW_MS] after the first message, alerting once (AR4).
     */
    fun onIncoming(context: Context, config: NotificationConfig, chatId: Long) = arrived(context, config) { unread.add(chatId) }

    /** A new contact request (D12), [requestId] as the engine lists it: counted and posted like a message, in the same notification. */
    fun onContactRequest(context: Context, config: NotificationConfig, requestId: Long) =
        arrived(context, config) { unread.addRequest(requestId) }

    /** Something new to count ([count]), then the burst's one post. Main thread. */
    private fun arrived(context: Context, config: NotificationConfig, count: () -> Unit) {
        try {
            // Swiped away (or cancelled by the system): start counting again instead of resurrecting old counts.
            // Not while a burst is waiting: its own count has not been posted yet.
            if (!burst.isPending() && swipedAway(context)) unread.clearAll()
            count()
            if (burst.onMessage()) {
                val app = context.applicationContext
                val r = Runnable { pendingFlush = null; flushBurst(app, config) }
                pendingFlush = r
                main.postDelayed(r, NotifyBurst.WINDOW_MS)
            }
        } catch (t: Throwable) {
            SecuredLog.crash(SecuredLog.Ev.BG_NOTIFY_FAILED, t)
        }
    }

    private fun flushBurst(context: Context, config: NotificationConfig) {
        try {
            if (burst.flush() && !unread.isEmpty()) post(context, config, alert = true)
        } catch (t: Throwable) {
            SecuredLog.crash(SecuredLog.Ev.BG_NOTIFY_FAILED, t)
        }
    }

    private fun post(context: Context, config: NotificationConfig, alert: Boolean) {
        val publicVersion = NotificationCompat.Builder(context, MESSAGES_CHANNEL)
            .setSmallIcon(config.smallIconRes)
            .setColor(config.accentColor)
            .setContentTitle(NotificationText.TITLE)
            .setContentText(unread.publicText())
            .build()
        val message = NotificationCompat.Builder(context, MESSAGES_CHANNEL)
            .setSmallIcon(config.smallIconRes)
            .setColor(config.accentColor)
            .setContentTitle(NotificationText.TITLE)
            .setContentText(unread.text())
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setOnlyAlertOnce(!alert)
            .setAutoCancel(true)
            .setContentIntent(tap(context, config, unread.singleChat(), NotificationText.MESSAGES_ID))
            .build()
        NotificationManagerCompat.from(context).notify(TAG, NotificationText.MESSAGES_ID, message)
        lastPostMs = android.os.SystemClock.elapsedRealtime()
    }

    /** The user has seen [chatId]: drop its share; cancels the notification when nothing unseen is left. */
    fun clear(context: Context, config: NotificationConfig?, chatId: Long) {
        unread.clear(chatId)
        lessUnseen(context, config)
    }

    /**
     * The engine's requests changed (D12): a counted request no longer in [waiting] was accepted or rejected, so it drops
     * out like a seen chat. Nothing happens when every counted request still waits.
     */
    fun onRequestsChanged(context: Context, config: NotificationConfig?, waiting: Set<Long>) {
        if (unread.retainRequests(waiting)) lessUnseen(context, config)
    }

    /** Something left the counts: repost the rest quietly, or cancel when nothing unseen is left. Main thread. */
    private fun lessUnseen(context: Context, config: NotificationConfig?) {
        try {
            if (burst.isPending()) {
                // Not posted yet, so "not shown" says nothing about a swipe: the pending burst posts the rest.
                if (!unread.isEmpty()) return
                cancelBurst()
            }
            if (swipedAway(context)) unread.clearAll()  // swiped away: never bring it back
            if (unread.isEmpty() || config == null) cancel(context)
            else post(context, config, alert = false)
        } catch (t: Throwable) {
            SecuredLog.crash(SecuredLog.Ev.BG_NOTIFY_FAILED, t)
        }
    }

    /** The user opened the Secured list: everything counts as seen. */
    fun clearAll(context: Context) {
        // Reset calls this on the engine thread; the burst state lives on main.
        if (Looper.myLooper() != Looper.getMainLooper()) {
            val app = context.applicationContext
            main.post { clearAll(app) }
            return
        }
        try {
            unread.clearAll()
            cancelBurst()
            cancel(context)
        } catch (t: Throwable) {
            SecuredLog.crash(SecuredLog.Ev.BG_NOTIFY_FAILED, t)
        }
    }

    private fun cancel(context: Context) = manager(context).cancel(TAG, NotificationText.MESSAGES_ID)

    private fun isShown(context: Context) =
        manager(context).activeNotifications.any { it.tag == TAG && it.id == NotificationText.MESSAGES_ID }
}
