package nl.digitalpals.link.store

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.util.Log
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.AssistantVoice
import nl.digitalpals.link.api.AssistantVoicesResponse
import nl.digitalpals.link.api.LinkApi

/** GET /v1/assistant/voices and a voice's sample (contract 4.18), behind an interface for tests. */
interface VoicesBackend {
    suspend fun voices(): AssistantVoicesResponse
    suspend fun preview(id: String): ByteArray
}

class ApiVoicesBackend(private val api: LinkApi) : VoicesBackend {
    override suspend fun voices() = api.assistantVoices()
    override suspend fun preview(id: String) = api.voicePreview(id)
}

/** Plays a downloaded sample; a fake in tests. */
interface VoicePlayer {
    /** Plays [file] from the start, stopping anything playing; [onEnd] runs once when it ends by itself or fails. */
    fun play(file: File, onEnd: () -> Unit)

    fun stop()
}

/** [MediaPlayer] on the media stream. Runs on the main thread. */
class MediaVoicePlayer : VoicePlayer {
    private var player: MediaPlayer? = null

    override fun play(file: File, onEnd: () -> Unit) {
        stop()
        val p = MediaPlayer()
        player = p
        var ended = false
        fun end() {
            if (ended) return
            ended = true
            if (player === p) {
                player = null
                p.release()
            }
            onEnd()
        }
        try {
            p.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            p.setDataSource(file.path)
            p.setOnCompletionListener { end() }
            p.setOnErrorListener { _, _, _ ->
                end()
                true
            }
            p.setOnPreparedListener { it.start() }
            p.prepareAsync()
        } catch (e: IOException) {
            Log.w(TAG, "sample won't play: ${e.javaClass.simpleName}")
            end()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "sample won't play: ${e.javaClass.simpleName}")
            end()
        }
    }

    override fun stop() {
        val p = player ?: return
        player = null
        runCatching { p.stop() }
        p.release()
    }

    private companion object {
        const val TAG = "LinkVoice"
    }
}

/** The Assistant page's Voice row: the voices Link offers and the sample playing. */
data class VoicesState(
    val voices: List<AssistantVoice> = emptyList(),
    /** Link answered at least once. */
    val loaded: Boolean = false,
    /** 404: an older Link without voices; the row shows the chosen voice's id without a play button. */
    val notFound: Boolean = false,
    /** The voice whose sample downloads. */
    val loading: String? = null,
    /** The voice whose sample plays. */
    val playing: String? = null,
    /** Why a sample didn't play. */
    val message: String? = null,
    /** The picker sheet is open. */
    val picking: Boolean = false,
) {
    fun voice(id: String?): AssistantVoice? = voices.firstOrNull { it.id == id }
}

/**
 * The receptionist's voices: reads them when the Assistant page opens ([open]); plays a voice's
 * sample on [toggle], downloading it once per voice into [dir] (the app's cache); stops on
 * [stop] (leaving the page) and at sign-out. Runs on the main thread (the app's scope).
 */
class VoicesController(
    private val scope: CoroutineScope,
    private val backend: () -> VoicesBackend?,
    private val dir: File,
    private val player: VoicePlayer,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val onUnauthorized: () -> Unit = {},
) {
    private val _state = MutableStateFlow(VoicesState())
    val state: StateFlow<VoicesState> = _state

    private var epoch = 0

    /** Bumped by every play and stop: a download that finishes after either doesn't start playing. */
    private var turn = 0

    /** The ids Link offers, for the settings change's check; empty before the first answer. */
    fun ids(): List<String> = _state.value.voices.map { it.id }

    /** The Assistant page opened: read the voices. */
    fun open() {
        val b = backend() ?: return
        val mine = epoch
        scope.launch {
            try {
                val r = b.voices()
                if (mine == epoch) _state.update { it.copy(voices = r.voices, loaded = true, notFound = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (mine != epoch) return@launch
                val api = e as? ApiException
                when {
                    api?.httpStatus == 401 -> onUnauthorized()
                    api?.httpStatus == 404 -> _state.update { it.copy(notFound = true, loaded = true) }
                    else -> Unit
                }
            }
        }
    }

    /** The play/stop button: stops [id] when it plays or downloads, else plays its sample. */
    fun toggle(id: String) {
        val s = _state.value
        if (s.playing == id || s.loading == id) {
            stop()
            return
        }
        stopPlayer()
        val mine = ++turn
        val ep = epoch
        _state.update { it.copy(loading = id, playing = null, message = null) }
        scope.launch {
            try {
                val file = sample(id)
                if (ep != epoch || mine != turn) return@launch
                _state.update { it.copy(loading = null, playing = id) }
                player.play(file) {
                    if (ep == epoch && mine == turn) _state.update { cur -> if (cur.playing == id) cur.copy(playing = null) else cur }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (ep != epoch || mine != turn) return@launch
                if ((e as? ApiException)?.httpStatus == 401) onUnauthorized()
                _state.update { it.copy(loading = null, playing = null, message = refusal(e)) }
            }
        }
    }

    /** Leaving the page, or the stop button: no sample plays. */
    fun stop() {
        stopPlayer()
        turn++
        _state.update { it.copy(loading = null, playing = null) }
    }

    fun pick(open: Boolean) = _state.update { it.copy(picking = open) }

    fun dismissMessage() = _state.update { it.copy(message = null) }

    /** Sign-out: everything goes, the samples too; late answers are dropped. */
    fun clear() {
        epoch++
        turn++
        stopPlayer()
        _state.value = VoicesState()
        scope.launch(io) { runCatching { dir.deleteRecursively() } }
    }

    private fun stopPlayer() = runCatching { player.stop() }

    /** The sample in the cache, downloaded once. */
    private suspend fun sample(id: String): File {
        val file = File(dir, "$id.wav")
        if (withContext(io) { file.length() > 0 }) return file
        val b = backend() ?: throw IOException("signed out")
        val bytes = b.preview(id)
        withContext(io) {
            dir.mkdirs()
            val tmp = File(dir, "$id.wav.part")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(file)) throw IOException("cache write failed")
        }
        return file
    }

    companion object {
        const val UNAVAILABLE = "The assistant is offline on Link, so its voice can't play now. Try again later."
        const val CANT_REACH = "Can't reach Link to fetch the voice."

        fun refusal(e: Throwable): String {
            val api = e as? ApiException ?: return CANT_REACH
            return when {
                api.code == "assistant_unavailable" || api.httpStatus == 503 -> UNAVAILABLE
                api.httpStatus == 404 -> "Link has no sample of this voice."
                else -> "Link couldn't play this voice."
            }
        }
    }
}
