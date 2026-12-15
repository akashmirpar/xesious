package app.xesious.live

import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * The wake word's speech model: the same file the /live page uses in a browser, fetched
 * once from the bridge's own server (/kws/…, put there by live/kws-setup.sh) and kept
 * unpacked in the app's files. About 40 MB to download, 70 MB on the phone.
 *
 * The server packs that file itself, so its bytes differ from one server to another and
 * there is no checksum to pin here: it comes over HTTPS from the address the call is on,
 * its size is compared with what the page was told, and the unpacked model must have its
 * main file.
 */
class ModelStore(private val root: File) {

    /** The unpacked model's folder if it is here already, else null. */
    fun ready(name: String): File? {
        val dir = File(root, safe(name))
        return if (File(dir, DONE).exists()) modelDir(dir) else null
    }

    /**
     * Fetches and unpacks the model. Blocking: call it off the main thread.
     * @param url where the .tar.gz is
     * @param name what to keep it as (the file's name)
     * @param bytes its size as the server said, or 0 when unknown
     * @param progress percent fetched, 0–100, at most once per percent
     */
    @Throws(IOException::class)
    fun fetch(url: String, name: String, bytes: Long, progress: (Int) -> Unit): File {
        ready(name)?.let { return it }
        root.mkdirs()
        val dir = File(root, safe(name))
        val tmp = File(root, safe(name) + ".part")
        val unpack = File(root, safe(name) + ".unpack")
        tmp.delete(); unpack.deleteRecursively(); dir.deleteRecursively()

        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 20_000
        c.readTimeout = 30_000
        try {
            if (c.responseCode != 200) throw IOException("the model: HTTP ${c.responseCode}")
            val total = if (bytes > 0) bytes else c.contentLengthLong
            var got = 0L
            var said = -1
            c.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        got += n
                        if (total > 0) {
                            val pct = (got * 100 / total).toInt().coerceIn(0, 100)
                            if (pct != said) { said = pct; progress(pct) }
                        }
                    }
                }
            }
            if (bytes > 0 && got != bytes) throw IOException("the model: $got bytes came, $bytes expected")
        } finally {
            c.disconnect()
        }

        unpack.mkdirs()
        tmp.inputStream().use { untarGz(it, unpack) }
        tmp.delete()
        if (modelDir(unpack) == null) {
            unpack.deleteRecursively()
            throw IOException("the model: no am/final.mdl in what was unpacked")
        }
        if (!unpack.renameTo(dir)) throw IOException("the model: could not be put in place")
        File(dir, DONE).writeText("ok")
        return modelDir(dir) ?: throw IOException("the model: gone after unpacking")
    }

    /** The folder that holds am/final.mdl: the archive has one folder at its top. */
    private fun modelDir(dir: File): File? {
        if (File(dir, "am/final.mdl").exists()) return dir
        return dir.listFiles()?.firstOrNull { it.isDirectory && File(it, "am/final.mdl").exists() }
    }

    private fun safe(name: String): String = name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)

    // A plain tar reader: 512-byte headers, the file's bytes, padding to the next 512.
    // Only folders and ordinary files are written; anything else in an archive is passed over.
    private fun untarGz(input: InputStream, dest: File) {
        val gz = GZIPInputStream(BufferedInputStream(input))
        val destPath = dest.canonicalPath
        val header = ByteArray(512)
        while (true) {
            if (!readFully(gz, header)) break
            if (header.all { it == 0.toByte() }) break
            val name = text(header, 0, 100)
            val prefix = text(header, 345, 155)
            val size = text(header, 124, 12).trim().toLongOrNull(8) ?: 0L
            val type = header[156].toInt()
            val path = if (prefix.isNotEmpty()) "$prefix/$name" else name
            val out = File(dest, path).canonicalFile
            // nothing may land outside the folder being unpacked into
            val inside = out.path == destPath || out.path.startsWith(destPath + File.separator)
            when {
                !inside -> skip(gz, size)
                type == '5'.code -> out.mkdirs()
                type == '0'.code || type == 0 -> {
                    out.parentFile?.mkdirs()
                    out.outputStream().use { copy(gz, it, size) }
                }
                else -> skip(gz, size)
            }
            skip(gz, (512 - size % 512) % 512)
        }
    }

    private fun text(b: ByteArray, from: Int, len: Int): String {
        var end = from
        while (end < from + len && b[end] != 0.toByte()) end++
        return String(b, from, end - from, Charsets.UTF_8)
    }

    private fun readFully(input: InputStream, buf: ByteArray): Boolean {
        var got = 0
        while (got < buf.size) {
            val n = input.read(buf, got, buf.size - got)
            if (n < 0) return false
            got += n
        }
        return true
    }

    private fun copy(input: InputStream, out: OutputStream, size: Long) {
        val buf = ByteArray(64 * 1024)
        var left = size
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) throw IOException("the model: the archive ends too soon")
            out.write(buf, 0, n)
            left -= n
        }
    }

    private fun skip(input: InputStream, size: Long) {
        val buf = ByteArray(8 * 1024)
        var left = size
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) return
            left -= n
        }
    }

    companion object {
        private const val DONE = ".unpacked"
    }
}
