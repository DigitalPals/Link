package nl.digitalpals.link.ui

import androidx.compose.runtime.saveable.SaverScope
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import nl.digitalpals.link.api.HistoryEntry
import nl.digitalpals.link.api.RemoteParty
import nl.digitalpals.link.domain.AvatarSpec
import nl.digitalpals.link.domain.ContactLookup
import nl.digitalpals.link.domain.NumberRefusal
import nl.digitalpals.link.domain.WhatsAppPending
import nl.digitalpals.link.domain.WhatsAppView
import nl.digitalpals.link.store.WhatsAppSupport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What's open, the person page's state and Add favourite, from plain data (made-up names and numbers). */
class HomeRouteTest {
    @Test
    fun whatIsOpenSurvivesBeingSaved() {
        val stack = listOf(
            Opened.Person(1, "+31612345678"),
            Opened.Person(null, "+31687654321"),
            Opened.Person(7, null),
            Opened.Conversation("+31612345678"),
            Opened.Conversation("Odido | Info"),
            Opened.NewMessage,
            Opened.Keypad,
            Opened.Settings,
            Opened.Local.CONNECTION,
            Opened.Local.RINGING,
            Opened.Local.APP,
            Opened.Gateway,
            Opened.Status,
            Opened.QuietHours,
            Opened.Phones,
            Opened.Server,
            Opened.Assistant,
            Opened.Transcripts,
            Opened.Transcript("c-2158"),
            Opened.Vocabulary,
            Opened.EditFavourites,
            Opened.AddFavourite,
            Opened.EventLog,
            Opened.AppReleases,
            Opened.Backups,
            Opened.GatewayLogs,
            Opened.CallTiming,
            Opened.WaChat(WhatsAppFixtures.ANNA),
            Opened.WaNew("+31655443322", WhatsAppFixtures.ACCOUNT.linkedAt),
            Opened.WaPage,
        )
        assertEquals(stack, stack.map(Opened::encode).map(Opened::decode))
        assertNull(Opened.decode("something else"))
    }

    @Test
    fun aFirstMessageReopensOnlyWithItsAccount() {
        // Saved by the build before (no account): whose it was can't be told, so it stays closed.
        assertNull(Opened.decode("wn|+31655443322"))
        assertNull(Opened.decode("wn|+31655443322|"))
        assertNull(Opened.decode("wn|0655443322|2026-11-02T10:15:00Z"))
        assertNull(Opened.decode("wa|31655443322@s.whatsapp.net"))
    }

    @Test
    fun backClosesWhatsOpenThenTheSearchThenGoesToCalls() {
        // A search opened on Calls, then Messages: Back closes the search first, then goes to Calls.
        assertEquals(HomeBack.SEARCH, homeBack(null, searchOpen = true, twoPane = false, tab = HomeTab.MESSAGES))
        assertEquals(HomeBack.CALLS, homeBack(null, searchOpen = false, twoPane = false, tab = HomeTab.MESSAGES))
        assertNull(homeBack(null, searchOpen = false, twoPane = false, tab = HomeTab.CALLS))
        assertEquals(HomeBack.SEARCH, homeBack(null, searchOpen = true, twoPane = false, tab = HomeTab.CALLS))
        // What's open comes first, also unfolded with the search open beside it.
        assertEquals(HomeBack.PAGE, homeBack(Opened.Server, searchOpen = false, twoPane = false, tab = HomeTab.LINK))
        assertEquals(HomeBack.PAGE, homeBack(Opened.Conversation("+31612345678"), searchOpen = true, twoPane = true, tab = HomeTab.MESSAGES))
        // Unfolded, the rail stays where it is.
        assertNull(homeBack(null, searchOpen = false, twoPane = true, tab = HomeTab.CONTACTS))
    }

