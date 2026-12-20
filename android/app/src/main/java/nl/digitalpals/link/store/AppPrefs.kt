package nl.digitalpals.link.store

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import java.io.File
import java.time.Instant
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encodeToString
import nl.digitalpals.link.api.AssistantOutcome
import nl.digitalpals.link.api.HistoryResponse
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.domain.LineMarks

/**
 * Small, non-secret local state. Backups are off for the whole app
 * (allowBackup=false, data extraction rules exclude everything).
 */
class AppPrefs(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("link", Context.MODE_PRIVATE)

    /** Missed calls that ended after this are unseen (design README section 6). */
    var recentsSeenUpTo: Instant?
        get() = prefs.getString(KEY_SEEN, null)?.let { runCatching { Instant.parse(it) }.getOrNull() }
        set(value) = prefs.edit { putString(KEY_SEEN, value?.toString()) }

    var lastSipCheckAt: Instant?
        get() = prefs.getString(KEY_SIP_CHECK, null)?.let { runCatching { Instant.parse(it) }.getOrNull() }
        set(value) = prefs.edit { putString(KEY_SIP_CHECK, value?.toString()) }

    /** True once the user has gone through the Permissions step. */
    var onboarded: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDED, false)
        set(value) = prefs.edit { putBoolean(KEY_ONBOARDED, value) }

    /** Set when the server signed this phone out (401), so the app can say so once. */
    var signedOutByServer: Boolean
        get() = prefs.getBoolean(KEY_SIGNED_OUT, false)
        set(value) = prefs.edit { putBoolean(KEY_SIGNED_OUT, value) }

    /**
     * A caller didn't decrypt with the push key (the server has another one): ask
     * for a new key at the next refresh. Kept here because the push that found it
     * may have started the app only for a moment.
     */
    var pushKeyStale: Boolean
        get() = prefs.getBoolean(KEY_PUSH_KEY_STALE, false)
        set(value) = prefs.edit { putBoolean(KEY_PUSH_KEY_STALE, value) }

    /**
     * Settings › Speaker when unfolded (on unless turned off): during a call, unfolding
     * the phone moves the audio to the speaker and folding it back to the earpiece.
     * A setting of this phone, so it outlives a sign-out.
     */
    var speakerWhenUnfolded: Boolean
        get() = prefs.getBoolean(KEY_SPEAKER_UNFOLDED, true)
        set(value) = prefs.edit { putBoolean(KEY_SPEAKER_UNFOLDED, value) }

    /**
     * This phone › Colours: the wallpaper's colours (Material You) instead of Link's own green.
     * A setting of this phone, so it outlives a sign-out.
     */
    var wallpaperColours: Boolean
        get() = prefs.getBoolean(KEY_COLOURS_WALLPAPER, false)
        set(value) = prefs.edit { putBoolean(KEY_COLOURS_WALLPAPER, value) }

    /**
     * The Link tab's shared-control tiles: their order and which are hidden ([nl.digitalpals.link.domain.LinkTiles]).
     * Null until the person edits them. A choice of this phone, so it outlives a sign-out.
     */
    var linkTiles: String?
        get() = prefs.getString(KEY_LINK_TILES, null)
        set(value) = prefs.edit { if (value == null) remove(KEY_LINK_TILES) else putString(KEY_LINK_TILES, value) }

    /**
     * This phone › Speaker when half-folded (on unless turned off): during a call, standing the
     * Fold half-folded on a table (the tabletop) moves the audio to the speaker, and folding it
     * shut back to the earpiece. A setting of this phone, so it outlives a sign-out.
     */
    var speakerWhenHalfFolded: Boolean
        get() = prefs.getBoolean(KEY_SPEAKER_HALF_FOLDED, true)
        set(value) = prefs.edit { putBoolean(KEY_SPEAKER_HALF_FOLDED, value) }

    /**
     * The server's last `receptionist.available` (contract 4.12): a ring that starts the app
     * from a push offers Assistant before Link's settings are read again.
     */
    var assistantAvailable: Boolean
        get() = prefs.getBoolean(KEY_ASSISTANT_AVAILABLE, false)
        set(value) = prefs.edit { putBoolean(KEY_ASSISTANT_AVAILABLE, value) }

    /**
     * Whether the server has the hand-off routes (contract 4.14 “Transcribing one call”, 4.16), as
     * the call manager last learned it; null when not known. The keypad's Transcribe chip needs it
     * before any call view of this run arrives.
     */
    var handoff: Boolean?
        get() = if (prefs.contains(KEY_HANDOFF)) prefs.getBoolean(KEY_HANDOFF, false) else null
        set(value) = prefs.edit { if (value == null) remove(KEY_HANDOFF) else putBoolean(KEY_HANDOFF, value) }

    /** “Not now” on Contacts' card asking for the address book: a one-line hint takes its place. */
    var contactsCardDismissed: Boolean
        get() = prefs.getBoolean(KEY_CONTACTS_CARD, false)
        set(value) = prefs.edit { putBoolean(KEY_CONTACTS_CARD, value) }

    var dedupe: Map<String, Long>
        get() = prefs.getString(KEY_DEDUPE, null)?.let {
            runCatching { LinkJson.decodeFromString(DEDUPE, it) }.getOrNull()
        } ?: emptyMap()
        set(value) = prefs.edit { putString(KEY_DEDUPE, LinkJson.encodeToString(DEDUPE, value)) }

    /** The Messages unread markers (docs/sms.md 5.4): per conversation, the newest message read on this phone. */
    val smsMarks: SmsMarks = object : SmsMarks {
        override var readUpTo: Map<String, Instant>
            get() = prefs.getString(KEY_SMS_READ, null)?.let { text ->
                runCatching { LinkJson.decodeFromString(STRINGS, text) }.getOrNull()
                    ?.mapNotNull { (peer, at) -> runCatching { Instant.parse(at) }.getOrNull()?.let { peer to it } }
                    ?.toMap()
            } ?: emptyMap()
            set(value) = prefs.edit { putString(KEY_SMS_READ, LinkJson.encodeToString(STRINGS, value.mapValues { it.value.toString() })) }

        override var baseline: Instant?
            get() = prefs.getString(KEY_SMS_BASELINE, null)?.let { runCatching { Instant.parse(it) }.getOrNull() }
            set(value) = prefs.edit { putString(KEY_SMS_BASELINE, value?.toString()) }
    }

    /** Line alerts (contract 5.3): per issue, the sent_at_ms of the last one shown. */
    val lineMarks: LineMarks = object : LineMarks {
        override var shown: Map<String, Long>
            get() = prefs.getString(KEY_LINE, null)?.let { runCatching { LinkJson.decodeFromString(DEDUPE, it) }.getOrNull() } ?: emptyMap()
            set(value) = prefs.edit { putString(KEY_LINE, LinkJson.encodeToString(DEDUPE, value)) }
    }

    /** What the last push registration said of `whatsapp_alerts` (the server doesn't echo it). */
    var whatsAppAlertsSent: Boolean
        get() = prefs.getBoolean(KEY_WHATSAPP_ALERTS_SENT, false)
        set(value) = prefs.edit { putBoolean(KEY_WHATSAPP_ALERTS_SENT, value) }

    /**
     * The server answered WhatsApp's status `200` for this enrollment ([WhatsAppSeen]). A build that
     * didn't keep it registered alerts only after such an answer, so what it last registered counts.
     */
    var whatsAppSeen: Boolean
        get() = prefs.getBoolean(KEY_WHATSAPP_SEEN, whatsAppAlertsSent)
        set(value) = prefs.edit { putBoolean(KEY_WHATSAPP_SEEN, value) }

    val whatsAppSeenMark: WhatsAppSeen = object : WhatsAppSeen {
        override var seen: Boolean
            get() = whatsAppSeen
            set(value) {
                whatsAppSeen = value
            }
    }

    /** Settings › WhatsApp › Notifications on this phone (on unless turned off): a setting of this phone. */
    var whatsAppNotify: Boolean
        get() = prefs.getBoolean(KEY_WHATSAPP_NOTIFY, true)
        set(value) = prefs.edit { putBoolean(KEY_WHATSAPP_NOTIFY, value) }

    /**
     * Settings › WhatsApp › Reply suggestions on this phone: off unless turned on, since the open
     * chat's recent text then goes to OpenAI. Off again at sign-out.
     */
    var whatsAppSuggest: Boolean
        get() = prefs.getBoolean(KEY_WHATSAPP_SUGGEST, false)
        set(value) = prefs.edit { putBoolean(KEY_WHATSAPP_SUGGEST, value).remove(KEY_WHATSAPP_SUGGEST_GEMINI) }

    /**
     * Reply suggestions were on when they went to Google Gemini. That choice is never read as
     * consent for OpenAI: suggestions start off and the setting asks to turn them on again, until
     * the person turns them on or off.
     */
    val whatsAppSuggestRenew: Boolean
        get() = prefs.getBoolean(KEY_WHATSAPP_SUGGEST_GEMINI, false)

    /** Everything but [signedOutByServer], which survives to explain the sign-out. */
    fun clearAccountState() {
        prefs.edit {
            remove(KEY_WHATSAPP_ALERTS_SENT).remove(KEY_WHATSAPP_SEEN).remove(KEY_WHATSAPP_SUGGEST).remove(KEY_WHATSAPP_SUGGEST_GEMINI)
            remove(KEY_SEEN).remove(KEY_SIP_CHECK).remove(KEY_DEDUPE).remove(KEY_ONBOARDED)
            remove(KEY_SMS_READ).remove(KEY_SMS_BASELINE).remove(KEY_LINE).remove(KEY_PUSH_KEY_STALE)
            remove(KEY_CONTACTS_CARD).remove(KEY_ASSISTANT_AVAILABLE).remove(KEY_HANDOFF)
        }
    }

    private companion object {
        const val KEY_SEEN = "recents_seen_up_to"
        const val KEY_SIP_CHECK = "sip_checked_at"
        const val KEY_ONBOARDED = "onboarded"
        const val KEY_SIGNED_OUT = "signed_out_by_server"
        const val KEY_DEDUPE = "push_dedupe"
        const val KEY_SMS_READ = "sms_read_up_to"
        const val KEY_SMS_BASELINE = "sms_baseline"
        const val KEY_LINE = "line_alerts_shown"
        const val KEY_PUSH_KEY_STALE = "push_key_stale"
        const val KEY_CONTACTS_CARD = "contacts_card_dismissed"
        const val KEY_SPEAKER_UNFOLDED = "speaker_when_unfolded"
        const val KEY_SPEAKER_HALF_FOLDED = "speaker_when_half_folded"
        const val KEY_ASSISTANT_AVAILABLE = "assistant_available"
        const val KEY_HANDOFF = "handoff_routes"
        const val KEY_COLOURS_WALLPAPER = "colours_wallpaper"
        const val KEY_LINK_TILES = "link_tiles"
        const val KEY_WHATSAPP_ALERTS_SENT = "whatsapp_alerts_sent"
        const val KEY_WHATSAPP_NOTIFY = "whatsapp_notify"
        /** Agreed to for OpenAI; the Gemini-era key below is only a reason to ask again. */
        const val KEY_WHATSAPP_SUGGEST = "whatsapp_suggest_openai"
        const val KEY_WHATSAPP_SUGGEST_GEMINI = "whatsapp_suggest"
        const val KEY_WHATSAPP_SEEN = "whatsapp_seen"
        val DEDUPE = MapSerializer(String.serializer(), Long.serializer())
        val STRINGS = MapSerializer(String.serializer(), String.serializer())
    }
}

