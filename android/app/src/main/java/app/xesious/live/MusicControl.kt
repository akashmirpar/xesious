package app.xesious.live

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent

/**
 * Pausing the other apps' music and letting it play again.
 *
 * Android's way is "audio focus": the app asks for it for a short while, players that
 * follow the rules pause, and when the app gives it back they resume by themselves. It
 * is asked for as transient, which is what makes them resume.
 *
 * Some players go on playing regardless. For those there is a second way, off unless
 * the setting is on ([Prefs.keyFallback]): the pause key, then the play key. A key goes
 * to whichever player was used last, so it is pressed only when music was playing before
 * this app made a sound (a wake heard by the app itself: [hold] with cleanStart), and
 * "play" is only ever pressed after this app pressed "pause".
 *
 * All of it on the main thread.
 */
class MusicControl(
    context: Context,
    private val prefs: Prefs,
    private val log: (String) -> Unit,
) {
    private val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val handler = Handler(Looper.getMainLooper())

    private var held = false
    private var keysThisCycle = false   // this player needed the key: until the cycle ends
    private var keyPaused = false       // "pause" was pressed and "play" not yet
    private var check: Runnable? = null

    private val request: AudioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        .setOnAudioFocusChangeListener({ change -> log("audio focus changed: $change") }, handler)
        .build()

    val holding: Boolean get() = held

    /**
     * Pause the music. [cleanStart]: this is the start of a request and this app has
     * made no sound yet, so "is music playing?" can be trusted.
     */
    fun hold(cleanStart: Boolean) {
        val wasPlaying = cleanStart && am.isMusicActive
        if (!held) {
            val r = am.requestAudioFocus(request)
            held = r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            log(if (held) "music: asked to pause (music playing: ${am.isMusicActive})" else "music: Android refused the request ($r)")
        }
        if (keysThisCycle && !keyPaused) {
            key(KeyEvent.KEYCODE_MEDIA_PAUSE); keyPaused = true
        } else if (prefs.keyFallback && wasPlaying && !keysThisCycle) {
            check?.let { handler.removeCallbacks(it) }
            val c = Runnable {
                check = null
                if (held && am.isMusicActive) {
                    log("music: still playing, pressing its pause key")
                    keysThisCycle = true
                    key(KeyEvent.KEYCODE_MEDIA_PAUSE); keyPaused = true
                }
            }
            check = c
            handler.postDelayed(c, 400)
        }
    }

    /** Let the music play again. [endOfCycle]: the request and its answer are over. */
    fun release(endOfCycle: Boolean) {
        check?.let { handler.removeCallbacks(it) }
        check = null
        if (held) {
            am.abandonAudioFocusRequest(request)
            held = false
            log("music: may play again")
        }
        if (keyPaused) {
            key(KeyEvent.KEYCODE_MEDIA_PLAY); keyPaused = false
        }
        if (endOfCycle) keysThisCycle = false
    }

    private fun key(code: Int) {
        val t = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
        am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
    }
}
