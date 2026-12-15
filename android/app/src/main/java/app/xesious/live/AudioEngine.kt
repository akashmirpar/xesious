package app.xesious.live

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor

/**
 * The microphone, read by the app itself: 16 kHz, mono, 16-bit, in pieces of 100 ms,
 * which is exactly what the /live page makes from a browser's mic. Each piece is handed
 * to [onPiece] on the engine's own thread.
 *
 * How the mic is opened matters to whatever else is playing:
 *  - VOICE_RECOGNITION: the plain mic. Music keeps its quality, over Bluetooth too.
 *  - VOICE_COMMUNICATION: the phone's echo-cancelling mic, as in a call. It keeps the
 *    assistant's own voice on the loudspeaker out of what is heard.
 * [setSource] changes it; the mic is reopened on the next piece (a gap of well under
 * 100 ms on the phones this was written for; unmeasured on others).
 */
class AudioEngine(
    private val onPiece: (pcm: ByteArray) -> Unit,
    private val log: (String) -> Unit,
) {
    @Volatile private var running = false
    @Volatile private var wanted = MediaRecorder.AudioSource.VOICE_RECOGNITION
    private var thread: Thread? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "xesious-mic").also { it.start() }
    }

    fun stop() {
        running = false
        thread?.join(1500)
        thread = null
    }

    /** MediaRecorder.AudioSource.VOICE_RECOGNITION or VOICE_COMMUNICATION. */
    fun setSource(source: Int) {
        wanted = source
    }

    private class Open(val rec: AudioRecord, val aec: AcousticEchoCanceler?, val ns: NoiseSuppressor?) {
        fun close() {
            try { rec.stop() } catch (_: IllegalStateException) {}
            aec?.release()
            ns?.release()
            rec.release()
        }
    }

    // The permission is asked for by MainActivity before the service ever starts.
    @SuppressLint("MissingPermission")
    private fun open(source: Int): Open? {
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) return null
        val rec = try {
            AudioRecord(source, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, PIECE * 4))
        } catch (e: IllegalArgumentException) {
            return null
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return null
        }
        var aec: AcousticEchoCanceler? = null
        var ns: NoiseSuppressor? = null
        if (source == MediaRecorder.AudioSource.VOICE_COMMUNICATION) {
            if (AcousticEchoCanceler.isAvailable()) aec = AcousticEchoCanceler.create(rec.audioSessionId)?.also { it.setEnabled(true) }
            if (NoiseSuppressor.isAvailable()) ns = NoiseSuppressor.create(rec.audioSessionId)?.also { it.setEnabled(true) }
        }
        try {
            rec.startRecording()
        } catch (e: IllegalStateException) {
            aec?.release(); ns?.release(); rec.release()
            return null
        }
        log("mic opened: ${if (source == MediaRecorder.AudioSource.VOICE_COMMUNICATION) "echo-cancelling" else "plain"}, echo canceller ${if (aec != null) "on" else "none"}")
        return Open(rec, aec, ns)
    }

    private fun loop() {
        var open: Open? = null
        var source = -1
        val buf = ByteArray(PIECE)
        try {
            while (running) {
                if (open == null || source != wanted) {
                    open?.close()
                    source = wanted
                    open = open(source)
                    if (open == null) {
                        log("the mic could not be opened; trying again")
                        source = -1
                        sleep(700)
                        continue
                    }
                }
                val o = open ?: continue
                var got = 0
                while (got < PIECE && running) {
                    val n = o.rec.read(buf, got, PIECE - got)
                    if (n <= 0) { got = -1; break }
                    got += n
                }
                if (got == PIECE) {
                    onPiece(buf.copyOf())
                } else if (got < 0) {
                    // taken by a call, or the device went away: open it again
                    o.close()
                    open = null
                    sleep(300)
                }
            }
        } finally {
            open?.close()
        }
    }

    private fun sleep(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) {}
    }

    companion object {
        const val RATE = 16000
        /** One piece: 100 ms, 1600 samples, 3200 bytes. */
        const val PIECE = 3200
        const val PIECE_SAMPLES = PIECE / 2
    }
}
