package nl.digitalpals.link.ui

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.provider.ContactsContract
import android.telecom.TelecomManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** “Use Phone app” (112, 0900…) goes to the phone's own dialer, never back to Link, which handles `tel:` too. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SystemAccessTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    private fun dialer(pkg: String?) = shadowOf(context.getSystemService(TelecomManager::class.java)).setDefaultDialerPackage(pkg)

    private fun Intent.chooserTarget(): Intent = getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!

    @Test
    fun theDefaultDialerFirstThenAChooserWithoutLink() {
        dialer("com.samsung.android.dialer")
        val (direct, chooser) = SystemAccess.phoneAppIntents(context, "112")
        assertEquals(Intent.ACTION_DIAL, direct.action)
        assertEquals("tel:112", direct.dataString)
        assertEquals("com.samsung.android.dialer", direct.`package`)

        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        assertEquals("tel:112", chooser.chooserTarget().dataString)
        assertNull(chooser.chooserTarget().`package`)
        val excluded = chooser.getParcelableArrayExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, ComponentName::class.java)!!.toList()
        assertEquals(listOf(ComponentName(context, MainActivity::class.java)), excluded)
    }

    @Test
    fun noDialerOrLinkItselfLeavesOnlyTheChooser() {
        dialer(null)
        assertEquals(listOf(Intent.ACTION_CHOOSER), SystemAccess.phoneAppIntents(context, "112").map { it.action })
        dialer(context.packageName)
        assertEquals(listOf(Intent.ACTION_CHOOSER), SystemAccess.phoneAppIntents(context, "+31900123456").map { it.action })
        assertEquals("tel:%2B31900123456", SystemAccess.phoneAppIntents(context, "+31900123456").single().chooserTarget().dataString)
    }

    /** Made-up number. Link hands the number to the Contacts app; it never writes contacts itself. */
    @Test
    fun contactIntentsCarryTheNumberToTheContactsApp() {
        val create = SystemAccess.createContactIntent("+31612345678")
        assertEquals(Intent.ACTION_INSERT, create.action)
        assertEquals(ContactsContract.Contacts.CONTENT_URI, create.data)
        assertEquals("+31612345678", create.getStringExtra(ContactsContract.Intents.Insert.PHONE))

        val add = SystemAccess.addToContactIntent("+31612345678")
        assertEquals(Intent.ACTION_INSERT_OR_EDIT, add.action)
        assertEquals(ContactsContract.Contacts.CONTENT_ITEM_TYPE, add.type)
        assertEquals("+31612345678", add.getStringExtra(ContactsContract.Intents.Insert.PHONE))

        val edit = SystemAccess.editContactIntent(7, "abc")
        assertEquals(Intent.ACTION_EDIT, edit.action)
        assertEquals(ContactsContract.Contacts.getLookupUri(7, "abc"), edit.data)
    }

    /**
     * Link AI's Calendar and Reminder: always Android's chooser, so the app is picked by hand and
     * shows its own editor; the notes only when the summary was added to this draft.
     */
    @Test
    fun calendarHandOffGoesThroughTheChooserWithNotesOnlyWhenAdded() {
        val zone = java.time.ZoneId.of("Europe/Amsterdam")
        val now = java.time.ZonedDateTime.of(2026, 12, 16, 15, 0, 0, 0, zone)
        val summary = "Afspraak bij de tandarts op 18 maart 2030 om 14:30."
        val draft = nl.digitalpals.link.domain.SummaryActionRules.draft(nl.digitalpals.link.domain.SummaryActionRules.Kind.EVENT, "Anna de Vries", now, summary)
        val (begin, end) = nl.digitalpals.link.domain.SummaryActionRules.times(draft, zone)
        val plain = SystemAccess.calendarIntent(draft.title, begin, end, nl.digitalpals.link.domain.SummaryActionRules.notes(draft, summary), "New calendar event")
        assertEquals(Intent.ACTION_CHOOSER, plain.action)
        val insert = plain.chooserTarget()
        assertEquals(Intent.ACTION_INSERT, insert.action)
        assertNull(insert.`package`)
        assertEquals("Anna de Vries", insert.getStringExtra(android.provider.CalendarContract.Events.TITLE))
        assertNull(insert.getStringExtra(android.provider.CalendarContract.Events.DESCRIPTION))
        assertEquals(java.time.ZonedDateTime.of(2030, 3, 18, 14, 30, 0, 0, zone).toInstant().toEpochMilli(), insert.getLongExtra(android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME, 0))
        val added = draft.copy(includeSummary = true)
        val withNotes = SystemAccess.calendarIntent(added.title, begin, end, nl.digitalpals.link.domain.SummaryActionRules.notes(added, summary), "New calendar event")
        assertEquals(summary, withNotes.chooserTarget().getStringExtra(android.provider.CalendarContract.Events.DESCRIPTION))
    }
}
