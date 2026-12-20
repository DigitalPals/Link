package nl.digitalpals.link.gateway.pairing

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Notices drawn with Android's own notification layout, as the shade shows them expanded. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class NoticePicturesTest {
    private fun View.all(): List<View> = listOf(this) + if (this is ViewGroup)
        (0 until childCount).flatMap { getChildAt(it).all() } else emptyList()

    private fun pictures(night: Boolean) {
        if (night) RuntimeEnvironment.setQualifiers("+night")
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val app = RuntimeEnvironment.getApplication()
        // The header shows the app's name, as the installed app has it.
        listOf(app.applicationInfo, activity.applicationInfo).forEach { it.nonLocalizedLabel = "Link Gateway" }
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = checkNotNull(app.getSystemService(NotificationManager::class.java))
        for ((name, post, words) in listOf(
            Triple("notice-monitor", {
                manager.notify(Notices.ID, Notices.monitor(app, Running.checking))
            }, R.string.nt_checking),
            Triple("notice-whombat", {
                manager.notify(Notices.ID, Notices.monitor(app, Running.whombat))
            }, R.string.nt_whombat),
            Triple("notice-whombat-pending", {
                manager.notify(Notices.ID, Notices.monitor(app, Running.whombatPending))
            }, R.string.nt_whombat_pending),
            Triple("notice-before-unlock", {
                manager.notify(Notices.ID, Notices.monitor(app, Running.beforeUnlock))
            }, R.string.nt_before_unlock),
            Triple("notice-needs-you", {
                manager.notify(Notices.ID, Notices.monitor(app, Running.needsYou))
            }, R.string.nt_check),
            Triple("notice-before-unlock-starting", {
                manager.notify(Notices.ID, Notices.monitor(app, Running.beforeUnlockStarting))
            }, R.string.nt_before_unlock_starting),
            Triple("notice-before-unlock-helper", {
                manager.notify(Notices.ID, Notices.monitor(app, Running.beforeUnlockHelper))
            }, R.string.nt_before_unlock_helper),
            Triple("notice-power-hot", {
                manager.notify(Notices.ID, Notices.monitor(app, Running.powerHot))
            }, R.string.nt_power_hot),
            Triple("notice-power-unplugged", {
                manager.notify(Notices.ID, Notices.monitor(app, Running.powerUnplugged))
            }, R.string.nt_power_unplugged),
            Triple("notice-restart", { Notices.restarted(app) }, R.string.nt_restart),
            Triple("notice-closed", { Notices.closed(app) }, R.string.nt_closed),
            Triple("notice-pair-again", { Notices.pairAgain(app) }, R.string.nt_pair_again),
        )) {
            post()
            val notice = shadowOf(manager).allNotifications.single()
            val p = Palette.of(activity)
            val card = FrameLayout(activity).apply {
                background = Kit(activity, p).shape(p.highest, 24f)
                setPadding(0, 24, 0, 24)
            }
            val template = Notification.Builder.recoverBuilder(activity, notice).createBigContentView()
            card.addView(template.apply(activity, card))
            val texts = card.all().filterIsInstance<TextView>().map { it.text.toString() }
            val title = when (name) {
                "notice-whombat", "notice-whombat-pending" -> R.string.nt_running
                "notice-monitor", "notice-before-unlock", "notice-before-unlock-starting" -> R.string.nt_running
                "notice-needs-you", "notice-before-unlock-helper", "notice-power-hot", "notice-power-unplugged" -> R.string.nt_needs_you
                else -> R.string.nt_title
            }
            assertTrue(texts.toString(), texts.contains(activity.getString(title)))
            assertTrue(texts.toString(), texts.contains("Link Gateway"))
            assertTrue(texts.toString(), texts.any { it.contains(activity.getString(words)) })
            val dir = System.getProperty("gateway.shots") ?: continue
            val frame = FrameLayout(activity).apply {
                setBackgroundColor(p.surface)
                setPadding(48, 160, 48, 0)
                addView(card, FrameLayout.LayoutParams(-1, -2))
            }
            frame.measure(View.MeasureSpec.makeMeasureSpec(W, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(H, View.MeasureSpec.EXACTLY))
            frame.layout(0, 0, W, H)
            val bitmap = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
            frame.draw(Canvas(bitmap))
            val theme = if (night) "dark" else "light"
            File(dir, "$name-$theme.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }

    @Test fun lightNotices() = pictures(night = false)

    @Test fun darkNotices() = pictures(night = true)

    private companion object {
        const val W = 1236
        const val H = 2676
    }
}
