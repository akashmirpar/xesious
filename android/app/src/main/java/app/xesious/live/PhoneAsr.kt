package app.xesious.live

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

/**
 * The call heard on this phone: tinyasr, built into the app (live/tinyasr/src/phone.rs,
 * android/asr-setup.sh). The page gives it the mic's audio and gets back lines of JSON,
 * which go on to the server; the audio stays here.
 *
 * All of it runs on one thread of its own, in the order asked. Audio that comes while the
 * models load (about a second, once) waits its turn. Nothing here is Android's, so it is
 * tested on a computer as well (PhoneAsrTest).
 *
 * @param models puts the model files in place if need be, and says where they are
 * @param say what it heard, for the session [start] was given: one or more lines
 */
class PhoneAsr(
    private val models: () -> File,
    private val say: (id: Int, lines: String) -> Unit,
    private val log: (String) -> Unit,
) {
    /** The library's calls, as in phone.rs. */
    @Suppress("FunctionName")
    interface Lib : Library {
        fun xasr_load(dir: String, threads: Int): Int
        fun xasr_open(dir: String, langs: String, hot: String, threads: Int, beam: Int, lowCpu: Int): Pointer?
        fun xasr_push(p: Pointer, pcm: ByteArray, bytes: Int)
        fun xasr_finish(p: Pointer)
        fun xasr_hot(p: Pointer, hot: String)
        fun xasr_take(p: Pointer): Pointer?
        fun xasr_free(s: Pointer)
        fun xasr_close(p: Pointer)
    }

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "xesious-asr").also { it.priority = Thread.NORM_PRIORITY + 2 }
    }
    private val waiting = AtomicInteger()       // audio pieces not yet heard

    // Used by its own thread only.
    private var lib: Lib? = null
    private var p: Pointer? = null
    private var id = 0
    private var held = ""                       // partial lines not sent yet, while it catches up
    private var dropped = 0
    // how it goes, for the log
    private var heardMs = 0L
    private var workNs = 0L
    private var slowestNs = 0L
    private var endNs = 0L
    private var ends = 0

    /** Begins afresh: [languages] (the first is heard), and the words to expect. */
    fun start(id: Int, languages: List<String>, terms: List<String>) = later {
        close()
        this.id = id
        try {
            val t = System.nanoTime()
            val dir = models()
            val l = lib ?: Native.load(LIB, Lib::class.java, mapOf(Library.OPTION_STRING_ENCODING to "UTF-8")).also { lib = it }
            p = l.xasr_open(dir.path, languages.joinToString(","), terms.joinToString("\n"), THREADS, BEAM, 0)
            take()
            log("hearing on the phone: ready in ${(System.nanoTime() - t) / 1_000_000} ms")
        } catch (e: Throwable) {        // no library for this phone is an Error, not an Exception
            fail(e)
        }
    }

    /** 16 kHz, 16-bit, one voice. */
    fun audio(pcm: ByteArray) {
        waiting.incrementAndGet()
        later {
            val behind = waiting.decrementAndGet()
            val h = p
            if (h == null) return@later
            // Far behind (the phone is very busy): what is newest matters most.
            if (behind > MAX_WAITING) { dropped++; return@later }
            val t = System.nanoTime()
            lib!!.xasr_push(h, pcm, pcm.size)
            val took = System.nanoTime() - t
            workNs += took; slowestNs = maxOf(slowestNs, took); heardMs += pcm.size / 32
            take(more = behind > 0)
            if (heardMs >= REPORT_MS) report()
        }
    }

    /** What was said until now is a whole piece: its words, then {"t":"fin"}. */
    fun end() = later {
        val h = p ?: return@later
        val t = System.nanoTime()
        lib!!.xasr_finish(h)
        val took = System.nanoTime() - t
        workNs += took; endNs += took; ends++
        take()
    }

    fun terms(words: List<String>) = later { p?.let { lib!!.xasr_hot(it, words.joinToString("\n")) } }

    /** The models stay loaded, for the next call. */
    fun stop() = later { close() }

    fun shutdown() {
        stop()
        worker.shutdown()
    }

    private fun later(job: () -> Unit) {
        try {
            worker.execute { try { job() } catch (e: Throwable) { fail(e) } }
        } catch (e: RejectedExecutionException) {
            // shut down: the call has ended
        }
    }

    private fun take(more: Boolean = false) {
        val l = lib ?: return
        val s = p?.let { l.xasr_take(it) }
        if (s != null) {
            held += s.getString(0, "UTF-8")
            l.xasr_free(s)
        }
        held = compact(held)
        // Catching up: words that are about to change again are not worth a message.
        if (held.isEmpty() || (more && held.lineSequence().all { it.isEmpty() || it.startsWith(PARTIAL) })) return
        val out = held
        held = ""
        say(id, out)
    }

    private fun close() {
        if (heardMs > 0) report()
        p?.let { lib?.xasr_close(it) }
        p = null
        held = ""
    }

    private fun fail(e: Throwable) {
        p = null                        // not closed: it may be what failed
        held = ""
        val why = "${e.javaClass.simpleName}: ${e.message}".map { if (it < ' ' || it == '"' || it == '\\') ' ' else it }.joinToString("").take(200)
        log("hearing on the phone failed: $why")
        say(id, """{"t":"error","fatal":true,"msg":"$why"}""" + "\n")
    }

    private fun report() {
        val work = workNs / 1_000_000
        log(
            "hearing on the phone: ${heardMs / 1000} s heard with $work ms of work (${100 * work / heardMs}% of the time), slowest piece ${slowestNs / 1_000_000} ms" +
                (if (ends > 0) ", $ends ends in ${endNs / 1_000_000 / ends} ms each" else "") +
                (if (dropped > 0) ", $dropped pieces dropped: too far behind" else ""),
        )
        heardMs = 0; workNs = 0; slowestNs = 0; endNs = 0; ends = 0; dropped = 0
    }

    companion object {
        const val LIB = "xesious_asr"
        // Two of the phone's cores, and the full search: its makers measured it at ~48 times
        // the speed of speech on this kind of phone. On the server both are cut down.
        private const val THREADS = 2
        private const val BEAM = 4
        private const val MAX_WAITING = 300      // 30 s
        private const val REPORT_MS = 30_000L
        private const val PARTIAL = "{\"t\":\"partial\""

        /** Without the partial lines that another one, right after, replaces. */
        fun compact(lines: String): String {
            val l = lines.split("\n").filter { it.isNotEmpty() }
            return l.filterIndexed { i, s -> !(s.startsWith(PARTIAL) && l.getOrNull(i + 1)?.startsWith(PARTIAL) == true) }
                .joinToString("") { it + "\n" }
        }
    }
}
