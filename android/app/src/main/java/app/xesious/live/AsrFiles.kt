package app.xesious.live

import android.content.Context
import java.io.File
import java.io.IOException

/**
 * The model files for [PhoneAsr]: packed in the app (android/asr-setup.sh), and copied
 * out once for each version of it, since the library reads them as files.
 */
object AsrFiles {
    private const val ASSETS = "asr"

    /** This build of the app has them (a build without asr-setup.sh has not). */
    fun available(c: Context): Boolean = try {
        c.assets.list(ASSETS)?.any { it.endsWith(".tzf") } == true
    } catch (e: IOException) {
        false
    }

    /** Call from a thread that may wait: the first time it copies ~45 MB. */
    fun ready(c: Context): File {
        val root = File(c.filesDir, ASSETS)
        val version = c.packageManager.getPackageInfo(c.packageName, 0).let { "${it.longVersionCode}-${it.lastUpdateTime}" }
        val dir = File(root, version)
        if (dir.isDirectory) return dir
        root.deleteRecursively()        // an earlier version's, or a copy cut short
        val part = File(root, "$version.part")
        if (!part.mkdirs()) throw IOException("no place for the models")
        for (name in c.assets.list(ASSETS).orEmpty()) {
            c.assets.open("$ASSETS/$name").use { i -> File(part, name).outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
        }
        if (!part.renameTo(dir)) throw IOException("could not put the models in place")
        return dir
    }
}
