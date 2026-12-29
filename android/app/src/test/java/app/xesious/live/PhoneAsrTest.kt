package app.xesious.live

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class PhoneAsrTest {
    private fun partial(w: String) = """{"t":"partial","lang":"en","words":[{"w":"$w","s":0.1,"e":0.2,"j":false}]}"""

    @Test
    fun `a partial that another replaces is left out, nothing else is`() {
        val commit = """{"t":"commit","lang":"en","words":[]}"""
        val heard = """{"t":"heard","s":1.00}"""
        assertEquals("${partial("b")}\n$heard\n$commit\n${partial("c")}\n", PhoneAsr.compact("${partial("a")}\n${partial("b")}\n$heard\n$commit\n${partial("c")}\n"))
        assertEquals("", PhoneAsr.compact(""))
    }

    @Test
    fun `without its models it says so once, and later requests do nothing`() {
        val said = CopyOnWriteArrayList<Pair<Int, String>>()
        val a = PhoneAsr({ throw java.io.IOException("no \"space\" left") }, { id, s -> said.add(id to s) }, {})
        a.start(3, listOf("en"), emptyList())
        a.audio(ByteArray(3200)); a.end(); a.terms(listOf("Lucy"))
        a.shutdown()
        waitFor { said.isNotEmpty() }
        Thread.sleep(200)
        assertEquals(listOf(3 to "{\"t\":\"error\",\"fatal\":true,\"msg\":\"IOException: no  space  left\"}\n"), said.toList())
    }

    /**
     * The real library and models, built for this computer. Set ASR_TEST_LIB (the folder of
     * libxesious_asr.so), ASR_TEST_MODELS and ASR_TEST_WAV (16 kHz mono, someone saying
     * ASR_TEST_WORD); skipped without them.
     */
    @Test
    fun `it hears a recording, twice over`() {
        val lib = System.getenv("ASR_TEST_LIB")
        assumeTrue("ASR_TEST_LIB is not set", !lib.isNullOrEmpty())
        System.setProperty("jna.library.path", lib!!)
        val pcm = File(System.getenv("ASR_TEST_WAV")!!).readBytes().drop(44).toByteArray()
        val word = System.getenv("ASR_TEST_WORD")!!
        val said = CopyOnWriteArrayList<Pair<Int, String>>()
        val logs = CopyOnWriteArrayList<String>()
        val a = PhoneAsr({ File(System.getenv("ASR_TEST_MODELS")!!) }, { id, s -> said.add(id to s) }, { logs.add(it) })
        for (id in 1..2) {              // a second call, with the models already loaded
            a.start(id, listOf("en"), listOf(word, "لوسی"))
            for (i in 0 until pcm.size / 3200) a.audio(pcm.copyOfRange(i * 3200, (i + 1) * 3200))
            a.end()
        }
        a.shutdown()
        waitFor { said.count { "\"t\":\"fin\"" in it.second } == 2 && logs.count { "of work" in it } == 2 }
        for (id in 1..2) {
            val lines = said.filter { it.first == id }.flatMap { it.second.trim().split("\n") }
            assertTrue(lines.first(), lines.first().startsWith("""{"t":"ready","langs":["en"]"""))
            assertTrue(lines.toString(), lines.any { it.startsWith("""{"t":"commit"""") && word in it })
            assertEquals("""{"t":"fin"}""", lines.last())
        }
        println(logs.joinToString("\n"))
    }

    private fun waitFor(ok: () -> Boolean) {
        val until = System.currentTimeMillis() + 60_000
        while (!ok()) {
            assertTrue("timed out", System.currentTimeMillis() < until)
            Thread.sleep(20)
        }
    }
}
