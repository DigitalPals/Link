package nl.digitalpals.link.domain

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import nl.digitalpals.link.api.WhatsAppAccount
import nl.digitalpals.link.api.WhatsAppChat
import nl.digitalpals.link.api.WhatsAppMessage
import nl.digitalpals.link.api.WhatsAppSender
import nl.digitalpals.link.api.WhatsAppStatus
import nl.digitalpals.link.ui.UiFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WhatsApp's pure rules on this phone: who a chat is, what may become a text, and when Link may send. */
class WhatsAppViewTest {
    private val zone = ZoneId.of("Europe/Amsterdam")
    private val today = LocalDate.of(2026, 12, 10)
    private val now = Instant.parse("2026-12-10T08:45:00Z")
    private val id = "wc_" + "1".padStart(32, '0')

    private fun status(state: String) = WhatsAppStatus(state, true, account = WhatsAppAccount("+31*******78", "2026-11-02T10:15:00Z"), unreadChats = 0, unreadMessages = 0)

    private fun msg(out: Boolean = false, text: String = "Hi", sender: WhatsAppSender? = null, status: String = if (out) "read" else "received") =
        WhatsAppMessage("wm_" + "9".padStart(32, '0'), id, 1, if (out) "outbound" else "inbound", "text", text, sender = sender, status = status, createdAt = "2026-12-10T08:40:00Z")

    private fun chat(kind: String = "direct", phone: String? = "+31612345678", name: String? = "Anna", canSend: Boolean = true, last: WhatsAppMessage? = msg()) =
        WhatsAppChat(id, 1, kind, name, phone, unread = 0, canSend = canSend, lastActivityAt = "2026-12-10T08:40:00Z", lastMessage = last)

    @Test
    fun onlyADirectChatsCheckedNumberIsANumber() {
        assertEquals("+31612345678", WhatsAppView.phone(chat()))
        assertEquals("+31612345678", WhatsAppView.smsPeer(chat()))
        // A group, even with a phone field, and a number that isn't E.164 are never a target.
        assertNull(WhatsAppView.phone(chat(kind = "group", phone = "+31612345678")))
        assertNull(WhatsAppView.smsPeer(chat(kind = "group", phone = "+31612345678")))
        assertNull(WhatsAppView.phone(chat(phone = "31612345678@s.whatsapp.net")))
        assertNull(WhatsAppView.smsPeer(chat(phone = null)))
        // The same person's texts find their chat; a group never matches a number.
        assertEquals(id, WhatsAppView.chatForPeer("+31612345678", listOf(chat()))?.chatId)
        assertNull(WhatsAppView.chatForPeer("+31612345678", listOf(chat(kind = "group"))))
        assertNull(WhatsAppView.chatForPeer("Odido", listOf(chat())))
    }

    @Test
    fun aChatIsNamedLikeTheTextsLane() {
        // The phone's own contact first, then WhatsApp's name, then the number.
        assertEquals("Anna de Vries", WhatsAppView.title(chat(), UiFixtures.BOOK))
        assertEquals("Anna", WhatsAppView.title(chat(phone = "+31687000999"), UiFixtures.BOOK))
        assertEquals("06 8700 0999", WhatsAppView.title(chat(phone = "+31687000999", name = null), ContactLookup.NONE))
        assertEquals("WhatsApp group", WhatsAppView.title(chat(kind = "group", name = " "), ContactLookup.NONE))
        // A group sender's short name never shows a raw id.
        assertEquals("Noor", WhatsAppView.senderName(msg(sender = WhatsAppSender("Noor Bakker", null)), ContactLookup.NONE))
        assertEquals("Someone", WhatsAppView.senderName(msg(sender = WhatsAppSender(null, "1234@lid")), ContactLookup.NONE))
    }

    @Test
    fun movingToTextsNeverOverwritesATextDraft() {
        assertEquals("Running late", WhatsAppView.moveToSms("  Running late ", ""))
        assertEquals("Sorry, Running late", WhatsAppView.moveToSms("Running late", "Sorry,  "))
        assertEquals("Sorry,", WhatsAppView.moveToSms("   ", "Sorry,"))
    }

    @Test
    fun onlyA4xxProvesASendWasntMade() {
        for (code in listOf(500, 502, 503, 504, 408)) assertTrue("$code", WhatsAppView.ambiguous(code))
        for (code in listOf(400, 401, 403, 404, 409, 413, 422, 429)) assertFalse("$code", WhatsAppView.ambiguous(code))
    }

