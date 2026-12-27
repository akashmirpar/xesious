package app.xesious.live

import android.content.Context
import android.content.SharedPreferences

/**
 * What the app keeps between starts. The link is the only thing here that matters to
 * anyone else: it is the key to the call, as it is in a browser.
 */
class Prefs(context: Context) {
    private val p: SharedPreferences =
        context.getSharedPreferences("xesious", Context.MODE_PRIVATE)

    /** The /live link the call is on: https://host/<uuid>. */
    var link: String
        get() = p.getString("link", "") ?: ""
        set(v) = p.edit().putString("link", v).apply()

    /** The music plays again while Claude works, and pauses again for the answer. */
    var musicWhileThinking: Boolean
        get() = p.getBoolean("musicWhileThinking", true)
        set(v) = p.edit().putBoolean("musicWhileThinking", v).apply()

    /**
     * How the mic is opened: "auto" (see CallService.wantedSource), "recognition" (always
     * the plain mic: music over Bluetooth keeps its quality) or "communication" (always
     * the phone's echo-cancelling mic).
     */
    var micMode: String
        get() = p.getString("micMode", "auto") ?: "auto"
        set(v) = p.edit().putString("micMode", v).apply()

    /**
     * The app's own mic and wake word instead of the page's (the page's are what has
     * been used and tested; this is the way to listen without the page's code running).
     * Off: the page keeps them, and the app only does the music. Read when a page loads.
     */
    var appMic: Boolean
        get() = p.getBoolean("appMic", false)
        set(v) = p.edit().putBoolean("appMic", v).apply()

    /**
     * What hears the call: "soniox" (the cloud; tells voices apart), "tinyasr" (on the
     * server; every voice is you), or "" for the one used last. Sent to the page as the
     * call starts; the server ignores one it doesn't offer (LIVE_STT on the server).
     */
    var stt: String
        get() = p.getString("stt", "") ?: ""
        set(v) = p.edit().putString("stt", v).apply()

    /**
     * For a music app that goes on playing when asked to make room: press its pause key
     * as well. Off unless needed, since a key reaches whichever player was used last.
     */
    var keyFallback: Boolean
        get() = p.getBoolean("keyFallback", false)
        set(v) = p.edit().putBoolean("keyFallback", v).apply()

    companion object {
        private val LINK = Regex("""https://[A-Za-z0-9.-]+(?::\d+)?/[0-9a-fA-F-]{36}""")

        /** The /live link in a piece of text (a pasted or shared message), if there is one. */
        fun linkIn(text: String?): String? = text?.let { LINK.find(it)?.value }

        /** scheme://host[:port] of a link: the only address the page's bridge is given to. */
        fun originOf(link: String): String? {
            val m = Regex("""^(https://[A-Za-z0-9.-]+(?::\d+)?)/""").find(link) ?: return null
            return m.groupValues[1]
        }
    }
}