    @Test
    fun aPagesOverlayShowsAndClosesOnlyOnItsPage() {
        // A Remove gateway dialog left from the Gateway page, Phones' rename open on top.
        val asks = OverlayAsks(removeGateway = true, phoneAsk = true)
        assertEquals(HomeOverlay.PHONE_ASK, homeOverlay(asks, Opened.Phones))
        assertEquals(HomeOverlay.REMOVE_GATEWAY, homeOverlay(asks, Opened.Gateway))
        // Under another page it neither shows nor takes the long-press sheet's dismiss.
        assertNull(homeOverlay(OverlayAsks(removeGateway = true), Opened.Phones))
        assertEquals(HomeOverlay.SHEET, homeOverlay(OverlayAsks(removeGateway = true, restart = true, sheet = true), null))
        // Each page's own, on its page only.
        val pages = mapOf(
            OverlayAsks(gatewayCommand = true) to (Opened.Gateway to HomeOverlay.GATEWAY_COMMAND),
            OverlayAsks(restart = true) to (Opened.Server to HomeOverlay.RESTART),
            OverlayAsks(voices = true) to (Opened.Assistant to HomeOverlay.VOICES),
            OverlayAsks(quietTime = true) to (Opened.QuietHours to HomeOverlay.QUIET_TIME),
            OverlayAsks(phoneAsk = true) to (Opened.Phones to HomeOverlay.PHONE_ASK),
            OverlayAsks(transcriptEdit = true) to (Opened.Transcript("c-2158") to HomeOverlay.TRANSCRIPT_EDIT),
        )
        for ((ask, onPage) in pages) {
            val (page, overlay) = onPage
            assertEquals(overlay, homeOverlay(ask, page))
            assertNull(homeOverlay(ask, Opened.Status))
            assertNull(homeOverlay(ask, null))
        }
        assertEquals(HomeOverlay.TILE_EDITOR, homeOverlay(OverlayAsks(tileEditor = true), Opened.Local.APP))
        assertNull(homeOverlay(OverlayAsks(tileEditor = true), null))
        // App-wide dialogs come first, whatever the page.
        assertEquals(HomeOverlay.DIALOG, homeOverlay(OverlayAsks(dialog = true, update = true, phoneAsk = true), Opened.Phones))
        assertEquals(HomeOverlay.UPDATE, homeOverlay(OverlayAsks(update = true, phoneAsk = true), Opened.Phones))
        assertNull(homeOverlay(OverlayAsks(), Opened.Phones))
    }

    @Test
    fun settingsBackAndSectionChangesKeepTheOriginButDropPrivatePages() {
        val chat = Opened.Conversation("example")
        val directory = settingsStack(listOf(chat), null)
        val phones = settingsStack(directory, Opened.Phones)
        val server = settingsStack(phones, Opened.Server)
        assertEquals(listOf(chat, Opened.Settings, Opened.Server), server)
        assertEquals(server, popPage(server + Opened.Backups, twoPane = true))
        assertEquals(listOf(chat), popPage(server, twoPane = true))
        assertEquals(directory, popPage(server, twoPane = false))
        assertEquals(listOf(chat), popPage(directory, twoPane = false))
        assertEquals(listOf(chat, Opened.Settings, Opened.Local.APP), settingsStack(server + Opened.Backups, Opened.Local.APP))
        assertEquals(listOf(Opened.Settings, Opened.Ai), settingsStack(emptyList(), Opened.Ai))
        assertNull(homeOverlay(OverlayAsks(suggest = true), Opened.WaPage))
        assertEquals(HomeOverlay.SUGGEST, homeOverlay(OverlayAsks(suggest = true), Opened.Local.APP))
    }

    @Test
    fun oldSettingsAndPhoneLinksRestoreTheDirectory() {
        // A stack saved by the old app (Settings, then its Gateway page) still opens.
        assertEquals(Opened.Settings, Opened.decode("h"))
        assertEquals(listOf(Opened.Settings, Opened.Gateway), Opened.SAVER.restore(arrayListOf("s", "g")))
    }

    @Test
    fun aPersonIsTheSamePageWhicheverWayItWasOpened() {
        assertTrue(samePerson(Opened.Person(1, "+31612345678"), Opened.Person(1, "+31107654321")))
        assertFalse(samePerson(Opened.Person(1, null), Opened.Person(2, null)))
        assertTrue(samePerson(Opened.Person(null, "06 8765 4321"), Opened.Person(null, "+31687654321")))
        assertFalse(samePerson(Opened.Person(1, "+31612345678"), Opened.Person(null, "+31612345678")))
    }

