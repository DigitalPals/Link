package nl.digitalpals.link.ui

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.Direction
import nl.digitalpals.link.api.EndReason
import nl.digitalpals.link.api.GatewayClaim
import nl.digitalpals.link.api.GatewayInvitation
import nl.digitalpals.link.api.GatewayManagement
import nl.digitalpals.link.api.GatewayReport
import nl.digitalpals.link.api.GatewayStatus
import nl.digitalpals.link.api.GatewaySwitches
import nl.digitalpals.link.api.HandledBy
import nl.digitalpals.link.api.CallView
import nl.digitalpals.link.api.HistoryEntry
import nl.digitalpals.link.api.HistoryResponse
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.api.LiveSegment
import nl.digitalpals.link.api.LiveTranscript
import nl.digitalpals.link.api.LiveTranscriptEvent
import nl.digitalpals.link.api.QuietHours
import nl.digitalpals.link.api.DevicesResponse
import nl.digitalpals.link.api.EnrollmentCodeResponse
import nl.digitalpals.link.api.PhoneView
import nl.digitalpals.link.api.QuietHoursPatch
import nl.digitalpals.link.api.RemoteParty
import nl.digitalpals.link.api.SettingsResponse
import nl.digitalpals.link.api.SmsMessage
import nl.digitalpals.link.api.StatusResponse
import nl.digitalpals.link.api.TranscriptResponse
import nl.digitalpals.link.api.TranscriptState
import nl.digitalpals.link.domain.TranscriptRules
import nl.digitalpals.link.store.TranscriptView
import nl.digitalpals.link.domain.AssistantCallUi
import nl.digitalpals.link.domain.CallbackRules
import nl.digitalpals.link.domain.AssistantLiveRules
import nl.digitalpals.link.domain.LiveCallUi
import nl.digitalpals.link.domain.LiveStage
import nl.digitalpals.link.domain.AudioRoute
import nl.digitalpals.link.domain.PhoneFormat
import nl.digitalpals.link.domain.CallEnd
import nl.digitalpals.link.domain.CallPhase
import nl.digitalpals.link.domain.CallRules
import nl.digitalpals.link.domain.CallUi
import nl.digitalpals.link.domain.ContactIndex
import nl.digitalpals.link.domain.ContactLookup
import nl.digitalpals.link.domain.ContactPhone
import nl.digitalpals.link.domain.ContactsList
import nl.digitalpals.link.domain.LineStatus
import nl.digitalpals.link.domain.PendingSend
import nl.digitalpals.link.domain.People
import nl.digitalpals.link.domain.RecentNumber
import nl.digitalpals.link.domain.RecentsRules
import nl.digitalpals.link.domain.RecentsSection
import nl.digitalpals.link.domain.RouteType
import nl.digitalpals.link.domain.SmsRules
import nl.digitalpals.link.store.GatewayState
import nl.digitalpals.link.store.SettingsState
import nl.digitalpals.link.store.PhonesState
import nl.digitalpals.link.store.ShownCode
import nl.digitalpals.link.domain.PhonesRules
import nl.digitalpals.link.store.StatusState

/**
 * Fixed state for the screen tests: the mockups' Thursday 10 December 2026
 * in Amsterdam, realistic Dutch numbers, no clock reads.
 */
object UiFixtures {
    val ZONE: ZoneId = ZoneId.of("Europe/Amsterdam")
    val TODAY: LocalDate = LocalDate.of(2026, 12, 10)
    const val SELF = "c4d5e6f7-0a1b-4c2d-8e3f-4a5b6c7d8e9f"
    const val OTHER = "9a8b7c6d-5e4f-4a3b-8c2d-1e0f9a8b7c6d"

    /** Missed calls that ended after this are unseen: the 21:04 and 18:10 ones. */
    val SEEN_UP_TO: Instant = Instant.parse("2026-12-10T08:00:00Z")

    private fun entry(
        id: String,
        direction: String,
        outcome: String,
        started: String,
        ended: String,
        number: String? = null,
        endReason: String? = null,
        device: String? = null,
        handledBy: HandledBy? = null,
        answered: String? = null,
        presentation: String = if (number != null) "allowed" else "restricted",
    ) = HistoryEntry(
        callId = id,
        direction = direction,
        outcome = outcome,
        endReason = endReason,
        device = device,
        handledBy = handledBy,
        remote = RemoteParty(number, presentation),
        startedAt = started,
        answeredAt = answered,
        endedAt = ended,
    )

