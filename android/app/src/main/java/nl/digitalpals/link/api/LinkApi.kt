package nl.digitalpals.link.api

import java.io.IOException
import java.security.cert.CertificateException
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** A non-2xx answer from the call service (contract section 7). Apps switch on [code]. */
class ApiException(
    val httpStatus: Int,
    val code: String,
    val field: String? = null,
    val retryAfterS: Int? = null,
) : IOException("call service answered $httpStatus $code")

/**
 * The server presented a key other than the enrolled pin. Never retried.
 * OkHttp may try another address of a dual-stack host after the failed
 * handshake and report that attempt instead, with the TLS failure attached as
 * a suppressed exception, so causes and suppressed exceptions are both searched.
 */
fun Throwable.isPinMismatch(): Boolean = hasCertificateFailure(this, depth = 0)

private fun hasCertificateFailure(t: Throwable?, depth: Int): Boolean {
    if (t == null || depth > 8) return false
    if (t is CertificateException) return true
    return hasCertificateFailure(t.cause, depth + 1) || t.suppressed.any { hasCertificateFailure(it, depth + 1) }
}

/** Network trouble rather than an answer from the server. */
fun Throwable.isNetworkFailure(): Boolean = this is IOException && this !is ApiException && !isPinMismatch()

private val JsonType = "application/json".toMediaType()

/**
 * Client for the device API. [token] supplies the current API token (it can
 * change after a rotation). Every call runs on the IO dispatcher and is
 * cancellable.
 */