    @Test
    fun onlyAConnectedLinkSendsAndTheDraftAlwaysStays() {
        val ok = WhatsAppView.checkText("Hi")
        assertTrue(WhatsAppView.canSend(status("connected"), chat(), false, ok))
        assertFalse(WhatsAppView.canSend(status("connected"), chat(), true, ok))
        assertFalse(WhatsAppView.canSend(status("connected"), chat(canSend = false), false, ok))
        assertFalse(WhatsAppView.canSend(null, chat(), false, ok))
        for (state in listOf("connecting", "paused", "disconnected", "blocked", "unavailable", "unlinked", "linking", "logged_out", "account_mismatch", "something_new")) {
            assertFalse(state, WhatsAppView.canSend(status(state), chat(), false, ok))
            assertTrue(state, WhatsAppView.sendBlock(status(state), chat(), false)!!.isNotBlank())
        }
        assertFalse(WhatsAppView.canSend(status("connected"), chat(), false, WhatsAppView.checkText("   ")))
        assertFalse(WhatsAppView.canSend(status("connected"), chat(), false, WhatsAppView.checkText("x".repeat(1001))))
        assertFalse("the server's lower limit counts", WhatsAppView.canSend(status("connected"), chat(), false, WhatsAppView.checkText("x".repeat(11), max = 10)))
    }

    @Test
    fun suggestionsAreAskedOnlyForTheNewestInboundTextOfAChatThatCanSend() {
        val inbound = msg()
        val c = chat(last = inbound)
        val connected = status("connected")
        assertEquals(inbound, WhatsAppView.suggestionTarget(connected, c, listOf(inbound), emptyList(), false, "", false))
        // A draft, photos picked, a send of this phone's without an outcome: none.
        assertNull(WhatsAppView.suggestionTarget(connected, c, listOf(inbound), emptyList(), false, "a", false))
        assertNull(WhatsAppView.suggestionTarget(connected, c, listOf(inbound), emptyList(), false, "", true))
        val mine = WhatsAppPending("aaaaaaaa-0000-4000-8000-000000000001", id, null, "Hi", now, WhatsAppPending.State.UNSURE)
        assertNull(WhatsAppView.suggestionTarget(connected, c, listOf(inbound), listOf(mine), false, "", false))
        // Not connected, the Link server out of reach, a chat that takes no messages: none.
        assertNull(WhatsAppView.suggestionTarget(status("paused"), c, listOf(inbound), emptyList(), false, "", false))
        assertNull(WhatsAppView.suggestionTarget(connected, c, listOf(inbound), emptyList(), true, "", false))
        assertNull(WhatsAppView.suggestionTarget(connected, chat(canSend = false), listOf(inbound), emptyList(), false, "", false))
        // The newest message decides: ours, a photo, a deleted one or an empty text ask nothing.
        val later = { m: WhatsAppMessage -> m.copy(messageId = "wm_" + "a".padStart(32, '0'), createdAt = "2026-12-10T08:44:00Z") }
        assertNull(WhatsAppView.suggestionTarget(connected, c, listOf(inbound, later(msg(out = true))), emptyList(), false, "", false))
        assertNull(WhatsAppView.suggestionTarget(connected, c, listOf(inbound, later(msg()).copy(kind = "photo")), emptyList(), false, "", false))
        assertNull(WhatsAppView.suggestionTarget(connected, c, listOf(inbound, later(msg()).copy(revoked = true, text = null)), emptyList(), false, "", false))
        assertNull(WhatsAppView.suggestionTarget(connected, c, listOf(inbound, later(msg(text = "  "))), emptyList(), false, "", false))
        // The chat's last message counts when it is newer than the page read.
        val newer = later(msg(text = "Where are you?"))
        assertEquals(newer, WhatsAppView.suggestionTarget(connected, chat(last = newer), listOf(inbound), emptyList(), false, "", false))

        // Stored replies show only for that message of that chat.
        val stored = WhatsAppSuggestion(id, inbound.messageId, inbound.version, listOf("On the way"))
        assertEquals(listOf("On the way"), WhatsAppView.suggestedReplies(c, inbound, stored))
        // Edited since (the same id, a newer version): the replies were for the old text.
        assertTrue(WhatsAppView.suggestedReplies(c, inbound.copy(version = 2, text = "Hi, where?"), stored).isEmpty())
        assertTrue(WhatsAppView.suggestedReplies(c, newer, stored).isEmpty())
        assertTrue(WhatsAppView.suggestedReplies(c, null, stored).isEmpty())
        assertTrue(WhatsAppView.suggestedReplies(c, inbound, stored.copy(chatId = "wc_" + "2".padStart(32, '0'))).isEmpty())
    }