    /** Board 3's list, newest first (times are UTC; Amsterdam is UTC+1 in December). */
    val HISTORY: List<HistoryEntry> = listOf(
        entry("c-2104", "inbound", "missed", "2026-12-10T20:04:05Z", "2026-12-10T20:04:29Z", "+31201234567", "caller_cancelled", "cleared"),
        entry(
            "c-2051", "outbound", "completed", "2026-12-10T19:51:02Z", "2026-12-10T20:03:12Z", "+31612345678", "completed", "originator",
            HandledBy(SELF, "Galaxy Z Fold8"), answered = "2026-12-10T19:51:09Z",
        ),
        entry(
            "c-1930", "inbound", "answered", "2026-12-10T18:30:00Z", "2026-12-10T18:33:10Z", "+31107654321", "completed", "answered_elsewhere",
            HandledBy(OTHER, "iPhone Duo"), answered = "2026-12-10T18:30:08Z",
        ),
        entry("c-1810", "inbound", "missed", "2026-12-10T17:10:00Z", "2026-12-10T17:10:31Z", null, "caller_cancelled", "cleared"),
        entry("c-1745", "inbound", "missed", "2026-12-09T16:45:00Z", "2026-12-09T16:45:12Z", "+31302345678", "caller_cancelled", "declined"),
        entry("c-0912", "outbound", "not_connected", "2026-12-09T08:12:00Z", "2026-12-09T08:12:45Z", "+31201234567", "timeout", null, HandledBy(OTHER, "iPhone Duo")),
        entry("c-0802", "inbound", "missed", "2026-12-07T07:02:00Z", "2026-12-07T07:02:30Z", "+31698765432", "no_devices", "cleared"),
        entry("c-0740", "inbound", "missed", "2026-12-07T06:40:00Z", "2026-12-07T06:40:05Z", "+31201234567", "line_busy", "cleared"),
    )

    /**
     * Board 3's list with transcripts (contract 4.14): the 20:51 call to Anna has one, the 19:30
     * call is being transcribed, and the declined call never connected, so it has none.
     */
    val TRANSCRIPT_HISTORY: List<HistoryEntry> = HISTORY.map {
        when (it.callId) {
            "c-2051" -> it.copy(transcript = TranscriptState.READY)
            "c-1930" -> it.copy(transcript = TranscriptState.PENDING)
            else -> it
        }
    }

    /** The call service's ready transcript (made-up words): a call to the dentist. */
    val TRANSCRIPT: TranscriptResponse by lazy {
        LinkJson.decodeFromString(TranscriptResponse.serializer(), RepoFiles.fixture("transcript_response_ready.json"))
    }

    /** The call's detail as HomeRoute builds it for the 20:51 call to Anna's mobile. */
    fun transcript(phase: TranscriptView.Phase = TranscriptView.Phase.READY, name: String = "Anna de Vries", refreshing: Boolean = false) =
        TranscriptUiState(
            title = name,
            subtitle = RecentsRules.row(HISTORY[1], SELF, null, ZONE, TODAY).detail,
            phase = phase,
            summary = TRANSCRIPT.summary.takeIf { phase == TranscriptView.Phase.READY },
            turns = if (phase == TranscriptView.Phase.READY) TranscriptRules.turns(TRANSCRIPT, name) else emptyList(),
            refreshing = refreshing,
        )

    /** The contract's answer after a correction: the first line reads “De Linden”, a new summary on its way. */
    val TRANSCRIPT_EDITED: TranscriptResponse by lazy {
        LinkJson.decodeFromString(TranscriptResponse.serializer(), RepoFiles.fixture("transcript_response_editing.json"))
    }

    /**
     * The call's detail on a Link that lets it be corrected: [editMode] shows the pencils,
     * [edited] the fixture's answer (first line corrected, the summary being made again, the
     * history's one line meanwhile), [addCaller] the contact's name offered for the vocabulary.
     */
    fun editableTranscript(editMode: Boolean = false, edited: Boolean = false, addCaller: String? = null, name: String = "Tandarts De Linden") =
        transcript(name = name).copy(
            editable = true,
            editMode = editMode,
            turns = TranscriptRules.turns(if (edited) TRANSCRIPT_EDITED else TRANSCRIPT, name),
            summary = if (edited) "Alex verzet zijn afspraak bij de tandarts naar dinsdag." else TRANSCRIPT.summary,
            summaryUpdating = edited,
            addCaller = addCaller,
        )

    /** Board 3's list with a call that came during quiet hours on top (23:10, Anna's mobile). */
    val QUIET_HISTORY: List<HistoryEntry> = listOf(
        entry("c-2310", "inbound", "missed", "2026-12-10T22:10:00Z", "2026-12-10T22:10:00Z", "+31612345678", "quiet_hours", "cleared"),
    ) + HISTORY

    /** A made-up address book: two of the numbers above have a contact. */
    val CONTACTS: ContactIndex = ContactIndex.of(
        listOf(
            ContactPhone(1, "Anna de Vries", starred = true, number = "06 12345678", label = "Mobile"),
            ContactPhone(2, "Huisarts Jansen", starred = false, number = "020-123 4567", label = "Work"),
        ),
    )