    @Test
    fun aContactsPageActsOnItsDefaultNumber() {
        val anna = UiFixtures.person()
        assertEquals("Anna de Vries", anna.title)
        assertTrue(anna.contact)
        assertEquals("+31612345678", anna.number)
        assertTrue(anna.callable)
        assertTrue(anna.favourite)
        assertEquals(listOf("06 1234 5678", "010 765 4321"), anna.numbers.map { it.display })
        assertEquals(listOf("Mobile", "Work"), anna.numbers.map { it.label })
        assertTrue(anna.numbers.all { it.favourite && it.callable })
        assertNull(anna.refusal)
        // Her calls and texts on both numbers, from both phones.
        assertTrue(anna.timeline.isNotEmpty())
        assertFalse(anna.hasMore)
    }

    @Test
    fun aNumbersPageAndAContactLinkCantCall() {
        val stranger = UiFixtures.person(contactId = null, number = "+31687654321")
        assertEquals("06 8765 4321", stranger.title)
        assertEquals("Mobile", stranger.subtitle)
        assertFalse(stranger.contact)
        assertEquals(AvatarSpec.NUMBER, stranger.avatar)
        assertTrue(stranger.favourite)
        assertEquals(listOf("“Is the bike still for sale?”"), stranger.timeline.map { it.title })

        val mila = UiFixtures.person(contactId = 8)
        assertFalse(mila.callable)
        assertEquals(NumberRefusal.INTERNATIONAL, mila.refusal)
        assertFalse(mila.numbers.single().callable)

        // A contact gone from the address book falls back to the number it was opened with.
        val gone = personState(
            Opened.Person(99, "+31612345678"), null, UiFixtures.FAVOURITES, true, emptyList(), emptyList(),
            UiFixtures.SELF, UiFixtures.ZONE, UiFixtures.TODAY, all = false, compact = false,
        )!!
        assertEquals("06 1234 5678", gone.title)
        assertNull(personState(Opened.Person(99, null), null, emptyList(), true, emptyList(), emptyList(), null, UiFixtures.ZONE, UiFixtures.TODAY, false, false))
    }

    @Test
    fun twentyCallsThenShowAll() {
        val calls = (0 until 25).map { i ->
            HistoryEntry(
                "c$i", "inbound", "missed", "caller_cancelled", "cleared", null, RemoteParty("+31687654321", "allowed"),
                Instant.parse("2026-12-10T10:00:00Z").minusSeconds(i * 600L).toString(), null,
                Instant.parse("2026-12-10T10:00:30Z").minusSeconds(i * 600L).toString(),
            )
        }
        fun page(all: Boolean) = personState(
            Opened.Person(null, "+31687654321"), null, emptyList(), true, calls, emptyList(),
            UiFixtures.SELF, UiFixtures.ZONE, UiFixtures.TODAY, all, compact = false,
        )!!
        assertEquals(20, page(false).timeline.size)
        assertTrue(page(false).hasMore)
        assertEquals(25, page(true).timeline.size)
        assertFalse(page(true).hasMore)
    }

    @Test
    fun addFavouriteSuggestsThenListsEveryNumber() {
        val all = UiFixtures.addFavourite()
        assertEquals(listOf("+31302345678", "+31698765432"), all.suggested.map { it.number })
        assertEquals("030 234 5678 · 1 call this month", all.suggested[0].subtitle)
        assertEquals("Mobile · 1 call this month", all.suggested[1].subtitle)
        val anna = all.contacts.first { it.title == "Anna de Vries" }
        assertEquals(listOf("06 1234 5678", "010 765 4321"), anna.rows.map { it.title })
        assertEquals(listOf("Mobile", "Work"), anna.rows.map { it.subtitle })
        assertTrue(anna.rows.all { it.starred })
        // One number: the number and label under the name.
        assertEquals("06 5544 3322 · Mobile", all.contacts.first { it.title == "Brenda Kok" }.rows.single().subtitle)
        // Mila's number can't be starred.
        assertFalse(all.contacts.first { it.title == "Mila de Boer" }.rows.single().callable)
        assertNull(all.typed)
        assertFalse(all.full)
    }

    @Test
    fun addFavouriteFiltersAndOffersATypedNumber() {
        val eline = UiFixtures.addFavourite("eline")
        assertTrue(eline.suggested.isEmpty())
        assertEquals(listOf("Eline Brouwer"), eline.contacts.map { it.title })
        assertEquals(2, eline.contacts.single().rows.size)

        val typed = UiFixtures.addFavourite("06 1234 4321")
        assertTrue(typed.contacts.isEmpty())
        assertEquals("+31612344321", typed.typed?.number)
        assertFalse(typed.typed!!.starred)
        // A contact's number typed in full shows under the contact, not twice.
        assertNull(UiFixtures.addFavourite("0612884410").typed)
        assertNull(UiFixtures.addFavourite("112").typed)
    }

