package nl.digitalpals.link.gateway.contract

import kotlinx.serialization.Serializable

/*
 * Remote control (contract README, "Remote control"): Link asks this Pixel to do one thing through
 * the challenge, and the Pixel says how it went in a later report. Fixed words only, both ways.
 */

/** The [READS_HEADER] token for [Challenge.command]: this Gateway runs restart, check_update and send_logs. */
const val COMMAND_READ = "command"
/** Listed beside [COMMAND_READ] while this Gateway can also run reconnect now: its root helper runs. */
const val RECONNECT_READ = "reconnect"
/** The [ACCEPTS_HEADER] token for [Report.command]. */
const val COMMAND_FIELD = "command"
/** Where this Pixel uploads its recent diagnostic lines after a send_logs command. */
const val LOGS_PATH = "/gateway/v1/logs"
const val MAX_LOGS_BYTES = 16 * 1024
const val MAX_LOG_LINES = 300
const val MAX_LOG_TEXT = 160
/** The longest run of digits a line may hold, so no phone number can ride along in one. */
const val MAX_LOG_DIGITS = 7
/** The last Unix millisecond a line may carry (9999-12-31). */
const val MAX_LOG_AT = 253_402_300_799_999L

/** What Link asks this Pixel to do. Link runs test calls and texts itself: they never reach the Pixel. */
@Serializable
enum class CommandKind { restart, reconnect, check_update, send_logs }

/** How this Pixel ran a command. */
@Serializable
enum class CommandOutcome {
    /** Done: restarted, reconnected, or the logs uploaded. */
    done,
    /** Not idle: a call, or texts waiting. */
    busy,
    /** Reconnect without the root helper. */
    no_root,
    /** Tried and failed. */
    failed,
    /** Update check: no newer Gateway. */
    up_to_date,
    /** Update check: downloaded and checked, installs once this Pixel is idle. */
    update_waiting,
    /** Update check: handed to Android's installer. */
    update_installing,
    /** This Gateway can't: a test build for an update check. */
    unsupported,
}

/** A command's ID: 16 lowercase hex characters, random, never secret. Each runs at most once. */
fun commandId(id: String) = id.length == 16 && id.all { it in '0'..'9' || it in 'a'..'f' }

/** The challenge's last field, only for a poll that listed [COMMAND_READ]: the command to run, again in each challenge until its outcome arrives. */
@Serializable
class Command(val id: String, val kind: CommandKind) {
    init { require(commandId(id)) }
}

/** The report's last field, only for a Link whose poll answer lists [COMMAND_FIELD]. */
@Serializable
class CommandResult(val id: String, val outcome: CommandOutcome) {
    init { require(commandId(id)) }
}

/**
 * What people put between a phone number's digits ("+31 6 1234 5678", "06-1234 5678"): they
 * neither end a run of digits nor count in it. The same as Link's LogDigitSeparators.
 */
const val LOG_DIGIT_SEPARATORS = " -.()/+"

/**
 * A diagnostic line's text: 1–160 printable ASCII characters other than `<`, `>` and `&`, without a
 * run of more than [MAX_LOG_DIGITS] digits, counted across [LOG_DIGIT_SEPARATORS]. Gateway writes
 * fixed words only; the digit rule keeps a phone number out even if one slipped in, also one written
 * with spaces or dashes. `<`, `>` and `&` are left out because Link's encoder escapes them and this
 * one doesn't, so Link's canonical check would refuse the whole upload. The same rule as Link's
 * LogText.
 */
fun logText(text: String): Boolean {
    if (text.isEmpty() || text.length > MAX_LOG_TEXT) return false
    var run = 0
    for (c in text) {
        when {
            c.code !in 0x20..0x7e || c == '<' || c == '>' || c == '&' -> return false
            c in '0'..'9' -> if (++run > MAX_LOG_DIGITS) return false
            c in LOG_DIGIT_SEPARATORS -> {}
            else -> run = 0
        }
    }
    return true
}

/** One diagnostic line: when this Pixel wrote it (wall clock, Unix milliseconds) and its fixed words. */
@Serializable
class LogLine(val at: Long, val text: String) {
    init { require(at in 1..MAX_LOG_AT && logText(text)) }
}

/** The upload to [LOGS_PATH]: the pairing's binding, this Gateway's version and its recent lines, oldest first. */
@Serializable
class Logs(val binding: String, val version: String? = null, val lines: List<LogLine>) : Message {
    init {
        require(token(binding) && (version == null || gatewayVersion(version) == version))
        require(lines.size in 1..MAX_LOG_LINES)
    }

    companion object {
        /** The newest of [lines] that fit [MAX_LOGS_BYTES] and [MAX_LOG_LINES], oldest first; null for none. */
        fun fitting(binding: String, version: String?, lines: List<LogLine>): Logs? {
            var kept = lines.takeLast(MAX_LOG_LINES)
            while (kept.isNotEmpty()) {
                val logs = Logs(binding, version, kept)
                val size = encode(logs).size
                if (size <= MAX_LOGS_BYTES) return logs
                // Drop at least the share that's over, oldest first.
                val over = size - MAX_LOGS_BYTES
                kept = kept.drop(maxOf(1, over * kept.size / size + 1))
            }
            return null
        }
    }
}
