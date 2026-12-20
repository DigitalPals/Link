package nl.digitalpals.link.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.os.PowerManager
import android.provider.ContactsContract
import android.provider.Settings
import android.telecom.TelecomManager
import androidx.core.content.ContextCompat
import androidx.core.net.toUri

/** What the permissions step and the Settings rows read from the system (design README section 9). */
object SystemAccess {
    fun runtimePermission(item: PermissionItem): String? = when (item) {
        PermissionItem.NOTIFICATIONS -> Manifest.permission.POST_NOTIFICATIONS
        PermissionItem.MICROPHONE -> Manifest.permission.RECORD_AUDIO
        PermissionItem.NEARBY -> Manifest.permission.BLUETOOTH_CONNECT
        PermissionItem.CONTACTS -> Manifest.permission.READ_CONTACTS
        PermissionItem.FULL_SCREEN, PermissionItem.BATTERY -> null
    }

    fun has(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    fun canUseFullScreenIntent(context: Context): Boolean =
        context.getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() ?: false

    fun batteryUnrestricted(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) ?: false

    fun granted(context: Context): Set<PermissionItem> = PermissionItem.entries.filterTo(mutableSetOf()) { item ->
        when (item) {
            PermissionItem.FULL_SCREEN -> canUseFullScreenIntent(context)
            PermissionItem.BATTERY -> batteryUnrestricted(context)
            else -> has(context, runtimePermission(item)!!)
        }
    }

    /** The system screen for the special permissions, and the app's own page for denied runtime ones. */
    @SuppressLint("BatteryLife") // Private app; reliable wake-ups on Samsung need it (README section 9).
    fun settingsIntent(context: Context, item: PermissionItem): Intent {
        val pkg = ("package:" + context.packageName).toUri()
        return when (item) {
            PermissionItem.FULL_SCREEN -> Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, pkg)
            PermissionItem.BATTERY -> Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg)
            else -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)
        }
    }

    /**
     * “Use Phone app” (112, 0900 and the like): ACTION_DIAL for the phone's own
     * dialer, never Link, which handles `tel:` too. First the default dialer
     * when there is one and it isn't Link; then a chooser without Link. Try
     * them in order until one starts.
     */
    fun phoneAppIntents(context: Context, number: String): List<Intent> {
        val dial = Intent(Intent.ACTION_DIAL, ("tel:" + Uri.encode(number)).toUri())
        val dialer = runCatching { context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage }.getOrNull()
        val direct = dialer?.takeIf { it.isNotBlank() && it != context.packageName }?.let { Intent(dial).setPackage(it) }
        val chooser = Intent.createChooser(dial, null)
            .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(context, MainActivity::class.java)))
        return listOfNotNull(direct, chooser)
    }

    /**
     * The phone's Contacts app, which does any writing: Link never writes contacts
     * (no WRITE_CONTACTS). A new contact with [number] filled in…
     */
    fun createContactIntent(number: String): Intent =
        Intent(Intent.ACTION_INSERT, ContactsContract.Contacts.CONTENT_URI)
            .putExtra(ContactsContract.Intents.Insert.PHONE, number)

    /** …[number] added to a contact the person picks there… */
    fun addToContactIntent(number: String): Intent =
        Intent(Intent.ACTION_INSERT_OR_EDIT)
            .setType(ContactsContract.Contacts.CONTENT_ITEM_TYPE)
            .putExtra(ContactsContract.Intents.Insert.PHONE, number)

    /** …or the contact itself, to edit (person page ⋮ › Edit in Contacts). */
    fun editContactIntent(contactId: Long, lookupKey: String?): Intent =
        Intent(Intent.ACTION_EDIT, ContactsContract.Contacts.getLookupUri(contactId, lookupKey))

    fun copy(context: Context, label: String, text: String) {
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    /**
     * Copies private text (a call's summary): marked sensitive, so Android doesn't show it in
     * its copy preview or keyboard suggestions (Android 13 and newer).
     */
    fun copySensitive(context: Context, label: String, text: String) {
        val clip = ClipData.newPlainText(label, text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        }
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
    }

    /** The system's share sheet for [text]. */
    /**
     * A reminder or event for the calendar app the owner picks (Link AI's summary actions): its editor
     * opens with [title], the times and, only when given, [notes]; nothing is saved without him.
     */
    fun calendarIntent(title: String, beginMs: Long, endMs: Long, notes: String?, chooserTitle: String): Intent {
        val insert = Intent(Intent.ACTION_INSERT)
            .setData(android.provider.CalendarContract.Events.CONTENT_URI)
            .putExtra(android.provider.CalendarContract.Events.TITLE, title)
            .putExtra(android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME, beginMs)
            .putExtra(android.provider.CalendarContract.EXTRA_EVENT_END_TIME, endMs)
        if (notes != null) insert.putExtra(android.provider.CalendarContract.Events.DESCRIPTION, notes)
        return Intent.createChooser(insert, chooserTitle)
    }

    fun shareText(text: String): Intent =
        Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null)

    fun paste(context: Context): String? =
        context.getSystemService(ClipboardManager::class.java)?.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(context)?.toString()
}