    // ---- New message's two lanes (made-up numbers) ----

    private val anna = "+31612345678"
    private val bob = "+31687654321"

    @Test
    fun newMessageKeepsEachLanesRecipientAndTheTextsDraftWithItsOwn() {
        val parked = mutableListOf<Pair<String, String>>()
        val park = { peer: String, text: String -> parked += peer to text }
        var d = NewMessageDraft().typed(MessageLane.TEXTS, "06 12345678").copy(text = "Only for Anna")

        // Toggling shows WhatsApp's own recipient; typing there leaves Texts' recipient and draft alone.
        d = d.copy(lane = MessageLane.WHATSAPP)
        assertEquals("", d.to(MessageLane.WHATSAPP))
        d = d.typed(MessageLane.WHATSAPP, "06 87654321")
        assertEquals("06 12345678", d.to(MessageLane.TEXTS))
        assertEquals("Only for Anna", d.text)

        // Found on WhatsApp: only WhatsApp's recipient goes; back on Texts, Anna's draft is still Anna's.
        val found = d.lookedUp()
        assertEquals("", found.waTo)
        assertEquals("06 12345678", found.copy(lane = MessageLane.TEXTS).to(MessageLane.TEXTS))
        assertEquals("Only for Anna", found.text)

        // “Send a text instead” for Bob: Anna's draft goes to her own conversation, Bob's starts empty.
        val instead = d.copy(lane = MessageLane.TEXTS).textTo(d.waTo, park)
        assertEquals(listOf(anna to "Only for Anna"), parked)
        assertEquals("06 87654321", instead.textsTo)
        assertEquals("", instead.text)
        assertEquals(MessageLane.TEXTS, instead.lane)
    }

    @Test
    fun aPickedRecipientKeepsADraftOnlyWhenItWasNobodysOrTheirs() {
        val parked = mutableListOf<Pair<String, String>>()
        val park = { peer: String, text: String -> parked += peer to text }
        // Typed part of a number, then picked the suggestion: the text stays.
        assertEquals("Hi", NewMessageDraft(textsTo = "0612", text = "Hi").textTo("06 12345678", park).text)
        // No recipient yet: the text stays.
        assertEquals("Hi", NewMessageDraft(text = "Hi").textTo("06 12345678", park).text)
        // The same person written another way: the text stays.
        assertEquals("Hi", NewMessageDraft(textsTo = anna, text = "Hi").textTo("06 12345678", park).text)
        assertTrue(parked.isEmpty())
        // Another person: it goes to the first one's conversation.
        val other = NewMessageDraft(textsTo = anna, text = "Hi").textTo(bob, park)
        assertEquals("", other.text)
        assertEquals(bob, other.textsTo)
        assertEquals(listOf(anna to "Hi"), parked)
        // Nothing written: nothing to keep.
        assertEquals(bob, NewMessageDraft(textsTo = anna).textTo(bob, park).textsTo)
        assertEquals(1, parked.size)
    }

    @Test
    fun aSentTextClearsOnlyTextsAndNewMessageSurvivesBeingSaved() {
        val d = NewMessageDraft(MessageLane.WHATSAPP, textsTo = anna, text = "Hi", waTo = bob)
        assertEquals(NewMessageDraft(MessageLane.WHATSAPP, waTo = bob), d.sent())
        val saved = with(NewMessageDraft.Saver) { SaverScope { true }.save(d) }!!
        assertEquals(d, NewMessageDraft.Saver.restore(saved))
        assertEquals("no draft text in logs", false, d.toString().contains("Hi"))
    }

    // ---- WhatsApp: first messages and what an account change ends (made-up people) ----

    private val zone = ZoneId.of("Europe/Amsterdam")
    private val brenda = "+31655443322"
    private val linkedAt = WhatsAppFixtures.ACCOUNT.linkedAt
    private val firstSend = WhatsAppPending("2d1e6f74-83b2-4e5e-9f50-4b3d8c9eafb2", null, brenda, "Are you free for coffee on Saturday?", WhatsAppFixtures.NOW.minusSeconds(600), WhatsAppPending.State.UNSURE, epoch = linkedAt)