    /**
     * The contacts design's made-up address book (boards 1–6): Anna with two numbers,
     * a doctor without a given name, and Mila, whose only number Link can't call.
     */
    val BOOK: ContactIndex = ContactIndex.of(
        listOf(
            ContactPhone(1, "Anna de Vries", true, "06 12345678", "Mobile", lookupKey = "l1", givenName = "Anna", isDefault = true),
            ContactPhone(1, "Anna de Vries", true, "010 765 4321", "Work", lookupKey = "l1", givenName = "Anna"),
            ContactPhone(2, "Huisarts Jansen", false, "020-123 4567", "Work", lookupKey = "l2"),
            ContactPhone(3, "Bram Jansen", false, "06 1288 4410", "Mobile", lookupKey = "l3", givenName = "Bram"),
            ContactPhone(4, "Brenda Kok", false, "06 5544 3322", "Mobile", lookupKey = "l4", givenName = "Brenda"),
            ContactPhone(5, "Daan Visser", false, "06 7788 9900", "Mobile", lookupKey = "l5", givenName = "Daan"),
            ContactPhone(6, "Eline Brouwer", false, "06 2233 4455", "Mobile", lookupKey = "l6", givenName = "Eline"),
            ContactPhone(6, "Eline Brouwer", false, "030 234 5678", "Home", lookupKey = "l6", givenName = "Eline"),
            ContactPhone(7, "Lars Bakker", false, "06 3344 5566", "Mobile", lookupKey = "l7", givenName = "Lars"),
            ContactPhone(8, "Mila de Boer", false, "+49 151 23456789", "Mobile", lookupKey = "l8", givenName = "Mila"),
            ContactPhone(9, "Zoë Smit", false, "06 9988 7766", "Mobile", lookupKey = "l9", givenName = "Zoë"),
        ),
    )

    /** The shared favourites, in their order: Anna twice (“Anna · Mobile”, “Anna · Work”), Bram, a number, the doctor. */
    val FAVOURITES: List<String> = listOf("+31612345678", "+31612884410", "+31687654321", "+31201234567", "+31107654321")

    /** Two missed calls from Anna in a row fold into one Recents row. */
    val FOLDED_HISTORY: List<HistoryEntry> = listOf(
        entry("c-2104a", "inbound", "missed", "2026-12-10T20:04:05Z", "2026-12-10T20:04:29Z", "+31612345678", "caller_cancelled", "cleared"),
        entry("c-2102", "inbound", "missed", "2026-12-10T20:02:00Z", "2026-12-10T20:02:30Z", "+31612345678", "timeout", "cleared"),
    ) + HISTORY.drop(1)

    /** Lazy: [SMS] is declared further down. */
    val RECENT_NUMBERS: List<RecentNumber> by lazy { People.recentNumbers(HISTORY, SMS, ZONE, TODAY) }

    fun contacts(
        allowed: Boolean = true,
        dismissed: Boolean = false,
        loading: Boolean = false,
        book: ContactIndex = BOOK,
        line: LineStatus = LineStatus.READY,
        selected: Long? = null,
    ): ContactsUiState {
        val index = if (allowed && !loading) book else ContactIndex.EMPTY
        return ContactsUiState(
            contactsAllowed = allowed,
            cardDismissed = dismissed,
            loading = loading,
            sections = ContactsList.sections(index.contacts),
            line = line,
            selectedContactId = selected,
        )
    }

    /** The favourites on top of Calls (board 2 moved there by the redesign). */
    fun favourites(
        favourites: List<String> = FAVOURITES,
        canEdit: Boolean = true,
        twoPane: Boolean = false,
        allowed: Boolean = true,
        loaded: Boolean = true,
    ) = FavouritesUiState(
        favourites = People.tiles(favourites, if (allowed) BOOK else ContactIndex.EMPTY),
        loaded = loaded,
        canEdit = canEdit,
        twoPane = twoPane,
    )

    /** The one search over people, calls and texts, as HomeRoute builds it. */
    fun search(
        query: String = "",
        active: Boolean = true,
        allowed: Boolean = true,
        favourites: List<String> = FAVOURITES,
        history: List<HistoryEntry> = HISTORY,
        messages: List<SmsMessage> = SMS,
    ): SearchUiState {
        val index = if (allowed) BOOK else ContactIndex.EMPTY
        val lookup: ContactLookup = if (allowed) BOOK else ContactLookup.NONE
        return SearchUiState(
            active = active,
            query = query,
            contactsAllowed = allowed,
            people = People.search(query, favourites, index, RECENT_NUMBERS, favouriteTiles = People.tiles(favourites, index)),
            calls = if (query.isBlank()) emptyList() else RecentsRules.sections(history, SELF, null, ZONE, TODAY, false, lookup, query).flatMap { it.rows },
            texts = if (query.isBlank()) {
                emptyList()
            } else {
                SmsRules.search(SmsRules.conversations(messages, emptyList(), SMS_READ, Instant.EPOCH, ZONE, TODAY, lookup), query)
            },
        )
    }

