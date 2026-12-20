package nl.digitalpals.link.domain

/**
 * A decoded `whatsapp.received` FCM data message (contract 5.8; fixture
 * push_fcm_whatsapp_received.json): only the opaque chat with a new message.
 * Parsed apart from [PushMessage], whose [PushMessage.parse] returns null for
 * it, so a WhatsApp push can never reach [PushPolicy] and ring. The app reads
 * GET /v1/whatsapp/changes and posts its own notification for the chat.
 */
data class WhatsAppPush(val chatId: String, val expiresAtS: Long, val sentAtMs: Long) {
    /** Once per (chat, sent time): the contract's delivery id entity is `<chat_id>:<sent_at_ms>`. */
    val dedupeKey: String get() = "$chatId|$sentAtMs|$KIND"

    companion object {
        const val KIND = "whatsapp.received"

        /**
         * Null for anything else: an unknown `v`, a bad chat id or time, or a call's or SMS's
         * field (contract PushMessage.Validate). Fields it doesn't know are ignored.
         */
        fun parse(data: Map<String, String>): WhatsAppPush? {
            if (data["v"] != "1" || data["kind"] != KIND) return null
            if (NEVER.any { it in data }) return null
            val chatId = data["chat_id"]?.takeIf { WhatsAppRules.isChatId(it) } ?: return null
            val expires = data["expires_at"]?.let(::wholeNumber) ?: return null
            val sent = data["sent_at_ms"]?.let(::wholeNumber) ?: return null
            return WhatsAppPush(chatId, expires, sent)
        }

        private val NEVER = setOf("call_id", "message_id", "reason", "caller")

        private fun wholeNumber(s: String): Long? =
            s.takeIf { it.all { c -> c in '0'..'9' } }?.toLongOrNull()?.takeIf { it > 0 }
    }
}