    @Test
    fun anUnsureFirstMessageIsInTheLaneAndOpensAsItIs() {
        // After a relaunch, offline: the chats can't be read, the first message still shows.
        val s = WhatsAppFixtures.state(chats = emptyMap(), threads = emptyMap(), pending = listOf(firstSend), offline = true).copy(chatsLoaded = false)
        val ui = whatsAppInboxUi(s, UiFixtures.BOOK, WhatsAppFixtures.NOW, zone, UiFixtures.TODAY, WhatsAppView.firstKey(brenda), whatsAppAccount(null, s))
        val row = ui.rows.single()
        assertEquals("Brenda Kok", row.title)
        assertEquals(WhatsAppView.NOT_SURE, row.preview)
        assertFalse("the row shows, not a spinner", ui.loading)
        assertEquals(WhatsAppView.firstKey(brenda), ui.selected)
        // It opens its first message for this account: no chat id made up, no lookup, nothing sent.
        assertEquals(Opened.WaNew(brenda, linkedAt), whatsAppRowOpens(row, linkedAt))
        assertNull(whatsAppRowOpens(row, null))
        assertEquals(Opened.WaChat(WhatsAppFixtures.ANNA), whatsAppRowOpens(WhatsAppView.rows(WhatsAppFixtures.CHATS.values, UiFixtures.BOOK, emptyMap(), emptyList(), WhatsAppFixtures.NOW, zone, UiFixtures.TODAY).first(), linkedAt))
        // A paused phone, or no account held: no first messages.
        assertTrue(whatsAppInboxUi(s.copy(disabled = true), UiFixtures.BOOK, WhatsAppFixtures.NOW, zone, UiFixtures.TODAY, null, linkedAt).rows.isEmpty())
        assertTrue(whatsAppInboxUi(s, UiFixtures.BOOK, WhatsAppFixtures.NOW, zone, UiFixtures.TODAY, null, null).rows.isEmpty())
    }

    @Test
    fun whatsAppBelongsToOneAccountUntilAnotherOrNoneIsKnown() {
        val linked = WhatsAppFixtures.state()
        assertEquals(linkedAt, whatsAppAccount(null, linked))
        // Paused, offline or disconnected: the same account.
        assertEquals(linkedAt, whatsAppAccount(linkedAt, WhatsAppFixtures.state(status = WhatsAppFixtures.status(state = "paused"), offline = true)))
        // Can't be told: kept, never another one.
        assertEquals(linkedAt, whatsAppAccount(linkedAt, linked.copy(disabled = true, status = null)))
        assertEquals(linkedAt, whatsAppAccount(linkedAt, WhatsAppFixtures.state(status = WhatsAppFixtures.status(state = "unavailable", account = null))))
        // Linked again, unlinked, removed by WhatsApp, an older server or a sign-out.
        val relinked = WhatsAppFixtures.state(status = WhatsAppFixtures.status(account = WhatsAppFixtures.ACCOUNT.copy(linkedAt = "2026-12-12T09:00:00Z")))
        assertEquals("2026-12-12T09:00:00Z", whatsAppAccount(linkedAt, relinked))
        for (state in listOf("unlinked", "linking", "logged_out", "account_mismatch")) {
            assertNull(state, whatsAppAccount(linkedAt, WhatsAppFixtures.state(status = WhatsAppFixtures.status(state = state, account = null))))
        }
        assertNull(whatsAppAccount(linkedAt, linked.copy(support = WhatsAppSupport.ABSENT)))
        assertNull(whatsAppAccount(linkedAt, linked.copy(support = WhatsAppSupport.UNKNOWN)))
    }

