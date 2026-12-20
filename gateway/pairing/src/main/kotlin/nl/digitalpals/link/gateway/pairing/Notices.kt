package nl.digitalpals.link.gateway.pairing

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon

/** What the ongoing notice of the background service says (design 5.6). */
internal enum class Running(val title: Int, val text: Int, val quiet: Boolean = true) {
    checking(R.string.nt_running, R.string.nt_checking),
    /** Before the first unlock with root: calls work. */
    beforeUnlock(R.string.nt_running, R.string.nt_before_unlock),
    /** Before the first unlock with Shizuku: nothing until someone unlocks and starts it. */
    beforeUnlockShizuku(R.string.nt_running, R.string.nt_before_unlock_shizuku),
    /** Before the first unlock with calls off at Link. */
    beforeUnlockTexts(R.string.nt_running, R.string.nt_before_unlock_texts),
    /** Before the first unlock with root: the call helper is still starting, within [RecoveryService.STARTING_MILLIS]. */
    beforeUnlockStarting(R.string.nt_running, R.string.nt_before_unlock_starting),
    /** Before the first unlock: root didn't start the call helper. Calls wait for the owner's Ask again. */
    beforeUnlockHelper(R.string.nt_needs_you, R.string.nt_before_unlock_helper, quiet = false),
    /** After the first unlock: root didn't start the call helper, and Shizuku doesn't carry calls instead. */
    helperFailed(R.string.nt_needs_you, R.string.nt_helper_failed, quiet = false),
    working(R.string.nt_running, R.string.nt_working),
    /** Too hot for 5 minutes, on battery for a minute, or losing charge on power: on the status channel. */
    powerHot(R.string.nt_needs_you, R.string.nt_power_hot, quiet = false),
    powerUnplugged(R.string.nt_needs_you, R.string.nt_power_unplugged, quiet = false),
    powerDraining(R.string.nt_needs_you, R.string.nt_power_draining, quiet = false),
    offAtLink(R.string.nt_running, R.string.nt_off_at_link),
    waiting(R.string.nt_running, R.string.nt_wait),
    /** A kept pairing waits for the first unlock before it can be read. */
    locked(R.string.nt_running, R.string.nt_unlock),
    /** Something needs the owner: on the status channel, so it can make a sound. */
    needsYou(R.string.nt_needs_you, R.string.nt_check, quiet = false),
    /** Only Whombat over USB keeps it running: no Link pairing that works. Fixed words only. */
    whombat(R.string.nt_running, R.string.nt_whombat),
    whombatPending(R.string.nt_running, R.string.nt_whombat_pending),
}

/**
 * Fixed public text only, including the ongoing notice Android requires for the
 * background service. Two channels: “Link Gateway running”, low and silent, for that
 * notice, and “Link Gateway status” for what needs the owner. Paused reminders
 * require notification permission.
 */
internal object Notices {
    const val CHANNEL = "status"
    const val RUNNING = "running"
    const val ID = 1
    /** Apart from [ID] and the service's notice (2), so an update never hides another notice. */
    const val UPDATE_ID = 3
    /** The notice's only instruction to the screen: open Status. */
    const val OPEN_STATUS = "nl.digitalpals.link.gateway.action.STATUS"
    private const val PREFS = "boot"
    private const val FLAG = "pairing_exists"

    private fun manager(context: Context) = context.getSystemService(NotificationManager::class.java)

    fun channel(context: Context) {
        manager(context)?.createNotificationChannels(listOf(
            NotificationChannel(CHANNEL, context.getString(R.string.ch_name), NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = context.getString(R.string.ch_text)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setShowBadge(false)
            },
            NotificationChannel(RUNNING, context.getString(R.string.ch_running), NotificationManager.IMPORTANCE_LOW).apply {
                description = context.getString(R.string.ch_running_text)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            },
        ))
    }

    fun allowed(context: Context) =
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED &&
            manager(context)?.areNotificationsEnabled() == true