/**
 * Up to 200 history entries in app-private, no-backup storage: shown at once, and offline.
 * Written through [writer] (off the main thread in the app); [savedAt] is known at once.
 */
class RecentsCache(private val file: File, private val writer: DiskWriter = DiskWriter.IMMEDIATE) {
    fun load(): HistoryResponse? = runCatching {
        if (!file.exists()) return null
        val cached = LinkJson.decodeFromString<HistoryResponse>(file.readText())
        val now = Instant.now()
        val entries = cached.entries.map { entry ->
            val deadline = entry.contentExpiresAt ?: return@map entry
            if (runCatching { Instant.parse(deadline).isAfter(now) }.getOrDefault(false)) return@map entry
            val assistant = entry.assistant?.let {
                if (it.message == null) it else it.copy(outcome = AssistantOutcome.NO_MESSAGE, message = null)
            }
            entry.copy(transcript = null, summary = null, assistant = assistant, contentExpiresAt = null)
        }
        if (entries == cached.entries) cached else cached.copy(entries = entries).also { save(it) }
    }.getOrNull()

    /** When the cache was last saved: the file's time until this run saves or clears it. */
    @Volatile
    private var saved: Saved? = null

    private class Saved(val at: Instant?)

    fun savedAt(): Instant? {
        saved?.let { return it.at }
        val at = file.takeIf { it.exists() }?.lastModified()?.takeIf { it > 0L }?.let(Instant::ofEpochMilli)
        saved = Saved(at)
        return at
    }

    fun save(history: HistoryResponse) {
        saved = Saved(Instant.ofEpochMilli(System.currentTimeMillis()))
        writer.write {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(LinkJson.encodeToString(history.copy(entries = history.entries.take(MAX))))
            if (!tmp.renameTo(file)) {
                file.delete(); tmp.renameTo(file)
            }
        }
    }

    fun clear() {
        saved = Saved(null)
        writer.write { file.delete() }
    }

    companion object {
        const val MAX = 200
    }
}
