package nl.digitalpals.link.gateway.pairing

import android.content.Context
import android.util.Log
import nl.digitalpals.link.gateway.CommandMark
import nl.digitalpals.link.gateway.CommandMarks
import nl.digitalpals.link.gateway.DiagnosticLog
import nl.digitalpals.link.gateway.RemoteControl
import nl.digitalpals.link.gateway.contract.CommandOutcome
import nl.digitalpals.link.gateway.contract.commandId

/**
 * Link's remote control on this Pixel (contract README, "Remote control"): one per process, so a
 * command outlives the screen or service that took it. The live loop runs the commands.
 */
internal object Remote {
    const val TAG = "LinkRemote"
    @Volatile private var instance: RemoteControl? = null

    fun get(context: Context): RemoteControl = instance ?: synchronized(this) {
        instance ?: RemoteControl(AndroidCommandMarks(context.applicationContext)) { line ->
            DiagnosticLog.add(line)
            try { Log.i(TAG, line) } catch (_: RuntimeException) { /* JVM tests without Android's log */ }
        }.also { instance = it }
    }
}

/**
 * The last command's id and outcome, device-protected so a restart before the first unlock still
 * knows them and never runs that command again. A random id and fixed words only.
 */
internal class AndroidCommandMarks(context: Context) : CommandMarks {
    private val prefs = Device.prefs(context, "command")

    override fun read(): CommandMark? {
        val id = prefs.getString(ID, null)?.takeIf(::commandId) ?: return null
        val outcome = prefs.getString(OUTCOME, null)?.let { name -> CommandOutcome.entries.firstOrNull { it.name == name } }
        return CommandMark(id, outcome, prefs.getBoolean(REPORTED, false))
    }

    override fun write(mark: CommandMark) {
        val edit = prefs.edit().putString(ID, mark.id).putBoolean(REPORTED, mark.reported)
        mark.outcome?.let { edit.putString(OUTCOME, it.name) } ?: edit.remove(OUTCOME)
        check(edit.commit())
    }

    private companion object {
        const val ID = "id"
        const val OUTCOME = "outcome"
        const val REPORTED = "reported"
    }
}