    /** After a restart without Start by itself, until Link Gateway opens. */
    fun restarted(context: Context) = post(context, R.string.nt_restart, action = false)

    /** Link Gateway closed while a route is on at Link and no call is active. */
    fun closed(context: Context) = post(context, R.string.nt_closed, action = true)

    /** This reminder has its own ID apart from the foreground service that is stopping. */
    fun pairAgain(context: Context) = post(context, R.string.nt_pair_again, action = true)

    fun clear(context: Context) {
        manager(context)?.cancel(ID)
    }

    /** An update waits for the owner ([text]), on its own ID; null withdraws it. */
    fun update(context: Context, text: Int?) {
        if (text == null) manager(context)?.cancel(UPDATE_ID)
        else if (allowed(context)) manager(context)?.notify(UPDATE_ID, build(context, CHANNEL, R.string.nt_update_title, text, true, false))
    }

    private fun post(context: Context, text: Int, action: Boolean) {
        if (!allowed(context)) return
        manager(context)?.notify(ID, build(context, CHANNEL, R.string.nt_title, text, action, false))
    }

    fun monitor(context: Context, kind: Running) =
        build(context, if (kind.quiet) RUNNING else CHANNEL, kind.title, kind.text, !kind.quiet, true)

    private fun build(context: Context, channel: String, title: Int, text: Int, action: Boolean, ongoing: Boolean): Notification {
        channel(context)
        // Explicit and immutable. The screen reads only the action, never data or extras.
        val open = PendingIntent.getActivity(context, 0,
            Intent(context, PairingActivity::class.java).setAction(OPEN_STATUS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val words = context.getString(text)
        val notice = Notification.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_link)
            .setColor(Palette.light.primary)
            .setContentTitle(context.getString(title))
            .setContentText(words)
            .setStyle(Notification.BigTextStyle().bigText(words))
            .setContentIntent(open)
            .setAutoCancel(!ongoing)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_STATUS)
        if (action) {
            notice.addAction(Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_link),
                context.getString(R.string.nt_open), open).build())
        }
        return notice.build()
    }

    // Device-protected, so the boot receiver can read it before the first
    // unlock. It holds one switch and nothing about the pairing itself.
    private fun flags(context: Context) = Device.prefs(context, PREFS)

    fun remember(context: Context, exists: Boolean) {
        val flags = flags(context)
        if (flags.getBoolean(FLAG, false) != exists) flags.edit().putBoolean(FLAG, exists).apply()
    }

    fun pairingExists(context: Context) = flags(context).getBoolean(FLAG, false)
}

/**
 * The direct boot entry point, before the first unlock. With Start by itself on and a pairing
 * this Pixel can read, or Whombat over USB on, it starts the background service, so calls and
 * the box's USB connection come back without anyone touching the Pixel. Otherwise it posts
 * today's restart notice. It reads device-protected storage only.
 */
class StartAtBoot : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_LOCKED_BOOT_COMPLETED) return
        val app = context.applicationContext
        val link = Notices.pairingExists(app)
        if (!link && !whombatOptedIn(app)) return
        val result = goAsync()
        SmsRuntime.receipts.execute {
            try {
                handle(app, link) { SmsRuntime.pairing(app).read() }
            } finally { result?.finish() }
        }
    }

    /** [link]: a Link pairing may exist; [whombat]: Whombat over USB is on. */
    internal fun handle(app: Context, link: Boolean = true, whombat: Boolean = whombatOptedIn(app),
                        read: () -> nl.digitalpals.link.gateway.Pairing?) {
        val action = if (link) decide({ startByItself(app) }, read) else null
        if (action == BootAction.resume || startsForWhombat(app, whombat)) {
            if (action == BootAction.missing) Notices.remember(app, false)
            RecoveryService.start(app, BootLog.Trigger.locked_boot)
            return
        }
        when (action) {
            BootAction.missing -> Notices.remember(app, false)
            null -> {}
            else -> Notices.restarted(app)
        }
    }
}