    @Test
    fun aPhotoLinkHoldsShowsInItsBubbleAndOthersPointToThePrimaryPhone() {
        val photo = msg(text = "By the canal").copy(kind = "photo", photoAvailable = true)
        val items = WhatsAppView.thread(chat(), listOf(photo), emptyList(), null, null, emptySet(), emptyMap(), true, null, ContactLookup.NONE, now, zone, today)
        val b = items.filterIsInstance<WhatsAppItem.Bubble>().single()
        assertEquals(WhatsAppPhotoSlot(photo.messageId, null), b.photo)
        assertNull("no placeholder", b.media)
        assertEquals("By the canal", b.text)
        // An older server (no field), a photo Link doesn't hold, or one deleted for everyone: the placeholder or nothing.
        for (m in listOf(photo.copy(photoAvailable = null), photo.copy(photoAvailable = false))) {
            val other = WhatsAppView.thread(chat(), listOf(m), emptyList(), null, null, emptySet(), emptyMap(), true, null, ContactLookup.NONE, now, zone, today)
                .filterIsInstance<WhatsAppItem.Bubble>().single()
            assertNull(other.photo)
            assertEquals("Open it on your primary phone", other.media?.hint)
        }
        val gone = WhatsAppView.thread(chat(), listOf(photo.copy(revoked = true, text = null)), emptyList(), null, null, emptySet(), emptyMap(), true, null, ContactLookup.NONE, now, zone, today)
            .filterIsInstance<WhatsAppItem.Bubble>().single()
        assertNull(gone.photo)
        assertTrue(gone.revoked)

        // This phone's own photo send: its picture's slot, its caption, or none.
        val sent = WhatsAppPending("aaaaaaaa-0000-4000-8000-000000000001", id, null, "", now, WhatsAppPending.State.SENDING, photo = true)
        val pb = WhatsAppView.thread(chat(last = null), emptyList(), listOf(sent), null, null, emptySet(), emptyMap(), true, null, ContactLookup.NONE, now, zone, today)
            .filterIsInstance<WhatsAppItem.Bubble>().single()
        assertEquals(WhatsAppPhotoSlot(null, sent.key), pb.photo)
        assertEquals("pending:${sent.key}", pb.photo!!.key)
        assertNull(pb.text)
        // A first message's row says Photo.
        val first = sent.copy(chatId = null, to = "+31612345678", text = "Hi", epoch = "e")
        assertEquals("Photo · Hi", WhatsAppView.rows(emptyList(), ContactLookup.NONE, emptyMap(), listOf(first), now, zone, today, "e").single().preview)
    }

    @Test
    fun anUncertainSendSaysSoAndOffersOnlyALookup() {
        val p = WhatsAppPending("aaaaaaaa-0000-4000-8000-000000000001", id, null, "Hi", now.minusSeconds(60), WhatsAppPending.State.UNSURE)
        val items = WhatsAppView.thread(chat(), emptyList(), listOf(p), null, null, emptySet(), emptyMap(), true, null, ContactLookup.NONE, now, zone, today)
        val b = items.filterIsInstance<WhatsAppItem.Bubble>().single()
        assertEquals(WhatsAppView.NOT_SURE, b.meta)
        assertEquals(listOf(WhatsAppAction.CHECK_SEND), b.actions)
        val old = p.copy(createdAt = now.minusSeconds(6 * 86400L))
        val expired = WhatsAppView.thread(chat(), emptyList(), listOf(old), null, null, emptySet(), emptyMap(), true, null, ContactLookup.NONE, now, zone, today)
            .filterIsInstance<WhatsAppItem.Bubble>().single()
        assertEquals(WhatsAppView.NOT_SURE, expired.meta)
        assertEquals(listOf(WhatsAppAction.DELETE_PENDING), expired.actions)
        assertTrue(expired.note.orEmpty().contains("your primary phone"))
        // A server-side uncertain message: Check now, never Send again.
        val m = WhatsAppView.thread(chat(), listOf(msg(out = true, status = "uncertain")), emptyList(), null, null, emptySet(), emptyMap(), true, null, ContactLookup.NONE, now, zone, today)
            .filterIsInstance<WhatsAppItem.Bubble>().single()
        assertEquals(listOf(WhatsAppAction.CHECK_MESSAGE), m.actions)
        assertEquals(WhatsAppView.WONT_RESEND, m.note)
    }