    // ---- the assistant (contract 4.16, docs/receptionist.md), from the call service's fixtures ----

    /** The 21:58 call the assistant took a message on (urgent, Jan de Vries) and the 21:55 one it put through. */
    val ASSISTANT_ENTRIES: List<HistoryEntry> by lazy {
        LinkJson.decodeFromString(HistoryResponse.serializer(), RepoFiles.fixture("history_response_assistant.json")).entries
    }

    /** Board 3's list with the assistant's two calls on top. */
    val ASSISTANT_HISTORY: List<HistoryEntry> by lazy { ASSISTANT_ENTRIES + HISTORY }

    val ASSISTANT_TRANSCRIPT: TranscriptResponse by lazy {
        LinkJson.decodeFromString(TranscriptResponse.serializer(), RepoFiles.fixture("transcript_response_assistant.json"))
    }

    /** The detail of the 21:58 call as HomeRoute builds it: the message, then what was said. */
    fun assistantMessage(phase: TranscriptView.Phase = TranscriptView.Phase.READY): TranscriptUiState {
        val e = ASSISTANT_ENTRIES[0]
        val number = e.remote.shownNumber
        val remoteName = number?.let(PhoneFormat::display) ?: TranscriptRules.OTHER_PERSON
        return TranscriptUiState(
            title = RecentsRules.titleFor(number, e.remote.presentationValue),
            subtitle = RecentsRules.row(e, SELF, null, ZONE, TODAY).detail.replaceFirstChar { it.uppercase() },
            phase = phase,
            summary = ASSISTANT_TRANSCRIPT.summary?.takeIf { phase == TranscriptView.Phase.READY },
            turns = if (phase == TranscriptView.Phase.READY) TranscriptRules.turns(ASSISTANT_TRANSCRIPT, remoteName) else emptyList(),
            assistant = assistantDetail(e.assistant!!),
            callBack = CallbackRules.forEntry(e),
        )
    }

    /** The call service's view of a call the assistant is screening (who and why, from Dutch speech). */
    val SCREENING: CallView by lazy { LinkJson.decodeFromString(CallView.serializer(), RepoFiles.fixture("call_inbound_screening.json")) }

    /** The ring of a call the assistant screened, with the name and reason from the call view; [loaded] false: not fetched yet. */
    fun screened(loaded: Boolean = true) = ringing().copy(
        screened = true,
        screenedName = SCREENING.assistant?.screening?.callerName?.takeIf { loaded },
        screenedReason = SCREENING.assistant?.screening?.reason?.takeIf { loaded },
    )

    /** Home's bar while the assistant talks to a caller. */
    val ASSISTANT_BAR: String = AssistantCallUi("3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70", number = "+31201234567").text

    /** The live transcript of the fixtures (contract 4.16): the response, then the event; its last line is still being said. */
    val LIVE_SEGMENTS: List<LiveSegment> by lazy {
        AssistantLiveRules.upsert(
            LinkJson.decodeFromString(LiveTranscript.serializer(), RepoFiles.fixture("live_transcript_response.json")).segments,
            LinkJson.decodeFromString(LiveTranscriptEvent.serializer(), RepoFiles.fixture("live_transcript_event.json")).segments,
        )
    }

    /** The live view of the fixtures' call: a stranger's number, the assistant talking. */
    fun live(
        stage: LiveStage = LiveStage.ASSISTANT,
        segments: List<LiveSegment> = LIVE_SEGMENTS,
        name: String? = null,
    ) = LiveCallUi(
        callId = "7c8d9e0f-1a2b-4c3d-8e4f-5a6b7c8d9e0f",
        number = "+31612345678",
        name = name,
        contactLabel = name?.let { "Mobile" },
        stage = stage,
        segments = segments,
        transcriptLoaded = true,
        screenedName = SCREENING.assistant?.screening?.callerName?.takeIf { stage == LiveStage.SCREENING },
        screenedReason = SCREENING.assistant?.screening?.reason?.takeIf { stage == LiveStage.SCREENING },
    )

    /** Board 3: Anna's page (id 1), a stranger's (06 8765 4321), or Mila's, whose number Link can't call (id 8). */
    fun person(
        contactId: Long? = 1,
        number: String? = null,
        canEdit: Boolean = true,
        compact: Boolean = false,
        history: List<HistoryEntry> = HISTORY,
    ): PersonUiState =
        personState(
            Opened.Person(contactId, number),
            contactId?.let(BOOK::contact) ?: number?.let(BOOK::contactFor),
            FAVOURITES, canEdit, history, SMS, SELF, ZONE, TODAY, all = false, compact = compact,
        )!!

    /** “Now” for the suggestions: the evening of the mockups' day. */
    val NOW: Instant = Instant.parse("2026-12-10T21:00:00Z")