    @Test
    fun anotherAccountClosesTheOldOnesChatsAndFirstMessages() {
        val stack = listOf(Opened.Conversation(brenda), Opened.WaChat(WhatsAppFixtures.ANNA), Opened.WaNew(brenda, linkedAt), Opened.WaPage)
        // Linked again: the old chats and first messages close; texts and the WhatsApp page stay.
        assertEquals(listOf(Opened.Conversation(brenda), Opened.WaPage), whatsAppStackAfter(stack, linkedAt, "2026-12-12T09:00:00Z"))
        assertEquals(listOf(Opened.Conversation(brenda), Opened.WaPage), whatsAppStackAfter(stack, linkedAt, null))
        // The first status since the start: what was opened for this account stays.
        assertEquals(stack, whatsAppStackAfter(stack, null, linkedAt))
        assertEquals(listOf(Opened.WaPage), whatsAppStackAfter(listOf(Opened.WaNew(brenda, "2026-12-12T09:00:00Z"), Opened.WaPage), null, linkedAt))
        // New message's WhatsApp number goes; Texts keeps its own recipient and draft.
        val d = NewMessageDraft(MessageLane.WHATSAPP, textsTo = anna, text = "Hi", waTo = brenda).withoutWhatsApp()
        assertEquals(NewMessageDraft(MessageLane.WHATSAPP, textsTo = anna, text = "Hi"), d)
    }

    @Test
    fun aFirstMessagesPageShowsNothingOnAPausedPhoneOrForAnotherAccount() {
        val other = firstSend.copy(key = "2d1e6f74-83b2-4e5e-9f50-4b3d8c9eafb3", text = "Written on the link before", epoch = "2026-10-01T08:00:00Z")
        val toMilo = firstSend.copy(key = "2d1e6f74-83b2-4e5e-9f50-4b3d8c9eafb4", to = "+31687000999", text = "For someone else")
        val s = WhatsAppFixtures.state(pending = listOf(firstSend, other, toMilo))
        fun view(state: nl.digitalpals.link.store.WhatsAppUiState, current: String?) =
            whatsAppFirstView(state, brenda, linkedAt, current, UiFixtures.BOOK, "Draft", WhatsAppFixtures.NOW, zone, UiFixtures.TODAY)

        val open = view(s, linkedAt) as WhatsAppFirstView.Open
        // Only this phone's own sends to Brenda from this link.
        val texts = open.ui.items.filterIsInstance<nl.digitalpals.link.domain.WhatsAppItem.Bubble>().map { it.text }
        assertEquals(listOf("Are you free for coffee on Saturday?"), texts)
        assertEquals("Brenda Kok", open.ui.title)
        assertEquals("Draft", open.ui.text)
        assertTrue(open.ui.sendEnabled)
        // A phone paused in Link, even with the page open: no sends, no composer.
        assertEquals(WhatsAppFirstView.Disabled, view(s.copy(disabled = true, status = null), linkedAt))
        // Linked again or unlinked: nothing of the old number on the new link.
        assertEquals(WhatsAppFirstView.Gone, view(s, "2026-12-12T09:00:00Z"))
        assertEquals(WhatsAppFirstView.Gone, view(s, null))
        // Offline: its sends still show, Send is off and the draft stays.
        val offline = view(s.copy(offline = true), linkedAt) as WhatsAppFirstView.Open
        assertEquals(1, offline.ui.items.count { it is nl.digitalpals.link.domain.WhatsAppItem.Bubble })
        assertFalse(offline.ui.sendEnabled)
    }

    @Test
    fun aChangeActsOnlyForTheWhatsAppItWasAskedFor() {
        val linked = WhatsAppFixtures.state()
        assertEquals(linkedAt, whatsAppScope(linked))
        assertEquals("", whatsAppScope(WhatsAppFixtures.state(status = WhatsAppFixtures.status(state = "unlinked", account = null))))
        // Nothing to change: a paused phone, no status, the service unavailable, no WhatsApp.
        assertNull(whatsAppScope(linked.copy(disabled = true)))
        assertNull(whatsAppScope(linked.copy(status = null)))
        assertNull(whatsAppScope(WhatsAppFixtures.state(status = WhatsAppFixtures.status(state = "unavailable", account = null))))
        assertNull(whatsAppScope(linked.copy(support = WhatsAppSupport.UNKNOWN)))
        assertTrue(whatsAppStill(linkedAt, linked))
        assertFalse(whatsAppStill(linkedAt, WhatsAppFixtures.state(status = WhatsAppFixtures.status(account = WhatsAppFixtures.ACCOUNT.copy(linkedAt = "2026-12-12T09:00:00Z")))))
        assertFalse(whatsAppStill(linkedAt, linked.copy(disabled = true)))
        assertFalse(whatsAppStill(null, linked.copy(status = null)))
        // A code asked for while unlinked isn't wanted once something is linked.
        assertFalse(whatsAppStill("", linked))
    }