class LinkApi(
    val baseUrl: HttpUrl,
    private val client: OkHttpClient,
    private val token: () -> String?,
) {
    constructor(base: String, client: OkHttpClient, token: () -> String?) : this(base.toHttpUrl(), client, token)

    suspend fun health(): HealthResponse = get("v1/health", auth = false)
    suspend fun enroll(request: EnrollRequest): EnrollResponse = send("POST", "v1/enroll", body(request), auth = false)

    /** GET /v1/pairing, without the API token: whether a new phone creates the PIN, enters it, or can't yet. */
    suspend fun pairingStatus(): PairingStatus = get("v1/pairing", auth = false)

    /** POST /v1/pairing, without the API token: joins Link with the PIN (201, as POST /v1/enroll). */
    suspend fun pair(request: PairingRequest): EnrollResponse = send("POST", "v1/pairing", pinBody(request), auth = false)

    /** PUT /v1/pairing: sets or changes the PIN (204). */
    suspend fun setPairingPin(request: PairingPinRequest) {
        sendUnit("PUT", "v1/pairing", pinBody(request))
    }
    suspend fun deviceSelf(): DeviceView = get("v1/devices/self")
    suspend fun revokeSelf() { sendUnit("DELETE", "v1/devices/self") }
    suspend fun registerPush(registration: PushRegistration): DeviceView = send("PUT", "v1/devices/self/push", body(registration))
    suspend fun rotate(request: RotateRequest): RotateResponse = send("POST", "v1/devices/self/rotate", body(request))
    suspend fun activeCalls(): ActiveCallsResponse = get("v1/calls/active")
    suspend fun call(callId: String): CallView = get("v1/calls/${segment(callId)}")
    /**
     * POST /v1/calls/{call_id}/answer and /decline with the ring the person acted on (contract 4.2,
     * Rings): `{"ring": n}`, or `{}` when Link gave this call no ring. A ring that is over is
     * `409 invalid_call_state`, and nothing changes.
     */
    suspend fun answer(callId: String, ring: Int? = null): AnswerResponse =
        send("POST", "v1/calls/${segment(callId)}/answer", body(RingRequest(ring)))
    suspend fun decline(callId: String, ring: Int? = null): DeclineResponse =
        send("POST", "v1/calls/${segment(callId)}/decline", body(RingRequest(ring)))
    suspend fun hangup(callId: String): HangupResponse = send("POST", "v1/calls/${segment(callId)}/hangup", emptyJson())

    suspend fun reportRing(callId: String, report: RingReport) {
        sendUnit("POST", "v1/calls/${segment(callId)}/ring-report", body(report))
    }

    /**
     * POST /v1/calls/{call_id}/quality: one connected SIP leg's audio at its end, `204`. Sent once,
     * best effort: never retried. An older server answers `404 not_found`.
     */
    suspend fun reportQuality(callId: String, report: CallQualityReport) {
        sendUnit("POST", "v1/calls/${segment(callId)}/quality", body(report))
    }

    /**
     * POST /v1/calls/{call_id}/assistant (contract 4.16): this phone sends its first ring to the
     * assistant, with the caller's given name from the phone's contacts (or none: `{}`) and the
     * ring it sends (4.2, Rings; none when Link gave the call none).
     * `503 assistant_unavailable` when Link has no working assistant: decline instead.
     */
    suspend fun sendToAssistant(callId: String, firstName: String?, ring: Int? = null): AssistantResponse =
        send("POST", "v1/calls/${segment(callId)}/assistant", body(AssistantRequest(firstName, ring)))

    /** POST /v1/calls/{call_id}/pickup (contract 4.16): takes the call over from the assistant; join as after answer. */
    suspend fun pickup(callId: String): AnswerResponse = send("POST", "v1/calls/${segment(callId)}/pickup", emptyJson())

    /** GET /v1/calls/{call_id}/live-transcript (contract 4.16): what is said while the assistant has the call. */
    suspend fun liveTranscript(callId: String): LiveTranscript = get("v1/calls/${segment(callId)}/live-transcript")

    /**
     * PUT /v1/calls/{call_id}/transcribe (contract 4.14): record this call for a transcript, or not.
     * `409 transcribe_locked` once a recorded call is connected; `404 not_found` from an older server.
     */
    suspend fun setTranscribe(callId: String, enabled: Boolean): TranscribeResponse =
        send("PUT", "v1/calls/${segment(callId)}/transcribe", body(TranscribeRequest(enabled)))

    /**
     * GET /v1/calls/{call_id}/transcript (contract 4.14): the summary and the conversation.
     * `404 not_found` for a call without one, a deleted call and an older server alike.
     */
    suspend fun transcript(callId: String): TranscriptResponse = get("v1/calls/${segment(callId)}/transcript")

    /**
     * PATCH /v1/calls/{call_id}/transcript: a segment's correction, or the summary made again.
     * `409 transcript_changed` when the segment no longer reads as expected.
     */
    suspend fun patchTranscript(callId: String, request: TranscriptPatchRequest): TranscriptResponse =
        send("PATCH", "v1/calls/${segment(callId)}/transcript", body(request))

    /** GET /v1/vocabulary: the names and words Link spells as written. */
    suspend fun vocabulary(): Vocabulary = get("v1/vocabulary")

    /** PUT /v1/vocabulary: the whole list at the version it was read; `409 vocabulary_changed`. */
    suspend fun putVocabulary(request: Vocabulary): Vocabulary = send("PUT", "v1/vocabulary", body(request))

    /** POST /v1/calls. Retries of one tap reuse [idempotencyKey]; a new tap gets a new key. */
    suspend fun placeCall(to: String, idempotencyKey: String): PlaceCallResponse =
        send("POST", "v1/calls", body(PlaceCallRequest(to)), headers = mapOf("Idempotency-Key" to idempotencyKey))

    suspend fun history(limit: Int = 50, before: String? = null): HistoryResponse {
        val url = baseUrl.newBuilder().addPathSegments("v1/history")
            .addQueryParameter("limit", limit.toString())
            .apply { if (before != null) addQueryParameter("before", before) }
            .build()
        return execute(request(url, "GET", null, auth = true, headers = emptyMap()), serializer())
    }

    /**
     * POST /v1/history/search (Link AI): the calls whose transcript or summary has [query],
     * paged like [history]. An older server answers `404`.
     */
    suspend fun searchHistory(query: String, before: String? = null): HistoryResponse =
        send("POST", "v1/history/search", body(HistorySearchRequest(query, before)))

    /** GET /v1/ai/status: this month's OpenAI use and what needs a look; an older server answers `404`. */
    suspend fun aiStatus(): AiStatus = get("v1/ai/status")

    // ---- SMS (contract 4.7, docs/sms.md section 5) ---------------------------------------

    suspend fun smsMessages(limit: Int = 50, before: String? = null): SmsMessagesResponse {
        val url = baseUrl.newBuilder().addPathSegments("v1/sms/messages")
            .addQueryParameter("limit", limit.toString())
            .apply { if (before != null) addQueryParameter("before", before) }
            .build()
        return execute(request(url, "GET", null, auth = true, headers = emptyMap()), serializer())
    }

    suspend fun smsMessage(messageId: String): SmsMessageResponse = get("v1/sms/messages/${segment(messageId)}")

    /** POST /v1/sms/messages. Every try of one send reuses [idempotencyKey], so the server sends it at most once. */
    suspend fun sendSms(request: SendSmsRequest, idempotencyKey: String): SmsMessageResponse =
        send("POST", "v1/sms/messages", body(request), headers = mapOf("Idempotency-Key" to idempotencyKey))

    suspend fun checkSms(key: String): SmsMessageResponse =
        send("POST", "v1/sms/check", body(SmsCheckRequest(key)))

    suspend fun reconcileSms(messageId: String): SmsMessageResponse =
        send("POST", "v1/sms/messages/${segment(messageId)}/reconcile", emptyJson())

    suspend fun retrySms(messageId: String): SmsMessageResponse =
        send("POST", "v1/sms/messages/${segment(messageId)}/retry", emptyJson())

    suspend fun syncSms(): SmsSyncResponse = send("POST", "v1/sms/sync", emptyJson())

    // ---- favourites (contract 4.8) -------------------------------------------------------

    suspend fun favourites(): FavouritesResponse = get("v1/favourites")

    /** 409 `favourites_changed` when [request]'s version isn't the server's: reload, re-apply, send again. */
    suspend fun putFavourites(request: FavouritesPutRequest): FavouritesResponse = send("PUT", "v1/favourites", body(request))

    // ---- Android app updates (contract 4.9) ----------------------------------------------

    /** The published release; 404 `not_found` when none is (or the server is older). */
    suspend fun androidRelease(): AndroidAppRelease = get("v1/app/android")

    /** GET /v1/app/android/apk. The caller reads and closes the streamed response; a non-2xx answer throws. */
    suspend fun androidApk(): Response {
        val response = await(client.newCall(request(url("v1/app/android/apk"), "GET", null, auth = true, headers = emptyMap())))
        if (!response.isSuccessful) response.use { throw toApiException(it) }
        return response
    }

    // ---- deletes (contract 4.6, 4.7) -------------------------------------------------------

    /** POST /v1/history/delete: 204, also when no id had an entry. An older server answers 404 `not_found`. */
    suspend fun deleteHistory(callIds: List<String>) {
        sendUnit("POST", "v1/history/delete", body(HistoryDeleteRequest(callIds)))
    }

    /** POST /v1/sms/delete: 204, also when nothing matched. An older server answers 404 `not_found`. */
    suspend fun deleteSms(request: SmsDeleteRequest) {
        sendUnit("POST", "v1/sms/delete", body(request))
    }

    // ---- Link Gateway (contract 4.10) ------------------------------------------------------

    /** GET /v1/gateway: 200 in every state; an older server answers 404 `not_found`. */
    suspend fun gateway(): Dated<GatewayStatus> = dated(request(url("v1/gateway"), "GET", null, auth = true, headers = emptyMap()), serializer())

    /**
     * POST /v1/gateway/invitation (no body; home LAN only, else 403 `gateway_lan_only`;
     * 409 `gateway_paired` while one is paired). The invitation is a secret: never store or log it.
     */
    suspend fun gatewayInvitation(): Dated<GatewayInvitation> =
        dated(request(url("v1/gateway/invitation"), "POST", ByteArray(0).toRequestBody(null), auth = true, headers = emptyMap()), serializer())

    /** POST /v1/gateway/confirmation with the claim's own [code]: 409 `gateway_not_claimed` when no such claim waits. */
    suspend fun confirmGateway(code: String): Dated<GatewayStatus> =
        dated(request(url("v1/gateway/confirmation"), "POST", body(GatewayConfirmation(code)), auth = true, headers = emptyMap()), serializer())

    /** PATCH /v1/gateway: only the switches [request] names change. */
    suspend fun setGatewaySwitches(request: GatewaySwitchesRequest): Dated<GatewayStatus> =
        dated(request(url("v1/gateway"), "PATCH", body(request), auth = true, headers = emptyMap()), serializer())

    /**
     * PATCH /v1/gateway with only `management`: one change to the Pixel's own settings against their
     * revision. `409 settings_changed` when another phone changed them first; an older Link ignores it.
     */
    suspend fun setGatewayManagement(request: GatewayManagementRequest): Dated<GatewayStatus> =
        dated(request(url("v1/gateway"), "PATCH", body(request), auth = true, headers = emptyMap()), serializer())

    /** DELETE /v1/gateway: ends the pairing, or cancels an open invitation or claim. */
    suspend fun removeGateway(): Dated<GatewayStatus> = dated(request(url("v1/gateway"), "DELETE", null, auth = true, headers = emptyMap()), serializer())

    /**
     * POST /v1/gateway/commands (contract 4.10, remote control): `202` with the new command, which
     * GET /v1/gateway's `commands.last` then follows. Refusals: `409 gateway_busy`,
     * `gateway_offline`, `gateway_calls_off`, `gateway_sms_off`, `gateway_not_paired`;
     * `422 gateway_command_unsupported`, `gateway_number_unknown`; an older server `404`.
     */
    suspend fun gatewayCommand(kind: String): GatewayCommand = send("POST", "v1/gateway/commands", body(GatewayCommandRequest(kind)))

    /** GET /v1/gateway/logs: the Pixel's last upload; `404 gateway_logs_none` before any (and `404 not_found` from an older server). */
    suspend fun gatewayLogs(): GatewayLogs = get("v1/gateway/logs")

    /** GET /v1/gateway/timing: recent calls through the Pixel; `{"calls": []}` when none, `404` from an older server. */
    suspend fun gatewayTiming(): GatewayTiming = get("v1/gateway/timing")

    // ---- the server page (contract 4.17) ----------------------------------------------------

    /** GET /v1/activity, newest first; [before] is the id of the oldest event the app has. An older server answers `404`. */
    suspend fun activity(limit: Int = 50, before: String? = null): ActivityResponse {
        val url = baseUrl.newBuilder().addPathSegments("v1/activity")
            .addQueryParameter("limit", limit.toString())
            .apply { if (before != null) addQueryParameter("before", before) }
            .build()
        return execute(request(url, "GET", null, auth = true, headers = emptyMap()), serializer())
    }

    /** GET /v1/releases: what is published for the Link app and the Link Gateway. */
    suspend fun releases(): ReleasesResponse = get("v1/releases")

    /** GET /v1/backups: the last good backup and the recent ones, as Proxmox's hook told Link. */
    suspend fun backups(): BackupsResponse = get("v1/backups")

    /**
     * POST /v1/server/restart (behind this phone's own check): `202`. `409 calls_active` while a
     * call runs, `429 restart_too_soon` with `retry_after_s` within a minute of the last one.
     */
    suspend fun restartServer(target: String): RestartResponse = send("POST", "v1/server/restart", body(RestartRequest(target)))

    // ---- the assistant's voices (contract 4.18) --------------------------------------------

    /** GET /v1/assistant/voices; an older server answers `404`. */
    suspend fun assistantVoices(): AssistantVoicesResponse = get("v1/assistant/voices")

    /**
     * GET /v1/assistant/voices/{voice_id}/preview: a WAV sample of the voice, read whole (a few
     * seconds of 24 kHz mono). `503 assistant_unavailable` without a working OpenAI key,
     * `503 service_unavailable` when the sample couldn't be made, `404` for a voice not offered.
     */
    suspend fun voicePreview(voiceId: String): ByteArray {
        require(voiceId.matches(VOICE_RE)) { "not a voice id" }
        val url = baseUrl.newBuilder().addPathSegments("v1/assistant/voices").addPathSegment(voiceId).addPathSegment("preview").build()
        val response = await(client.newCall(request(url, "GET", null, auth = true, headers = mapOf("Accept" to "audio/wav"))))
        return response.use {
            withContext(Dispatchers.IO) {
                if (!it.isSuccessful) throw toApiException(it)
                it.body.bytes()
            }
        }
    }

    // ---- Status (contract 4.11) ------------------------------------------------------------

    /** GET /v1/status: Link's health for the Status screen; an older server answers 404 `not_found`. */
    suspend fun status(): Dated<StatusResponse> = dated(request(url("v1/status"), "GET", null, auth = true, headers = emptyMap()), serializer())

    // ---- shared settings (docs/server-settings.md, section A) ------------------------------

    /** GET /v1/settings; an older server answers 404 `not_found`. */
    suspend fun settings(): SettingsResponse = get("v1/settings")

    /**
     * PATCH /v1/settings with only the fields changed. 409 `settings_changed` when [request]'s
     * version isn't Link's: reload, apply the change again, send it once more.
     */
    suspend fun patchSettings(request: SettingsPatchRequest): SettingsResponse = send("PATCH", "v1/settings", body(request))

    // ---- phones (contract 4.13, docs/server-settings.md section B) ---------------------------

    /** GET /v1/devices: every enrolled phone; an older server answers 404 `not_found`. */
    suspend fun devices(): Dated<DevicesResponse> = dated(request(url("v1/devices"), "GET", null, auth = true, headers = emptyMap()), serializer())

    /** PATCH /v1/devices/{id}: rename, disable or enable. 409 `device_self` for disabling this phone. */
    suspend fun updateDevice(deviceId: String, request: UpdateDeviceRequest): PhoneView =
        send("PATCH", "v1/devices/${segment(deviceId)}", body(request))

    /** POST /v1/devices/{id}/revoke (no body): 204, also for a phone already removed. */
    suspend fun revokeDevice(deviceId: String) {
        sendUnit("POST", "v1/devices/${segment(deviceId)}/revoke", ByteArray(0).toRequestBody(null))
    }

    /**
     * POST /v1/enrollment-codes: a code to add a phone (home LAN only, else 403
     * `home_lan_only`). The code is a secret: never store or log it.
     */
    suspend fun createEnrollmentCode(request: AppEnrollmentCodeRequest): Dated<EnrollmentCodeResponse> =
        dated(request(url("v1/enrollment-codes"), "POST", body(request), auth = true, headers = emptyMap()), serializer())

    // ---- WhatsApp (contract 4.20) ----------------------------------------------------------
    // Queries, texts, numbers and QR codes travel only in bodies; paths carry Link's opaque ids.
    // A send, a link, an unlink and a settings change are never replayed by the HTTP client
    // ([oneShot]): a lost answer is looked up, never sent again.

    /** GET /v1/whatsapp/status: never an error while the service is down (`unavailable`); `404` on an older server. */
    suspend fun whatsAppStatus(): WhatsAppStatus = get("v1/whatsapp/status")

    /** PATCH /v1/whatsapp/settings (home LAN only, else `403 home_lan_only`): answers the status. */
    suspend fun whatsAppSettings(patch: WhatsAppSettingsPatch): WhatsAppStatus =
        send("PATCH", "v1/whatsapp/settings", oneShot(body(patch)))

    /** POST /v1/whatsapp/link (home LAN only, no body): the current QR code. Never logged or saved. */
    suspend fun whatsAppLink(): WhatsAppLinkCode =
        send("POST", "v1/whatsapp/link", oneShot(ByteArray(0).toRequestBody(null)))

    /** POST /v1/whatsapp/unlink with the confirmation, after the person confirmed (home LAN only). */
    suspend fun whatsAppUnlink(): WhatsAppUnlinkResponse =
        send("POST", "v1/whatsapp/unlink", oneShot(body(WhatsAppUnlinkRequest())))

    suspend fun whatsAppChats(limit: Int = 50, before: String? = null): WhatsAppChatsResponse {
        val url = baseUrl.newBuilder().addPathSegments("v1/whatsapp/chats")
            .addQueryParameter("limit", limit.toString())
            .apply { if (before != null) addQueryParameter("before", before) }
            .build()
        return execute(request(url, "GET", null, auth = true, headers = emptyMap()), serializer())
    }

    suspend fun whatsAppChat(chatId: String): WhatsAppChatResponse = get("v1/whatsapp/chats/${chatSegment(chatId)}")

    suspend fun whatsAppMessages(chatId: String, limit: Int = 50, before: String? = null): WhatsAppMessagesResponse {
        val url = baseUrl.newBuilder().addPathSegments("v1/whatsapp/chats").addPathSegment(chatSegment(chatId)).addPathSegment("messages")
            .addQueryParameter("limit", limit.toString())
            .apply { if (before != null) addQueryParameter("before", before) }
            .build()
        return execute(request(url, "GET", null, auth = true, headers = emptyMap()), serializer())
    }

    /** POST …/read through one message: answers the chat with its new `unread`. */
    suspend fun whatsAppRead(chatId: String, through: String, throughSeq: Long? = null): WhatsAppChatResponse {
        messageSegment(through)
        return send("POST", "v1/whatsapp/chats/${chatSegment(chatId)}/read", body(WhatsAppReadRequest(through, throughSeq)))
    }

    /** PUT …/typing: always `204`. */
    suspend fun whatsAppTyping(chatId: String, state: String) {
        sendUnit("PUT", "v1/whatsapp/chats/${chatSegment(chatId)}/typing", body(WhatsAppTypingRequest(state)))
    }

    /**
     * POST /v1/whatsapp/messages with the message's own [idempotencyKey], kept until its outcome is
     * known. `201` acknowledged, `202` queued, sending or uncertain. A `4xx` refusal means not
     * sent, except lost access (`401` or `403 device_disabled`), timeouts and `410`. Those, a `5xx`
     * and no answer stay uncertain and are only looked up.
     */
    suspend fun whatsAppSend(request: SendWhatsAppRequest, idempotencyKey: String): WhatsAppMessageResponse =
        send("POST", "v1/whatsapp/messages", oneShot(body(request)), headers = mapOf("Idempotency-Key" to segment(idempotencyKey)))

    /**
     * POST /v1/whatsapp/photos: one photo and its caption, with its own [idempotencyKey], answered
     * and looked up (`GET /v1/whatsapp/sends/{key}`) exactly as [whatsAppSend]. Never replayed.
     */
    suspend fun whatsAppSendPhoto(request: SendWhatsAppPhotoRequest, idempotencyKey: String): WhatsAppMessageResponse {
        chatSegment(request.chatId)
        return send("POST", "v1/whatsapp/photos", oneShot(body(request)), headers = mapOf("Idempotency-Key" to segment(idempotencyKey)))
    }

    /** GET /v1/whatsapp/messages/{message_id}/photo: the JPEG, base64, for memory only. `404` when it is gone. */
    suspend fun whatsAppPhoto(messageId: String): WhatsAppPhoto = get("v1/whatsapp/messages/${messageSegment(messageId)}/photo")

    /**
     * POST /v1/whatsapp/chats/{chat_id}/suggestions for one inbound text: the server sends the
     * chat's recent text to OpenAI. Only when this phone's Reply suggestions are on.
     */
    suspend fun whatsAppSuggestions(chatId: String, messageId: String): WhatsAppSuggestions {
        messageSegment(messageId)
        return send("POST", "v1/whatsapp/chats/${chatSegment(chatId)}/suggestions", body(WhatsAppSuggestionsRequest(messageId)))
    }

    /** GET /v1/whatsapp/messages/{message_id}: one message (Check now). Never sends. */
    suspend fun whatsAppMessage(messageId: String): WhatsAppMessageResponse = get("v1/whatsapp/messages/${messageSegment(messageId)}")

    /**
     * GET /v1/whatsapp/sends/{key}: this phone's send with that key; never sends. `404 not_found`
     * fences the key, so Link never sends it: proof of no send only within its 7 days, on this
     * enrollment, for the account linked when it was sent. `410 whatsapp_resync_required`
     * proves nothing (the record is gone).
     */
    suspend fun whatsAppSendLookup(idempotencyKey: String): WhatsAppMessageResponse = get("v1/whatsapp/sends/${segment(idempotencyKey)}")

    /** POST /v1/whatsapp/search: the query in the body, never in the URL. */
    suspend fun whatsAppSearch(request: WhatsAppSearchRequest): WhatsAppSearchResponse = send("POST", "v1/whatsapp/search", body(request))

    /** POST /v1/whatsapp/lookup: one number the person typed or picked. */
    suspend fun whatsAppLookup(to: String): WhatsAppLookupResponse = send("POST", "v1/whatsapp/lookup", body(WhatsAppLookupRequest(to)))

    /** GET /v1/whatsapp/changes since a cursor; `410 whatsapp_resync_required` starts again. */
    suspend fun whatsAppChanges(since: String, limit: Int = 200): WhatsAppChanges {
        val url = baseUrl.newBuilder().addPathSegments("v1/whatsapp/changes")
            .addQueryParameter("since", since)
            .addQueryParameter("limit", limit.toString())
            .build()
        return execute(request(url, "GET", null, auth = true, headers = emptyMap()), serializer())
    }

    /** Builds the GET /v1/events request; [EventStream] reads it. */
    fun eventsRequest(): Request = request(url("v1/events"), "GET", null, auth = true, headers = mapOf("Accept" to "text/event-stream"))

    // ---------------------------------------------------------------------

    private fun segment(id: String): String {
        require(id.matches(UUID_RE)) { "not an id" }
        return id
    }

    private fun chatSegment(id: String): String {
        require(nl.digitalpals.link.domain.WhatsAppRules.isChatId(id)) { "not a chat id" }
        return id
    }

    private fun messageSegment(id: String): String {
        require(nl.digitalpals.link.domain.WhatsAppRules.isMessageId(id)) { "not a message id" }
        return id
    }

    private fun url(path: String): HttpUrl = baseUrl.newBuilder().addPathSegments(path).build()

    private inline fun <reified T> body(value: T): RequestBody =
        LinkJson.encodeToString(serializer<T>(), value).toRequestBody(JsonType)

    // A lost response can mean a device was created or a PIN already changed.
    // Never replay that request automatically.
    private inline fun <reified T> pinBody(value: T): RequestBody = oneShot(body(value))

    /** [json] that OkHttp may write once only: it never retries the request on a dropped connection. */
    private fun oneShot(json: RequestBody): RequestBody {
        return object : RequestBody() {
            override fun contentType() = json.contentType()
            override fun contentLength() = json.contentLength()
            override fun writeTo(sink: okio.BufferedSink) = json.writeTo(sink)
            override fun isOneShot() = true
        }
    }

    private fun emptyJson(): RequestBody = "{}".toRequestBody(JsonType)

    private suspend inline fun <reified T> get(path: String, auth: Boolean = true): T =
        execute(request(url(path), "GET", null, auth, emptyMap()), serializer(), discoveryProbe = !auth)

    private suspend inline fun <reified T> send(
        method: String,
        path: String,
        body: RequestBody,
        auth: Boolean = true,
        headers: Map<String, String> = emptyMap(),
    ): T = execute(request(url(path), method, body, auth, headers), serializer())

    private suspend fun sendUnit(method: String, path: String, body: RequestBody? = null) {
        val response = await(client.newCall(request(url(path), method, body, auth = true, headers = emptyMap())))
        // An error's body is read off the main thread too.
        response.use { if (!it.isSuccessful) withContext(Dispatchers.IO) { throw toApiException(it) } }
    }

    private fun request(url: HttpUrl, method: String, body: RequestBody?, auth: Boolean, headers: Map<String, String>): Request {
        val b = Request.Builder().url(url).method(method, body)
        if (auth) {
            val t = token() ?: throw ApiException(401, "unauthorized")
            b.header("Authorization", "Bearer $t")
        }
        headers.forEach { (k, v) -> b.header(k, v) }
        return b.build()
    }

    /**
     * Sends [request] and reads its JSON answer: the body is read and decoded on the IO
     * dispatcher, so a long list (200 texts, the history) never decodes on the main
     * thread. Read whole, then decoded: kotlinx decodes a String about twice as fast as
     * the body's stream (PerfBenchmarkTest). The response is closed however this ends.
     */
    private suspend fun <T> execute(request: Request, serializer: KSerializer<T>, discoveryProbe: Boolean = false): T {
        val response = await(client.newCall(request))
        return response.use {
            withContext(Dispatchers.IO) {
                // An untrusted LAN peer can answer a probe. Bound success and error
                // bodies after decompression, including responses without Content-Length.
                if (discoveryProbe && it.body.source().request(4097L)) throw IOException("oversize discovery response")
                if (!it.isSuccessful) throw toApiException(it)
                LinkJson.decodeFromString(serializer, it.body.string())
            }
        }
    }

    /** As [execute], with the answer's `Date` header. */
    private suspend fun <T> dated(request: Request, serializer: KSerializer<T>): Dated<T> {
        val response = await(client.newCall(request))
        return response.use {
            withContext(Dispatchers.IO) {
                if (!it.isSuccessful) throw toApiException(it)
                val date = runCatching { it.headers.getDate("Date")?.toInstant() }.getOrNull()
                Dated(LinkJson.decodeFromString(serializer, it.body.string()), date)
            }
        }
    }

    private suspend fun await(call: Call): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                cont.resume(response) { _, value, _ -> value.close() }
            }
        })
    }

    companion object {
        private val UUID_RE = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

        /** A voice id as GET /v1/assistant/voices lists them (`cedar`): one path segment. */
        private val VOICE_RE = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")

        fun toApiException(response: Response): ApiException {
            val text = runCatching { response.body.string() }.getOrDefault("")
            val body = runCatching { LinkJson.decodeFromString(ErrorResponse.serializer(), text).error }.getOrNull()
            val retryHeader = response.header("Retry-After")?.toIntOrNull()
            return ApiException(
                httpStatus = response.code,
                code = body?.code ?: "http_${response.code}",
                field = body?.field,
                retryAfterS = body?.retryAfterS ?: retryHeader,
            )
        }
    }
}
