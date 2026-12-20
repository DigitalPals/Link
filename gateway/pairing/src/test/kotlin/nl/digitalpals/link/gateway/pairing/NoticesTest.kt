package nl.digitalpals.link.gateway.pairing

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NoticesTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val manager get() = checkNotNull(app.getSystemService(NotificationManager::class.java))
    private fun posted() = shadowOf(manager).allNotifications

    @Test fun nothingWithoutNotificationPermission() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        Notices.closed(app)
        Notices.remember(app, true)
        StartAtBoot().handle(app) { null.also { Notices.remember(app, true) } }
        StartAtBoot().handle(app) { error("unreadable") }
        assertTrue(posted().isEmpty())
    }

    @Test fun oneNoticeReplacedInPlaceWithFixedPublicText() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        Notices.closed(app)
        Notices.restarted(app)
        val notice = posted().single()
        assertEquals(app.getString(R.string.nt_title), notice.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(app.getString(R.string.nt_restart), notice.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(Notification.VISIBILITY_PUBLIC, notice.visibility)
        assertTrue(notice.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        // A tap opens Status on the screen, with no data or extras.
        shadowOf(checkNotNull(notice.contentIntent)).savedIntent.let {
            assertEquals(PairingActivity::class.java.name, it.component?.className)
            assertEquals(Notices.OPEN_STATUS, it.action)
            assertNull(it.data)
            assertNull(it.extras)
            assertTrue(it.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        }
        val channel = checkNotNull(manager.getNotificationChannel(Notices.CHANNEL))
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, channel.importance)
        assertEquals(app.getString(R.string.ch_name), channel.name)
        // The service's own notice: a quiet channel of its own.
        val running = checkNotNull(manager.getNotificationChannel(Notices.RUNNING))
        assertEquals(NotificationManager.IMPORTANCE_LOW, running.importance)
        assertEquals(app.getString(R.string.ch_running), running.name)
        assertNull(running.sound)
        assertFalse(running.shouldVibrate())
        Notices.closed(app)
        posted().single().let {
            assertEquals(app.getString(R.string.nt_closed), it.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            assertEquals(app.getString(R.string.nt_open), it.actions.single().title)
        }
        Notices.clear(app)
        assertTrue(posted().isEmpty())
    }

    @Test fun restartNoticeOnlyWhenAPairingExists() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        Notices.remember(app, false)
        StartAtBoot().onReceive(app, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))
        SmsRuntime.receipts.submit {}.get(5, java.util.concurrent.TimeUnit.SECONDS)
        assertTrue(posted().isEmpty())
        Notices.remember(app, true)
        StartAtBoot().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        SmsRuntime.receipts.submit {}.get(5, java.util.concurrent.TimeUnit.SECONDS)
        assertTrue(posted().isEmpty())
        // Without Start by itself: today's restart notice, never the service.
        StartAtBoot().handle(app) { Fixtures.pairing() }
        assertEquals(app.getString(R.string.nt_restart),
            posted().single().extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertNull(shadowOf(app).nextStartedService)
        assertTrue(Notices.pairingExists(app))
        Notices.remember(app, false)
        assertFalse(Notices.pairingExists(app))
    }
}