    fun addFavourite(query: String = "", canEdit: Boolean = true): AddFavouriteUiState =
        addFavouriteState(query, FAVOURITES, People.suggestedFavourites(HISTORY, SMS, FAVOURITES, NOW), BOOK, canEdit)

    fun sections(missedOnly: Boolean = false, entries: List<HistoryEntry> = HISTORY, contacts: ContactLookup = ContactLookup.NONE): List<RecentsSection> =
        RecentsRules.sections(entries, SELF, SEEN_UP_TO, ZONE, TODAY, missedOnly, contacts)

    val UNSEEN: Int get() = RecentsRules.unseenCount(HISTORY, SEEN_UP_TO)

    fun recents(
        missedOnly: Boolean = false,
        expandedId: String? = null,
        selectedId: String? = null,
        offline: Boolean = false,
        contacts: ContactLookup = ContactLookup.NONE,
        history: List<HistoryEntry> = HISTORY,
        line: LineStatus? = null,
        summaries: Map<String, String> = emptyMap(),
    ) = RecentsUiState(
        sections = sections(missedOnly, if (offline) history.take(4) + history.drop(6) else history, contacts),
        missedOnly = missedOnly,
        unseenMissed = UNSEEN,
        offline = offline,
        savedAt = if (offline) "21:10" else null,
        expandedId = expandedId,
        selectedId = selectedId,
        line = line,
        summaries = summaries,
    )

    fun keypad(
        input: String,
        status: LineStatus = LineStatus.READY,
        refusal: String? = null,
        permissionsMissing: Boolean = false,
        contactName: String? = null,
        contactLabel: String? = null,
        suggestions: Boolean = false,
        favourite: Boolean = false,
        quietHours: Boolean = false,
    ) = KeypadState(
        input = input,
        status = status,
        refusal = refusal,
        permissionsMissing = permissionsMissing,
        contactName = contactName,
        contactLabel = contactLabel,
        suggestions = if (suggestions) People.keypadSuggestions(input, FAVOURITES, BOOK, RECENT_NUMBERS) else emptyList(),
        favourite = favourite,
        quietHours = quietHours,
    )

    fun thisPhone(
        reachable: Boolean? = true,
        paused: Boolean = false,
        battery: Boolean = true,
        contacts: Boolean = true,
        pinMismatch: Boolean = false,
        enrolledOn: String = "10 Dec 2026",
        wallpaper: Boolean = false,
    ) = ThisPhoneUiState(
        deviceName = "Galaxy Z Fold8",
        enrolledOn = enrolledOn,
        serverHost = "10.42.0.40",
        serverKind = "Home network",
        reachable = reachable,
        pushRegistered = true,
        sipLine = sipLine(Instant.parse("2026-12-10T20:02:00Z"), true, ZONE, TODAY),
        sipOk = true,
        paused = paused,
        pinMismatch = pinMismatch,
        fullScreenAllowed = true,
        batteryUnrestricted = battery,
        contactsAllowed = contacts,
        version = "0.1.0 (1)",
        wallpaperColours = wallpaper,
    )

    // ---- calls ------------------------------------------------------------------------------

    const val T0 = 1_796_932_800_000L // 2026-12-10T20:00:00Z

    val EARPIECE = AudioRoute("earpiece", RouteType.EARPIECE, "Earpiece")
    val SPEAKER = AudioRoute("speaker", RouteType.SPEAKER, "Speaker")
    val BUDS = AudioRoute("bt:buds", RouteType.BLUETOOTH, "Galaxy Buds")

    fun ringing(
        number: String? = "+31201234567",
        loaded: Boolean = number != null,
        withheld: Boolean = false,
        reachable: Boolean = true,
        contacts: ContactLookup = ContactLookup.NONE,
    ) = CallUi(
        callId = "3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70",
        direction = Direction.INBOUND,
        phase = CallPhase.RINGING,
        number = number,
        name = number?.let { contacts.find(it)?.name },
        contactLabel = number?.let { contacts.find(it)?.label },
        withheld = withheld,
        numberLoaded = loaded,
        serverReachable = reachable,
        ringing = true,
    )

    fun incomingEnded(end: CallEnd, number: String? = "+31201234567", contacts: ContactLookup = ContactLookup.NONE) =
        ringing(number = number, contacts = contacts).copy(phase = CallPhase.ENDED, ringing = false, end = end)

    val ANSWERED_ELSEWHERE = incomingEnded(CallRules.ANSWERED_ELSEWHERE)
    val CALLER_HUNG_UP = incomingEnded(CallRules.missed(EndReason.CALLER_CANCELLED))