    // ---- first messages without a chat yet (Brenda: a made-up contact without a WhatsApp chat) ----

    private val brenda = "+31655443322"
    private val linkedAt = "2026-11-02T10:15:00Z"

    private fun first(n: Int, state: WhatsAppPending.State, to: String? = brenda, epoch: String? = linkedAt, text: String = "Coffee on Saturday?", ago: Long = 600) =
        WhatsAppPending("2d1e6f74-83b2-4e5e-9f50-4b3d8c9eaf" + n.toString().padStart(2, '0'), null, to, text, now.minusSeconds(ago), state, epoch = epoch)

    private fun rows(pending: List<WhatsAppPending>, account: String? = linkedAt, chats: List<WhatsAppChat> = listOf(chat())) =
        WhatsAppView.rows(chats, UiFixtures.BOOK, emptyMap(), pending, now, zone, today, account)

    @Test
    fun aFirstMessageWithoutItsChatHasItsOwnRow() {
        val row = rows(listOf(first(1, WhatsAppPending.State.UNSURE))).single { it.to != null }
        // No chat id is made up: the row is keyed by the number and opens the first message.
        assertNull(row.chatId)
        assertEquals(brenda, row.to)
        assertEquals("to:$brenda", row.key)
        // The phone's own contact names it; nothing of WhatsApp's.
        assertEquals("Brenda Kok", row.title)
        assertEquals(WhatsAppView.NOT_SURE, row.preview)
        assertEquals(Tone.WARN, row.previewTone)
        assertEquals("09:35", row.time)
        assertEquals(0, row.unread)
        assertFalse(row.group)
        assertFalse("no number or text in logs", row.toString().contains(brenda) || row.toString().contains("Coffee"))
        // Newest first among the chats: Anna's 09:40 message, then Brenda's 09:35 first message.
        assertEquals(listOf(id, "to:$brenda"), rows(listOf(first(1, WhatsAppPending.State.UNSURE))).map { it.key })

        // Refused: “Not sent”; still going: its own words; a number without a contact: the number.
        assertEquals("Not sent", rows(listOf(first(1, WhatsAppPending.State.NOT_SENT))).single { it.to != null }.preview)
        assertEquals("Coffee on Saturday?", rows(listOf(first(1, WhatsAppPending.State.SENDING))).single { it.to != null }.preview)
        val stranger = rows(listOf(first(1, WhatsAppPending.State.UNSURE, to = "+31687000999"))).single { it.to != null }
        assertEquals("06 8700 0999", stranger.title)
        assertEquals(AvatarSpec.NUMBER, stranger.avatar)

        // Two sends to one number are one row, saying how the newest unclear one went.
        val two = rows(listOf(first(1, WhatsAppPending.State.NOT_SENT, ago = 900), first(2, WhatsAppPending.State.UNSURE, ago = 300)))
        assertEquals(1, two.count { it.to != null })
        assertEquals(WhatsAppView.NOT_SURE, two.single { it.to != null }.preview)
    }

    @Test
    fun aFirstMessageShowsOnlyForItsOwnLink() {
        val unsure = first(1, WhatsAppPending.State.UNSURE)
        // No linked account known (not linked, a paused phone): no first messages.
        assertTrue(rows(listOf(unsure), account = null).none { it.to != null })
        // Sent from another link, or from an unknown one: never shown on this one.
        assertTrue(rows(listOf(unsure), account = "2026-12-01T09:00:00Z").none { it.to != null })
        assertTrue(rows(listOf(first(1, WhatsAppPending.State.UNSURE, epoch = null))).none { it.to != null })
        // Never a number that isn't one.
        assertTrue(rows(listOf(first(1, WhatsAppPending.State.UNSURE, to = "31655443322@s.whatsapp.net"))).none { it.to != null })
        // A send in a chat is that chat's, not a first message.
        assertTrue(WhatsAppView.firstSends(listOf(unsure.copy(chatId = id)), linkedAt).isEmpty())
        assertEquals(listOf(unsure), WhatsAppView.firstSends(listOf(unsure, first(2, WhatsAppPending.State.UNSURE, to = "+31687000999")), brenda, linkedAt))
    }