    @Test
    fun aDisabledPhoneSaysSoInsteadOfStaleWhatsApp() {
        val s = WhatsAppFixtures.state(status = null, chats = emptyMap(), threads = emptyMap()).copy(disabled = true)
        val ui = whatsAppInboxUi(s, ContactLookup.NONE, Instant.parse("2026-12-10T08:45:00Z"), zone, LocalDate.of(2026, 12, 10), null)
        assertEquals(WhatsAppView.DISABLED_LANE, ui.lane)
        assertEquals(WhatsAppView.DISABLED, ui.empty)
        assertTrue(ui.rows.isEmpty())
        assertEquals(WhatsAppView.DISABLED_HERO, whatsAppPageUi(s, home = true, zone = zone, qr = null).hero)
        assertEquals(WhatsAppView.DISABLED_HERO, whatsAppPageUi(s.copy(offline = true), home = true, zone = zone, qr = null).hero)
    }

    /** What's left of a link WhatsApp removed can be unlinked or linked again, never paused (contract 4.20). */
    @Test
    fun aLinkWhatsAppRemovedOffersUnlinkAndLinkButNoPause() {
        val s = WhatsAppFixtures.state(status = WhatsAppFixtures.status(state = "logged_out", account = null), chats = emptyMap(), threads = emptyMap())
        val ui = whatsAppPageUi(s, home = true, zone = zone, qr = null)
        assertFalse("no pause or read receipts", ui.linked)
        assertTrue(ui.canUnlink)
        assertTrue(ui.canLink)
        assertTrue(ui.canChange)
    }

    /** No Link server: the page says so, and nothing on it can be changed until it answers. */
    @Test
    fun withoutTheLinkServerThePageSaysSoAndChangesNothing() {
        val s = WhatsAppFixtures.state(offline = true)
        val ui = whatsAppPageUi(s, home = true, zone = zone, qr = null)
        assertEquals(WhatsAppView.UNREACHABLE_HERO, ui.hero)
        assertEquals("Not reachable", ui.route.last().word)
        assertFalse(ui.canChange)
        // Answering again: as before.
        val back = whatsAppPageUi(s.copy(offline = false), home = true, zone = zone, qr = null)
        assertEquals(WhatsAppView.hero(s.status), back.hero)
        assertTrue(back.canChange)
        assertFalse("away from home", whatsAppPageUi(s.copy(offline = false), home = false, zone = zone, qr = null).canChange)
        assertFalse("a change on its way", whatsAppPageUi(s.copy(offline = false, manage = s.manage.copy(busy = true)), home = true, zone = zone, qr = null).canChange)
    }

    /**
     * A first message that can't go now (paused, not connected) offers the same explicit move to
     * Texts as a direct chat, for the number the person gave, only when SMS accepts it and works.
     */
    @Test
    fun aFirstMessageThatCantGoOffersTextsForANumberSmsAccepts() {
        val at = WhatsAppFixtures.ACCOUNT.linkedAt
        val now = Instant.parse("2026-12-10T08:45:00Z")
        val today = LocalDate.of(2026, 12, 10)
        fun bar(state: String, to: String, smsReady: Boolean = true, offline: Boolean = false) =
            (whatsAppFirstView(WhatsAppFixtures.state(status = WhatsAppFixtures.status(state = state), offline = offline), to, at, at, ContactLookup.NONE, "Hi", now, zone, today, smsReady) as WhatsAppFirstView.Open).ui.offline
        val brenda = "+31655443322"
        assertEquals("Resume", bar("paused", brenda)?.primary)
        // No contact for the number: no name made up for it.
        assertEquals("Text them instead", bar("paused", brenda)?.textInstead)
        assertTrue(bar("disconnected", brenda)?.textInstead != null)
        // Connected: nothing to offer.
        assertNull(bar("connected", brenda))
        // Texts not working, a number SMS doesn't take (outside the Netherlands), or no Link server: none.
        assertNull(bar("paused", brenda, smsReady = false)?.textInstead)
        assertNull(bar("paused", "+4915112345678")?.textInstead)
        assertNull(bar("paused", brenda, offline = true)?.textInstead)
        assertEquals(brenda, firstSmsPeer(brenda))
        assertNull(firstSmsPeer("+4915112345678"))
    }
}
