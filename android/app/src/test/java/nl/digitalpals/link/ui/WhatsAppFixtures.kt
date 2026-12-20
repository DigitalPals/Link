package nl.digitalpals.link.ui

import java.time.Instant
import nl.digitalpals.link.api.HandledBy
import nl.digitalpals.link.api.WhatsAppAccount
import nl.digitalpals.link.api.WhatsAppChat
import nl.digitalpals.link.api.WhatsAppMessage
import nl.digitalpals.link.api.WhatsAppSender
import nl.digitalpals.link.api.WhatsAppStatus
import nl.digitalpals.link.domain.WhatsAppPending
import nl.digitalpals.link.domain.WhatsAppTyping
import nl.digitalpals.link.api.WhatsAppTypingState
import nl.digitalpals.link.store.WhatsAppThread
import nl.digitalpals.link.store.WhatsAppUiState
import nl.digitalpals.link.store.WhatsAppSupport

/**
 * Made-up WhatsApp chats for the screenshots (design B's people): Anna (a contact in
 * [UiFixtures.BOOK]), Milo, the Texel weekend group, Noor and Lotte. Every number is invented,
 * every text written for the test; the QR code drawn is a dummy that links nothing.
 */
object WhatsAppFixtures {
    fun chatId(n: Int): String = "wc_" + n.toString(16).padStart(32, '0')
    fun messageId(n: Int): String = "wm_" + n.toString(16).padStart(32, '0')

    const val ANNA_PHONE = "+31612345678"
    val ANNA = chatId(1)
    val MILO = chatId(2)
    val TEXEL = chatId(3)
    val NOOR = chatId(4)
    val LOTTE = chatId(5)

    /** A dummy for the QR code's picture (byte mode, like a real code): not a WhatsApp pairing code. */
    const val DUMMY_QR = "dummy@link-screenshot,not-a-whatsapp-code,links-nothing,0000000000"

    val ACCOUNT = WhatsAppAccount(numberRedacted = "+31*******78", linkedAt = "2026-11-02T10:15:00Z", shownAs = "Link server")

    fun status(state: String = "connected", unread: Int = 3, account: WhatsAppAccount? = ACCOUNT, readReceipts: Boolean = true) = WhatsAppStatus(
        state = state,
        readReceipts = readReceipts,
        syncing = false,
        account = account,
        lastConnectedAt = "2026-12-10T08:40:00Z",
        historySince = account?.let { "2026-11-02T10:15:00Z" },
        unreadChats = 2,
        unreadMessages = unread,
    )

    private fun msg(
        n: Int,
        chat: String,
        text: String?,
        at: String,
        out: Boolean = false,
        status: String = if (out) "read" else "received",
        kind: String = "text",
        origin: String? = if (out) "link" else null,
        sender: WhatsAppSender? = null,
        duration: Int? = null,
    ) = WhatsAppMessage(
        messageId = messageId(n),
        chatId = chat,
        version = n.toLong(),
        direction = if (out) "outbound" else "inbound",
        kind = kind,
        text = text,
        durationS = duration,
        sender = sender,
        status = status,
        origin = origin,
        sentBy = if (origin == "link") HandledBy(deviceId = UiFixtures.SELF, name = "Fold") else null,
        createdAt = at,
        sentAt = if (out) at else null,
    )

    val ANNA_MESSAGES = listOf(
        msg(11, ANNA, "Still on for the boat tour tomorrow?", "2026-12-09T20:04:00Z"),
        msg(12, ANNA, "Yes! 10:00 at the canal?", "2026-12-09T20:06:00Z", out = true, origin = "primary"),
        msg(13, ANNA, "Deal, see you there", "2026-12-09T20:07:00Z"),
        msg(14, ANNA, "Parking the bike, almost there", "2026-12-10T08:33:00Z", out = true),
        msg(15, ANNA, "I'm by the canal entrance", "2026-12-10T08:41:00Z"),
    )