    val CALLING = CallUi(
        callId = "5a6b7c8d-9e0f-4a1b-8c2d-3e4f5a6b7c8d",
        direction = Direction.OUTBOUND,
        phase = CallPhase.CALLING,
        number = "+31612345678",
        numberLoaded = true,
        routes = listOf(EARPIECE, SPEAKER),
        route = EARPIECE,
    )

    val CONNECTED = CALLING.copy(
        phase = CallPhase.CONNECTED,
        connectedAtMs = T0,
        muted = true,
        routes = listOf(EARPIECE, SPEAKER, BUDS),
        route = BUDS,
        codec = CallRules.codecLabel("g722"),
    )

    val ENDED = CONNECTED.copy(phase = CallPhase.ENDED, muted = false, end = CallEnd("Call ended", "12:31"))

    // ---- Messages (docs/sms.md section 5) ----------------------------------------------------

    private var smsN = 0
    private val IPHONE = HandledBy(OTHER, "iPhone Duo")
    private fun sms(
        peer: String,
        body: String,
        at: String,
        direction: String = "inbound",
        status: String = if (direction == "inbound") "received" else "sent",
        by: HandledBy? = if (direction == "outbound") HandledBy(SELF, "Galaxy Z Fold8") else null,
    ) = SmsMessage(
        messageId = "5a5a5a5a-0000-4000-8000-%012d".format(++smsN),
        direction = direction,
        status = status,
        peer = peer,
        body = body,
        sentBy = by,
        createdAt = at,
        updatedAt = at,
        sentAt = if (status == "sent") at else null,
    )

    const val FRIEND = "+31612345678"

    val SMS: List<SmsMessage> = listOf(
        sms(FRIEND, "Are you free at 17:00?", "2026-12-09T19:40:00Z"),
        sms(FRIEND, "Yes! Where shall we meet?", "2026-12-09T19:42:00Z", direction = "outbound"),
        sms(FRIEND, "Café Américain, by the door.", "2026-12-10T15:10:00Z"),
        sms(FRIEND, "Running 5 min late", "2026-12-10T15:55:00Z", direction = "outbound", by = IPHONE),
        sms(FRIEND, "Can you order me a tea?", "2026-12-10T16:01:00Z", direction = "outbound", status = "failed"),
        sms(FRIEND, "On my way!", "2026-12-10T16:02:00Z", direction = "outbound", status = "uncertain"),
        sms("+31687654321", "Is the bike still for sale?", "2026-12-10T19:58:00Z"),
        sms("+31201234567", "Thanks, see you Monday.", "2026-12-10T10:30:00Z", direction = "outbound", by = IPHONE),
        sms("Odido", "Your December bill is ready in the Odido app.", "2026-12-08T09:00:00Z"),
        sms("DigiD", "Your DigiD code is 482913", "2026-11-28T11:15:00Z"),
    )

    /** Everything up to the café message is read on this phone; the bike question isn't. */
    val SMS_READ: Map<String, Instant> = mapOf(
        FRIEND to Instant.parse("2026-12-10T15:10:00Z"),
        "Odido" to Instant.parse("2026-12-08T09:00:00Z"),
        "DigiD" to Instant.parse("2026-11-28T11:15:00Z"),
    )

    val SMS_UNREAD: Int get() = SmsRules.unreadCount(SMS, SMS_READ, Instant.EPOCH)

    fun inbox(
        banner: String? = null,
        selected: String? = null,
        messages: List<SmsMessage> = SMS,
        loading: Boolean = false,
        contacts: ContactLookup = ContactLookup.NONE,
        line: LineStatus? = null,
    ) = MessagesUiState(
        rows = SmsRules.conversations(messages, emptyList(), SMS_READ, Instant.EPOCH, ZONE, TODAY, contacts),
        banner = banner,
        loading = loading,
        selectedPeer = selected,
        line = line,
    )

    fun conversation(
        peer: String = FRIEND,
        draft: String = "See you in 10",
        pending: List<PendingSend> = emptyList(),
        canCompose: Boolean = true,
        contacts: ContactLookup = ContactLookup.NONE,
    ) = ConversationUiState(
        title = SmsRules.title(peer, contacts),
        subtitle = SmsRules.subtitle(peer, contacts),
        items = SmsRules.thread(peer, SMS, pending, SELF, emptyMap(), emptyMap(), ZONE, TODAY),
        callable = SmsRules.callable(peer) != null,
        composer = ComposerState(
            text = draft,
            check = SmsRules.checkBody(draft),
            blocked = if (!canCompose) "The Pixel can't send or receive SMS." else SmsRules.replyBlock(peer),
        ),
        // As ConversationPane: the avatar over the name (design B).
        avatar = conversationAvatar(peer, SmsRules.title(peer, contacts)),
    )