    @Test
    fun aFirstMessageWhoseChatExistsShowsOnlyInThatChat() {
        // WhatsApp gave the number its chat before Link moved the send there: one row, the chat's.
        val brendaChat = chat(phone = brenda, name = "Brenda", last = msg(text = "See you!")).copy(chatId = "wc_" + "b".padStart(32, '0'))
        val list = rows(listOf(first(1, WhatsAppPending.State.UNSURE)), chats = listOf(chat(), brendaChat))
        assertEquals(2, list.size)
        assertTrue(list.none { it.to != null })
        assertEquals(WhatsAppView.NOT_SURE, list.single { it.chatId == brendaChat.chatId }.preview)
        // A group never takes a first message, whatever its phone field says.
        val group = chat(kind = "group", phone = brenda, name = "Brenda's group").copy(chatId = "wc_" + "c".padStart(32, '0'))
        assertEquals(1, rows(listOf(first(1, WhatsAppPending.State.UNSURE)), chats = listOf(group)).count { it.to != null })
    }

    @Test
    fun aFirstMessagesThreadIsOnlyItsOwnSends() {
        val items = WhatsAppView.firstThread(
            listOf(first(2, WhatsAppPending.State.NOT_SENT, ago = 300), first(1, WhatsAppPending.State.UNSURE, ago = 600)),
            emptySet(), emptyMap(), now, zone, today,
        )
        // A day header and the two sends, oldest first: nothing else is known of the chat yet.
        assertEquals(WhatsAppItem.Day("Today"), items.first())
        val bubbles = items.filterIsInstance<WhatsAppItem.Bubble>()
        assertEquals(3, items.size)
        assertEquals(listOf(WhatsAppAction.CHECK_SEND), bubbles[0].actions)
        assertEquals(listOf(WhatsAppAction.EDIT_PENDING, WhatsAppAction.DELETE_PENDING), bubbles[1].actions)
        assertTrue(bubbles.all { it.outgoing && it.messageId == null })
        assertTrue(items.none { it is WhatsAppItem.Start || it == WhatsAppItem.More })
        assertTrue(WhatsAppView.firstThread(emptyList(), emptySet(), emptyMap(), now, zone, today).isEmpty())
    }

    @Test
    fun theLaneSaysUpToDateOnlyWhenItIs() {
        assertEquals("Linked to your primary phone · up to date", WhatsAppView.laneLine(status("connected"), false).text)
        assertEquals("Linked to your primary phone · catching up", WhatsAppView.laneLine(status("connected").copy(syncing = true), false).text)
        assertEquals("Can't reach the Link server", WhatsAppView.laneLine(status("connected"), true).text)
        assertEquals(WhatsAppLaneLine.Action.RESUME, WhatsAppView.laneLine(status("paused"), false).action)
        assertNull(WhatsAppView.empty(status("connected"), false))
        assertEquals("Link WhatsApp", WhatsAppView.empty(status("unlinked"), false)?.button)
    }

    /** Design B's orange dot on the WhatsApp lane: whenever WhatsApp on Link can't send now. */
    @Test
    fun theLaneDotShowsWheneverWhatsAppCantSend() {
        assertFalse(WhatsAppView.laneWarn(status("connected"), offline = false, disabled = false))
        assertFalse(WhatsAppView.laneWarn(status("connected").copy(syncing = true), offline = false, disabled = false))
        for (state in listOf("paused", "connecting", "disconnected", "blocked", "unlinked", "linking", "logged_out", "account_mismatch", "unavailable", "later")) {
            assertTrue(state, WhatsAppView.laneWarn(status(state), offline = false, disabled = false))
        }
        assertTrue("no Link server", WhatsAppView.laneWarn(status("connected"), offline = true, disabled = false))
        assertTrue("a phone paused in Link", WhatsAppView.laneWarn(null, offline = false, disabled = true))
    }

    /** Without the Link server the route says so, not the last status as if it were current. */
    @Test
    fun theRouteWithoutTheLinkServerClaimsNothingOfWhatsApp() {
        val route = WhatsAppView.route(status("connected"), offline = true)
        assertEquals("Phone", route.first().name)
        assertEquals("Phone", WhatsAppView.route(status("connected")).first().name)
        assertEquals(listOf("Primary", "Unknown", "Not reachable"), route.map { it.word })
        assertEquals(listOf(false, false, true), route.map { it.warn })
        assertEquals(listOf("Primary", "Connected", "Linked"), WhatsAppView.route(status("connected")).map { it.word })
    }
}
