package app.xesious.live

import android.annotation.SuppressLint
import android.widget.Toast
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.MutableContextWrapper
import android.content.pm.ServiceInfo
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Base64
import android.util.Log
import android.view.ViewGroup
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Holds the call while the phone is locked or another app is in front: the /live page
 * (in a WebView this service owns, so it outlives the screen), the mic, the wake word,
 * and the other apps' music. A foreground service, with its notification, is what
 * Android requires for a mic to be used in the background.
 *
 * The music, as asked for:
 *   wake word heard           → pause
 *   the request has gone      → play again while Claude works (a setting)
 *   the answer starts to play → pause
 *   the answer has played     → play again
 *   woken, and nothing asked  → play again
 *
 * Everything runs on the main thread except [onPiece] and [wokeOnMicThread], which run
 * on the mic's thread and touch only what is marked for it.
 */
class CallService : Service() {

    inner class LocalBinder : Binder() {
        val service: CallService get() = this@CallService
    }

    private enum class Phase { IDLE, LISTENING, THINKING, SPEAKING }

    private val binder = LocalBinder()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private lateinit var music: MusicControl
    private lateinit var bridge: Bridge
    private lateinit var store: ModelStore
    private lateinit var wrapper: MutableContextWrapper
    private var wakeLock: PowerManager.WakeLock? = null

    /** The page. The screen shows it while it is open (attachTo / detach). */
    var webView: WebView? = null
        private set

    /** Told when the call starts, ends, or its page is replaced, so the screen can follow. */
    var onChange: (() -> Unit)? = null

    private var link = ""
    private var origin = ""
    private var audio: AudioEngine? = null
    private val wake = WakeWord(::wokeOnMicThread, ::log)
    private var asr: PhoneAsr? = null          // the call heard on this phone, once the page asks for it
    private val hasAsr by lazy { AsrFiles.available(this) }

    // Used by the mic's thread.
    @Volatile private var forward = false      // mic audio goes to the page
    @Volatile private var listen = false       // the wake word is listened for
    private var samples = 0L                   // the mic's count of samples
    private val ring = ArrayDeque<Pair<Long, ByteArray>>()   // the last pieces, by sample