    fun newMessage(
        to: String = "06 8765 4321",
        body: String = "Hoi! Café om 17:00? Kost €5,50.",
        toError: String? = null,
        toName: String? = null,
        suggestions: Boolean = false,
    ) = NewMessageUiState(
        to = to,
        toError = toError,
        toName = toName,
        composer = ComposerState(text = body, check = SmsRules.checkBody(body), canSend = to.isNotBlank() && toError == null),
        suggestions = if (suggestions) People.recipientSuggestions(to, BOOK) else emptyList(),
    )

    // ---- Settings › Gateway (docs/design/gateway-settings), from the call service's fixtures ----

    /** Link's clock (and this phone's) when the paired fixture was read: its report is 4 s old. */
    val GATEWAY_NOW: Long = Instant.parse("2033-05-18T03:33:20Z").toEpochMilli()

    fun gatewayFixture(name: String): GatewayStatus = LinkJson.decodeFromString(GatewayStatus.serializer(), RepoFiles.fixture(name))

    val GATEWAY_EMPTY = GatewayStatus(
        state = GatewayStatus.EMPTY,
        switches = GatewaySwitches(calls = false, sms = false),
        selected = GatewaySwitches(calls = true, sms = true),
        calls = GatewayStatus.ROUTE_OFF,
        sms = GatewayStatus.ROUTE_OFF,
    )
    val GATEWAY_PAIRED: GatewayStatus by lazy { gatewayFixture("gateway_status_paired.json") }
    val GATEWAY_READY: GatewayStatus by lazy {
        GATEWAY_PAIRED.copy(calls = GatewayStatus.ROUTE_READY, pixel = GatewayReport("matched", "ready", "ready", "ready", "ready", 4))
    }
    val GATEWAY_INVITED: GatewayStatus by lazy { gatewayFixture("gateway_status_invited.json") }
    val GATEWAY_CLAIMED: GatewayStatus by lazy {
        gatewayFixture("gateway_status_claimed.json").copy(claim = GatewayClaim("3f9a0c47b2e81d65", "Pixel 9 Pro XL"))
    }
    val GATEWAY_INVITATION: GatewayInvitation by lazy {
        LinkJson.decodeFromString(GatewayInvitation.serializer(), RepoFiles.fixture("gateway_invitation_response.json"))
    }

    /**
     * This Pixel's settings as the call service sends them (contract: `gateway_status_managed.json`):
     * Silence applied, Reduce screen wakes changed on the Pixel by hand, Mute media off.
     */
    val MANAGEMENT: GatewayManagement by lazy {
        checkNotNull(gatewayFixture("gateway_status_managed.json").management)
    }

    /** The paired Pixel with [management] (by default [MANAGEMENT]). */
    fun gatewayManaged(management: GatewayManagement = MANAGEMENT): GatewayStatus = GATEWAY_PAIRED.copy(management = management)

    /** The invitation's deadline less [seconds]: what the countdown shows. */
    fun gatewayLeft(seconds: Long): Long = Instant.parse(GATEWAY_INVITED.invitationExpiresAt!!).toEpochMilli() - seconds * 1000

    /** The Gateway page's state: [status] answered [ageS] seconds before [now]. */
    fun gateway(status: GatewayStatus?, now: Long = GATEWAY_NOW, ageS: Long = 4): GatewayState =
        GatewayState(status = status, answeredAtMs = if (status != null) now - ageS * 1000 else null)

    // ---- Status (contract 4.11), from the call service's fixtures, read at GATEWAY_NOW ----

    fun statusFixture(name: String): StatusResponse = LinkJson.decodeFromString(StatusResponse.serializer(), RepoFiles.fixture(name))

    val STATUS_GOOD: StatusResponse by lazy { statusFixture("status_response.json") }
    val STATUS_NO_SERVICE: StatusResponse by lazy { statusFixture("status_response_no_service.json") }
    val STATUS_NO_GATEWAY: StatusResponse by lazy { statusFixture("status_response_no_gateway.json") }

    /** The Status screen's state: [status] answered [ageS] seconds before GATEWAY_NOW. */
    fun status(status: StatusResponse?, ageS: Long = 2, unreachable: Boolean = false): StatusState =
        StatusState(status = status, answeredAtMs = GATEWAY_NOW - ageS * 1000, unreachable = unreachable)

    // ---- quiet hours (docs/server-settings.md, section A), from the call service's fixtures ----

    /** Version 4: scheduled 22:30–07:00, on now, until 07:00 Amsterdam (05:00 UTC). */
    val SETTINGS_SCHEDULED: SettingsResponse by lazy { LinkJson.decodeFromString(SettingsResponse.serializer(), RepoFiles.fixture("settings_response.json")) }

    /** A new server: off, 22:00–07:00. */
    val SETTINGS_DEFAULT: SettingsResponse by lazy {
        LinkJson.decodeFromString(SettingsResponse.serializer(), RepoFiles.fixture("settings_response_default.json"))
    }

    val SETTINGS_ON: SettingsResponse by lazy {
        SETTINGS_SCHEDULED.copy(version = 5, quietHours = QuietHours(QuietHours.ON, "22:30", "07:00", active = true))
    }

