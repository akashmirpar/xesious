package app.xesious.live

import org.json.JSONException
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.io.IOException

/**
 * Listens for the wake phrases ("hey lucy") while the mic is off: Vosk, told to hear
 * only those phrases, as the /live page does in a browser (kwsRecognizer there). Nothing
 * it hears leaves the phone.
 *
 * A phrase counts when it is in a finished result and Vosk is sure enough of its first
 * word ("hey"): the word just spoken is scored at about 0.5 whatever was said, so only
 * the first is judged. That is the page's rule, kept the same so both behave alike.
 *
 * [feed] runs on the mic's thread; the rest on the main thread, hence the locks.
 */
class WakeWord(
    private val onWake: (phrase: String, conf: Double, heyAt: Long, endAt: Long) -> Unit,
    private val log: (String) -> Unit,
) {
    private var model: Model? = null
    private var rec: Recognizer? = null
    private var phrases: List<String> = emptyList()
    private var need = 0.9
    // The sample (counted by the mic since it started) this recognizer's time 0 is at:
    // Vosk gives a word's time from the start of what it was fed.
    private var base = -1L

    /** Read on the main thread without waiting for a load in progress. */
    @Volatile var loaded = false
        private set

    /** Blocking (a second or two): call it off the main thread. */
    @Throws(IOException::class)
    fun load(dir: File) {
        LibVosk.setLogLevel(LogLevel.WARNINGS)
        val m = Model(dir.absolutePath)   // the slow part, outside the lock
        synchronized(this) {
            model?.close()
            model = m
            loaded = true
            fresh()
        }
    }

    @Synchronized
    fun configure(phrases: List<String>, conf: Double) {
        // Latin letters only, as the page sends them; anything else Vosk's English model can't hear.
        this.phrases = phrases.map { it.trim().lowercase() }.filter { it.matches(Regex("[a-z' ]+")) }
        need = conf
        fresh()
    }

    /** A fresh start: nothing heard before counts. Called whenever listening begins again. */
    @Synchronized
    fun fresh() {
        rec?.close()
        rec = null
        base = -1L
        val m = model ?: return
        if (phrases.isEmpty()) return
        val grammar = org.json.JSONArray(phrases + "[unk]").toString()
        rec = try {
            Recognizer(m, AudioEngine.RATE.toFloat(), grammar).also { it.setWords(true) }
        } catch (e: IOException) {
            log("wake word: the recognizer could not start: ${e.message}")
            null
        }
    }

    /**
     * One piece of mic audio. [startAt] is the sample it starts at, by the mic's count.
     */
    @Synchronized
    fun feed(pcm: ByteArray, startAt: Long) {
        val r = rec ?: return
        if (base < 0) base = startAt
        val endAt = startAt + pcm.size / 2
        val json = if (r.acceptWaveForm(pcm, pcm.size)) {
            r.result
        } else {
            // The phrase in a partial result: ask for the final one, which has the confidences.
            val partial = try { JSONObject(r.partialResult).optString("partial") } catch (e: JSONException) { "" }
            if (phrases.none { partial.contains(it) }) return
            // Word times keep counting from the start of the stream across results;
            // CallService checks the time it is given against the audio it kept anyway.
            r.finalResult
        }
        check(json, endAt)
    }

    private fun check(json: String, endAt: Long) {
        val words = try { JSONObject(json).optJSONArray("result") } catch (e: JSONException) { null } ?: return
        for (p in phrases) {
            val pw = p.split(" ")
            var i = 0
            while (i + pw.size <= words.length()) {
                var same = true
                for (j in pw.indices) {
                    if (words.optJSONObject(i + j)?.optString("word") != pw[j]) { same = false; break }
                }
                if (same) {
                    val first = words.optJSONObject(i) ?: break
                    val conf = first.optDouble("conf", 0.0)
                    if (conf >= need) {
                        val heyAt = base + (first.optDouble("start", 0.0) * AudioEngine.RATE).toLong()
                        log("wake word: \"$p\" heard, sure of its first word to $conf")
                        onWake(p, conf, heyAt, endAt)
                        return
                    }
                    log("wake word: \"$p\" heard, but only $conf sure (needs $need)")
                }
                i++
            }
        }
    }

    @Synchronized
    fun close() {
        rec?.close()
        rec = null
        model?.close()
        model = null
        loaded = false
    }
}