    // What the page said (main thread).
    private var pageStarted = false
    private var startedOnce = false            // this link's call was started: a reload starts it again by itself
    private var fresh = false                  // the person just started it: the page starts the call with the mic on
    private var pageMic = false
    private var speaking = false
    private var wakeWanted = false
    private var phrases: List<String> = emptyList()
    private var conf = 0.9
    private var phase = Phase.IDLE
    private var waitingAck = false
    private var loading = false
    private var loadPct = -1
    private var olderPage = false              // the page took the mic itself: the server has the older page
    private var appMic = false                 // this page's mic and wake word are the app's (Prefs.appMic)
    private var pageOwnsMic = true             // what the page said: it opened the mic itself
    private var shown = ""

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        music = MusicControl(this, prefs, ::log)
        bridge = Bridge(::onPage)
        store = ModelStore(File(filesDir, "wake"))
        wrapper = MutableContextWrapper(applicationContext)
        val channel = NotificationChannel(CHANNEL, "The call", NotificationManager.IMPORTANCE_LOW)
        channel.setShowBadge(false)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val l = Prefs.linkIn(intent.getStringExtra(EXTRA_LINK) ?: prefs.link)
                if (l == null) stopSelf() else start(l)
            }
            ACTION_MIC -> bridge.send(JSONObject().put("type", "button").put("name", "mic"))
            ACTION_STOP -> bridge.send(JSONObject().put("type", "button").put("name", "stop"))
            ACTION_END -> endWith(null)
            else -> if (webView == null) stopSelf()
        }
        // Not restarted by Android if it ends the app: a mic can only be started again
        // with the app on screen, so the person opens it.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        live = false
        main.removeCallbacksAndMessages(null)
        audio?.stop(); audio = null
        wake.close()
        asr?.shutdown(); asr = null
        music.release(true)
        webView?.let { destroyView(it) }; webView = null
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    // ---- the call ---------------------------------------------------------------

    private fun start(newLink: String) {
        try {
            ServiceCompat.startForeground(
                this, NOTE_ID, notification("Starting the call…"),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        } catch (e: RuntimeException) {
            // no mic permission, or started from the background
            Log.w(TAG, "could not start in the foreground", e)
            lastEnd = "Android would not let the call start (${e.javaClass.simpleName}). Open the app and try again."
            onChange?.invoke()
            stopSelf()
            return
        }
        lastEnd = null
        live = true
        shown = ""
        getSystemService(NotificationManager::class.java).cancel(END_NOTE_ID)
        if (wakeLock == null) {
            wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "xesious:call")
                .also { it.setReferenceCounted(false) }
        }
        wakeLock?.acquire(WAKE_LOCK_MS)
        if (newLink != link || webView == null) {
            if (newLink != link) startedOnce = false
            link = newLink
            // started by the person (the icon, a shared link, Start): the page starts
            // the call itself, with the mic on
            fresh = true
            load()
        }
        main.removeCallbacks(tick)
        main.post(tick)
        onChange?.invoke()
    }

    /** The End button, or the page saying its link no longer works ([why]). */
    private fun endWith(why: String?) {
        lastEnd = why
        live = false
        main.removeCallbacks(tick)
        main.removeCallbacks(quietAfterAnswer)
        forward = false; listen = false
        audio?.stop(); audio = null
        asr?.stop()
        music.release(true); phase = Phase.IDLE
        webView?.let { destroyView(it) }; webView = null
        wakeLock?.let { if (it.isHeld) it.release() }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        if (why != null) {
            getSystemService(NotificationManager::class.java).notify(END_NOTE_ID, notification("The call ended: $why", ongoing = false))
        }
        onChange?.invoke()
        stopSelf()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun load() {
        val o = Prefs.originOf(link) ?: return
        origin = o
        webView?.let { destroyView(it) }
        webView = null
        bridge.reset()
        resetPageState()
        olderPage = false

        val w = WebView(wrapper)
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true            // the page keeps this device's key there
        w.settings.mediaPlaybackRequiresUserGesture = false
        w.settings.allowFileAccess = false
        w.settings.allowContentAccess = false
        // The page's process stays as important as the app's own while it is not on screen.
        w.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        w.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                if ("${u.scheme}://${u.authority}" == origin) return false
                // a link in an answer: the browser, not this window
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: RuntimeException) {
                    log("could not open ${u.host}: ${e.message}")
                }
                return true
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                // Android ended the page's process (or it crashed): a new page, and the
                // call starts again by itself if it had been started.
                log("the page's process ended (${if (detail.didCrash()) "it crashed" else "Android stopped it"}): loading it again")
                (view.parent as? ViewGroup)?.removeView(view)
                view.destroy()
                if (view === webView) {
                    webView = null
                    main.post { if (lastEnd == null && link.isNotEmpty()) { load(); onChange?.invoke() } }
                }
                return true
            }
        }
        w.webChromeClient = object : WebChromeClient() {
            // The page opens the mic itself unless the app took it (Prefs.appMic), and a page
            // from before the app's changes always does: it gets it, for the call's own
            // address only. With an older page there is no music control.
            override fun onPermissionRequest(request: PermissionRequest) {
                val o = request.origin
                val own = "${o.scheme}://${o.authority}" == origin
                if (own && PermissionRequest.RESOURCE_AUDIO_CAPTURE in request.resources) {
                    olderPage = !bridge.connected
                    Log.i(TAG, "the page asks for the mic itself: giving it the mic")
                    request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                    refresh()
                } else {
                    request.deny()
                }
            }
        }
        if (!bridge.attach(w, origin)) {
            w.destroy()
            endWith("this phone's WebView is too old: update \"Android System WebView\" from the Play Store")
            return
        }
        webView = w
        w.loadUrl(link)
    }

    private fun destroyView(w: WebView) {
        (w.parent as? ViewGroup)?.removeView(w)
        bridge.detach(w)
        w.destroy()
    }

    /** Shows the page in the screen's [parent]. */
    fun attachTo(activity: Context, parent: ViewGroup) {
        val w = webView ?: return
        wrapper.baseContext = activity
        if (w.parent !== parent) {
            (w.parent as? ViewGroup)?.removeView(w)
            parent.addView(w, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
    }

    /** The screen is going: the page stays, held by this service. */
    fun detach() {
        val w = webView ?: return
        (w.parent as? ViewGroup)?.removeView(w)
        wrapper.baseContext = applicationContext
    }

    // ---- from the page ----------------------------------------------------------

    private fun resetPageState() {
        main.removeCallbacks(quietAfterAnswer)
        pageStarted = false; pageMic = false; speaking = false; waitingAck = false
        forward = false; listen = false
        asr?.stop()
        if (phase != Phase.IDLE || music.holding) music.release(true)
        phase = Phase.IDLE
        updateMic()
    }

    private fun onPage(view: WebView, m: JSONObject) {
        if (view !== webView) return
        when (m.optString("type")) {
            "hello" -> {
                // a new page: what the old one said no longer holds
                resetPageState()
                appMic = prefs.appMic
                // autostart: the page starts the call without its mode buttons; fresh: with
                // the mic on (a page loaded again mid-call starts with it off, waiting for
                // the wake word as before)
                bridge.send(
                    JSONObject().put("type", "hello")
                        .put("autostart", startedOnce || fresh).put("fresh", fresh && !startedOnce)
                        .put("mic", if (appMic) "app" else "page")
                        // an app built without its own hearing has nothing to offer there
                        .put("stt", if (prefs.hears == Prefs.PHONE && !hasAsr) "" else prefs.hears)
                        .put("asr", hasAsr)
                )
                log("app ready (Android ${Build.VERSION.RELEASE}, ${Build.MODEL})")
            }
            "state" -> {
                val wasMic = pageMic
                pageStarted = m.optBoolean("started")
                if (pageStarted) { startedOnce = true; fresh = false }
                pageMic = m.optBoolean("mic")
                // The page may have opened its own mic before it heard which one to use: then
                // the app's stays shut, or the phone would be recording twice.
                pageOwnsMic = m.optString("owner", "page") != "app"
                // While the page has not yet answered a wake, the audio after it keeps going.
                if (!waitingAck) forward = appMic && !pageOwnsMic && pageMic
                if (wasMic && !pageMic && phase == Phase.LISTENING) {
                    // woken, and the mic went off again with nothing asked
                    music.release(true); phase = Phase.IDLE
                }
                val sp = m.optBoolean("speaking")
                if (sp != speaking) {
                    speaking = sp
                    if (sp) speakingStarted() else speakingStopped()
                }
                listenIfWanted()
            }
            "phase" -> {
              val name = m.optString("name")
              val before = phase
              when (name) {
                // called by name with the mic on: the request is coming
                "listening" -> if (phase == Phase.IDLE) { music.hold(cleanStart = !speaking); phase = Phase.LISTENING }
                // the request has gone; Claude works on it
                "thinking" -> if (phase == Phase.LISTENING) {
                    if (prefs.musicWhileThinking) music.release(false)
                    phase = Phase.THINKING
                }
                // the answer's sound is about to start
                "speaking" -> {
                    speakingStarted()
                    // should it never start after all
                    if (!speaking) main.postDelayed(quietAfterAnswer, 8000)
                }
                // called by name, and nothing asked
                "idle" -> if (phase == Phase.LISTENING) { music.release(true); phase = Phase.IDLE }
                // the answer came with no sound
                "done" -> if (phase != Phase.IDLE && !speaking) { music.release(true); phase = Phase.IDLE }
              }
              log("page: $name; music ${if (music.holding) "paused" else "free"} (${before.name.lowercase()} → ${phase.name.lowercase()})")
            }
            "wake" -> {
                wakeWanted = m.optBoolean("on")
                val list = m.optJSONArray("phrases")
                phrases = if (list == null) emptyList() else (0 until list.length()).map { list.optString(it) }
                conf = m.optDouble("conf", 0.9)
                val model = m.optString("model")
                if (wakeWanted && model.isNotEmpty()) ensureModel(model, m.optLong("bytes")) else listenIfWanted()
            }
            "woke_ack" -> {
                waitingAck = false
                if (!m.optBoolean("ok")) {
                    log("the page did not take the wake (its mic was on already, or the call was not ready)")
                    if (phase == Phase.LISTENING) { music.release(true); phase = Phase.IDLE }
                    forward = appMic && pageMic
                }
                listenIfWanted()
            }
            "asr" -> { onAsr(m); return }      // ten times a second: nothing to refresh
            // what the bot said to "Sign in to Claude"
            "login" -> {
                val t = m.optString("text").take(300)
                log("sign-in: ${if (m.optBoolean("ok")) "link sent" else "no link"}")
                if (t.isNotEmpty()) Toast.makeText(applicationContext, t, Toast.LENGTH_LONG).show()
            }
            "ended" -> {
                val why = when (m.optString("why")) {
                    "expired" -> "the link expired. Send /live in Telegram for a new one"
                    "other_device" -> "the link is in use on another device. Send /live for a new one"
                    else -> "the link is not recognised. Send /live for a new one"
                }
                // not from inside the page's own message: the page is destroyed by it
                main.post { endWith(why) }
            }
        }
        refresh()
    }

    private fun speakingStarted() {
        main.removeCallbacks(quietAfterAnswer)
        if (phase != Phase.SPEAKING) {
            music.hold(cleanStart = false)
            phase = Phase.SPEAKING
            log("answer playing: music paused")
        }
    }

    private fun speakingStopped() {
        main.removeCallbacks(quietAfterAnswer)
        // Answers come in pieces with short gaps: the music waits until it has been quiet a moment.
        if (phase == Phase.SPEAKING) main.postDelayed(quietAfterAnswer, 1500)
    }

    private val quietAfterAnswer = Runnable {
        if (!speaking && phase == Phase.SPEAKING) {
            music.release(true)
            phase = Phase.IDLE
            log("answer over: music may play again")
            refresh()
        }
    }

    // ---- hearing on this phone ---------------------------------------------------

    /** The page's requests to [PhoneAsr]; what it hears goes back with the page's own id. */
    private fun onAsr(m: JSONObject) {
        fun list(name: String): List<String> {
            val a = m.optJSONArray(name) ?: return emptyList()
            return (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
        }
        when (m.optString("op")) {
            "start" -> {
                val a = asr ?: PhoneAsr(
                    models = { AsrFiles.ready(this) },
                    say = { id, lines -> main.post { bridge.send(JSONObject().put("type", "asr").put("id", id).put("text", lines)) } },
                    log = ::log,
                ).also { asr = it }
                a.start(m.optInt("id"), list("languages").ifEmpty { listOf("en") }, list("terms"))
            }
            "audio" -> try {
                asr?.audio(Base64.decode(m.optString("b64"), Base64.DEFAULT))
            } catch (e: IllegalArgumentException) {
                // not base64: a piece less
            }
            "end" -> asr?.end()
            "terms" -> asr?.terms(list("terms"))
            "stop" -> asr?.stop()
        }
    }

    // ---- the wake word ----------------------------------------------------------

    private fun ensureModel(path: String, bytes: Long) {
        if (wake.loaded) { wake.configure(phrases, conf); listenIfWanted(); return }
        if (loading) return
        // only the server's own wake-word files
        if (!path.startsWith("/kws/") || path.contains("..")) { log("wake word: unexpected model path"); return }
        loading = true; loadPct = -1
        val url = origin + path
        val name = path.substringAfterLast('/')
        Thread({
            val error = try {
                val dir = store.ready(name) ?: store.fetch(url, name, bytes) { pct -> main.post { loadPct = pct; refresh() } }
                wake.load(dir)
                null
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }
            main.post {
                loading = false; loadPct = -1
                if (error != null) {
                    log("wake word could not load: $error")
                    bridge.send(JSONObject().put("type", "wake_failed").put("error", error))
                } else {
                    log("wake word ready")
                    wake.configure(phrases, conf)
                }
                listenIfWanted()
                refresh()
            }
        }, "xesious-model").start()
    }

    private fun listenIfWanted() {
        val now = appMic && wakeWanted && wake.loaded && pageStarted && !pageMic && !waitingAck && lastEnd == null
        if (now && !listen) wake.fresh()
        listen = now
        updateMic()
    }

    // On the mic's thread.
    private fun onPiece(pcm: ByteArray) {
        val at = samples
        samples += AudioEngine.PIECE_SAMPLES
        ring.addLast(at to pcm)
        while (ring.size > RING) ring.removeFirst()
        if (forward) {
            val b64 = Base64.encodeToString(pcm, Base64.NO_WRAP)
            main.post { bridge.send(JSONObject().put("type", "pcm").put("b64", b64)) }
        } else if (listen) {
            wake.feed(pcm, at)
        }
    }

    // On the mic's thread, from inside wake.feed: the pieces from just before "hey" go
    // with the wake, and from the next piece on everything goes to the page.
    private fun wokeOnMicThread(phrase: String, conf: Double, heyAt: Long, endAt: Long) {
        listen = false
        forward = true
        val hey = if (heyAt in (endAt - 2 * RING_SAMPLES)..endAt) heyAt else endAt - AudioEngine.RATE * 3 / 2
        val from = hey - BEFORE_HEY
        val pieces = ring.filter { it.first + AudioEngine.PIECE_SAMPLES > from }.takeLast(WAKE_PIECES)
        val list = JSONArray()
        for (p in pieces) list.put(Base64.encodeToString(p.second, Base64.NO_WRAP))
        main.post { woke(phrase, conf, list) }
    }

    private fun woke(phrase: String, conf: Double, ringB64: JSONArray) {
        if (!bridge.connected || !pageStarted) {
            forward = appMic && pageMic
            listenIfWanted()
            return
        }
        music.hold(cleanStart = true)
        phase = Phase.LISTENING
        waitingAck = true
        bridge.send(JSONObject().put("type", "woke").put("phrase", phrase).put("conf", conf).put("ring", ringB64))
        refresh()
    }

    // ---- the mic ----------------------------------------------------------------

    private fun updateMic() {
        val need = (forward || listen) && lastEnd == null
        if (need && audio == null) {
            audio = AudioEngine(::onPiece, ::log).also { it.setSource(wantedSource()); it.start() }
        } else if (!need && audio != null) {
            audio?.stop(); audio = null
        }
    }

    /**
     * The plain mic, except while an answer plays on the phone's own loudspeaker with the
     * mic on: then the echo-cancelling one, so the answer isn't heard as the person talking.
     * Changing it reopens the mic, so it changes only when an answer starts or ends, not
     * in the middle of what the person says.
     */
    private fun wantedSource(): Int = when (prefs.micMode) {
        "recognition" -> MediaRecorder.AudioSource.VOICE_RECOGNITION
        "communication" -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
        else -> if (forward && phase == Phase.SPEAKING && !headset()) {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        } else {
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        }
    }

    private fun headset(): Boolean {
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        val types = mutableSetOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_USB_HEADSET,
        )
        if (Build.VERSION.SDK_INT >= 31) {
            types += AudioDeviceInfo.TYPE_BLE_HEADSET
            types += AudioDeviceInfo.TYPE_BLE_SPEAKER
        }
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in types }
    }

    // ---- keeping it going -------------------------------------------------------

    // Every 2 s: the page's keep-alive and reconnect (a hidden page's own timers are
    // slowed down), and the wake lock renewed.
    private val tick = object : Runnable {
        override fun run() {
            bridge.send(JSONObject().put("type", "tick"))
            if (wakeLock?.isHeld != true) wakeLock?.acquire(WAKE_LOCK_MS)
            main.postDelayed(this, 2000)
        }
    }

    /**
     * "Sign in to Claude": the page asks the bot, which sends the sign-in link to
     * Telegram. false: there is no page to ask (no call on).
     */
    fun askLogin(): Boolean {
        if (webView == null || !bridge.connected) return false
        bridge.send(JSONObject().put("type", "button").put("name", "login"))
        return true
    }

    private fun refresh() {
        audio?.setSource(wantedSource())
        val text = statusText()
        val key = "$text|$pageMic"
        if (key == shown || lastEnd != null) return
        shown = key
        getSystemService(NotificationManager::class.java).notify(NOTE_ID, notification(text))
    }

    private fun statusText(): String {
        val say = (phrases.firstOrNull() ?: "hey lucy").split(" ").joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }
        return when {
            !bridge.connected && olderPage -> "In the call (the server's page is older: no wake word on the phone, no music control)"
            !bridge.connected -> "Connecting to the call…"
            loading -> if (loadPct >= 0) "Getting “$say” ready: $loadPct%" else "Getting “$say” ready…"
            !pageStarted -> "Open the app to start the call"
            phase == Phase.SPEAKING || speaking -> "Answering"
            phase == Phase.THINKING -> "Working on it"
            phase == Phase.LISTENING -> "Listening"
            pageMic -> "Mic on"
            listen -> "Waiting for “$say”"
            !appMic -> "In the call"
            else -> "Mic off"
        }
    }

    private fun notification(text: String, ongoing: Boolean = true): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (ongoing) {
            b.addAction(0, if (pageMic) "Mic off" else "Mic on", action(ACTION_MIC, 1))
            b.addAction(0, "Stop answer", action(ACTION_STOP, 2))
            b.addAction(0, "End", action(ACTION_END, 3))
        }
        return b.build()
    }

    private fun action(name: String, code: Int): PendingIntent =
        PendingIntent.getService(
            this, code, Intent(this, CallService::class.java).setAction(name),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /** To logcat, and into the call's trace on the server (the page passes it on). */
    private fun log(msg: String) {
        Log.i(TAG, msg)
        main.post { bridge.send(JSONObject().put("type", "log").put("msg", msg)) }
    }

    companion object {
        const val ACTION_START = "app.xesious.live.START"
        const val ACTION_MIC = "app.xesious.live.MIC"
        const val ACTION_STOP = "app.xesious.live.STOP"
        const val ACTION_END = "app.xesious.live.END"
        const val EXTRA_LINK = "link"

        /** Why the last call ended, for the screen; null after the End button. */
        @Volatile var lastEnd: String? = null

        /** A call is on (started, not yet ended): opening the app goes to it, not to a new one. */
        @Volatile var live = false

        private const val TAG = "xesious"
        private const val CHANNEL = "call"
        private const val NOTE_ID = 1
        private const val END_NOTE_ID = 2
        private const val WAKE_LOCK_MS = 4L * 60 * 60 * 1000
        private const val RING = 25                       // pieces kept: 2.5 s
        private const val RING_SAMPLES = RING * AudioEngine.PIECE_SAMPLES
        private const val WAKE_PIECES = 20                // at most 2 s go with a wake, as in a browser
        private const val BEFORE_HEY = AudioEngine.RATE * 3 / 10   // and from 0.3 s before "hey"
    }
}