    /** Scheduled and not on yet: starts at 22:30 Amsterdam (21:30 UTC in December). */
    val SETTINGS_LATER: SettingsResponse by lazy {
        SETTINGS_SCHEDULED.copy(quietHours = SETTINGS_SCHEDULED.quietHours.copy(active = false, changesAt = "2026-12-10T21:30:00Z"))
    }

    fun quietHours(settings: SettingsResponse?, sending: QuietHoursPatch? = null, error: String? = null, unreachable: Boolean = false) =
        SettingsState(settings = settings, sending = sending, error = error, unreachable = unreachable)

    // ---- phones (contract 4.13), from the call service's fixtures --------------------------

    /** iPhone Duo, Galaxy Z Fold8 (this phone) and the disabled Old Pixel. */
    val PHONES: List<PhoneView> by lazy { LinkJson.decodeFromString(DevicesResponse.serializer(), RepoFiles.fixture("devices_response.json")).devices }

    /** Link's clock at the list: 05:40 in Amsterdam. */
    val PHONES_NOW: Long = Instant.parse("2033-05-18T03:40:00Z").toEpochMilli()

    fun phones(
        phones: List<PhoneView>? = PHONES,
        busy: String? = null,
        problem: PhonesRules.Problem? = null,
        unreachable: Boolean = false,
        code: ShownCode? = null,
    ) = PhonesState(unlocked = true, phones = phones, answeredAtMs = PHONES_NOW, busy = busy, problem = problem, unreachable = unreachable, code = code)

    val ENROLL_CODE: EnrollmentCodeResponse by lazy {
        LinkJson.decodeFromString(EnrollmentCodeResponse.serializer(), RepoFiles.fixture("enrollment_code_response.json"))
    }

    /** The code as shown: it runs out at 05:43:16 Amsterdam. */
    val SHOWN_CODE: ShownCode by lazy {
        ShownCode(ENROLL_CODE, Instant.parse(ENROLL_CODE.expiresAt).toEpochMilli(), PhonesRules.serverHost(ENROLL_CODE.enrollUri))
    }

    /** Nine minutes before the code runs out. */
    val CODE_NOW: Long by lazy { SHOWN_CODE.expiresAtMs - 9 * 60_000 }

    // ---- Link AI (the `ai` settings, GET /v1/ai/status, POST /v1/history/search) -------------------

    /** The 20:51 call's suggestion: Anna's mobile, the number the call came from (made up). */
    val CALLBACK_CALLER = CallbackRules.Callback("+31612345678", CallbackRules.Source.CALLER)

    /** The shared settings with Link AI: favourites ring, a known number, 30 days, a $10 budget. */
    fun ai(
        ai: nl.digitalpals.link.api.AiSettings? = nl.digitalpals.link.api.AiSettings(
            favouritesBreakQuiet = true,
            knownNumbers = listOf("+31612345678"),
            favouritesRule = nl.digitalpals.link.api.AiRule.RING,
            unknownRule = nl.digitalpals.link.api.AiRule.ASSISTANT,
            retentionDays = 30,
            budgetCents = 1000,
            rateCentsPerMinute = 40,
        ),
    ) = nl.digitalpals.link.store.SettingsState(settings = SETTINGS_SCHEDULED.copy(ai = ai))

    /** This month: 21 minutes, $8.40 of the $10 budget, and summaries failing. */
    val AI_STATUS = nl.digitalpals.link.store.AiStatusState(
        status = nl.digitalpals.link.api.AiStatus("2026-12", 1260, 840, listOf(nl.digitalpals.link.api.AiIssue.SUMMARIES_FAILING)),
    )

    /** What the search found by what was said: the 20:51 call about the dentist's appointment. */
    val SAID: List<HistoryEntry> by lazy {
        listOf(
            TRANSCRIPT_HISTORY[1].copy(summary = "Alex verzet zijn afspraak bij de tandarts naar dinsdag 10:00."),
            TRANSCRIPT_HISTORY[2].copy(transcript = TranscriptState.READY, summary = "Afspraak voor de keuring bevestigd voor vrijdag."),
        )
    }

    /** [search] with the conversations Link found for [query]: as HomeRoute builds the section. */
    fun searchSaid(query: String = "afspraak", loading: Boolean = false, note: String? = null, more: Boolean = false, found: List<HistoryEntry> = SAID): SearchUiState =
        search(query).copy(
            conversations = found.map { RecentsRules.row(it, SELF, null, ZONE, TODAY, BOOK) },
            conversationSummaries = found.mapNotNull { e -> e.summary?.let { e.callId to it } }.toMap(),
            conversationsShown = true,
            conversationsLoading = loading,
            conversationsNote = note,
            conversationsRetry = note != null,
            conversationsMore = more,
        )
}