    private val MILO_LAST = msg(21, MILO, "Can you send me the address?", "2026-12-10T08:12:00Z")
    private val TEXEL_LAST = msg(31, TEXEL, "Ferry is booked for the 27th", "2026-12-10T07:30:00Z", sender = WhatsAppSender(name = "Noor Bakker", phone = "+31687000444"))
    private val NOOR_LAST = msg(41, NOOR, "Thanks for the photos!", "2026-12-09T15:20:00Z", out = true, status = "delivered")
    private val LOTTE_LAST = msg(51, LOTTE, null, "2026-12-07T11:00:00Z", kind = "voice", duration = 14)

    val TEXEL_MESSAGES = listOf(
        msg(32, TEXEL, "Who brings the bikes?", "2026-12-10T07:10:00Z", sender = WhatsAppSender(name = "Milo Janssen", phone = "+31687000222")),
        msg(33, TEXEL, "I can take two on the car", "2026-12-10T07:12:00Z", sender = WhatsAppSender(name = "Milo Janssen", phone = "+31687000222")),
        msg(34, TEXEL, "Great, I'll bring one", "2026-12-10T07:20:00Z", out = true, status = "sent"),
        msg(35, TEXEL, null, "2026-12-10T07:25:00Z", kind = "photo", sender = WhatsAppSender(name = "Noor Bakker", phone = "+31687000444")),
        TEXEL_LAST,
    )

    fun chat(id: String, kind: String, name: String?, phone: String?, unread: Int, last: WhatsAppMessage, muted: Boolean = false, members: Int? = null) =
        WhatsAppChat(
            chatId = id,
            version = 100,
            kind = kind,
            name = name,
            phone = phone,
            members = members,
            unread = unread,
            muted = muted,
            canSend = true,
            lastActivityAt = last.createdAt,
            lastMessage = last,
        )

    val CHATS: Map<String, WhatsAppChat> = listOf(
        chat(ANNA, "direct", "Anna", ANNA_PHONE, 1, ANNA_MESSAGES.last()),
        chat(MILO, "direct", "Milo Janssen", "+31687000222", 2, MILO_LAST),
        chat(TEXEL, "group", "Texel weekend", null, 0, TEXEL_LAST, muted = true, members = 5),
        chat(NOOR, "direct", "Noor Bakker", "+31687000444", 0, NOOR_LAST),
        chat(LOTTE, "direct", "Lotte Visser", "+31687000555", 0, LOTTE_LAST),
    ).associateBy { it.chatId }

    fun state(
        status: WhatsAppStatus? = status(),
        chats: Map<String, WhatsAppChat> = CHATS,
        offline: Boolean = false,
        pending: List<WhatsAppPending> = emptyList(),
        typing: Map<String, WhatsAppTyping> = emptyMap(),
        threads: Map<String, WhatsAppThread> = mapOf(
            ANNA to WhatsAppThread(ANNA_MESSAGES.associateBy { it.messageId }, nextBefore = null, loaded = true),
            TEXEL to WhatsAppThread(TEXEL_MESSAGES.associateBy { it.messageId }, nextBefore = null, loaded = true),
        ),
        notes: Map<String, String> = emptyMap(),
    ) = WhatsAppUiState(
        support = WhatsAppSupport.PRESENT,
        status = status,
        offline = offline,
        chats = chats,
        chatsLoaded = true,
        threads = threads,
        typing = typing,
        pending = pending,
        notes = notes,
    )

    /** Noor typing in the group until well after the test's clock. */
    val NOOR_TYPING = WhatsAppTyping(TEXEL, WhatsAppTypingState.TYPING, "Noor Bakker", Instant.parse("2030-01-01T00:00:00Z"))

    /** “Now” for the screens: the test day, 09:45 in Amsterdam. */
    val NOW: Instant = Instant.parse("2026-12-10T08:45:00Z")
}
