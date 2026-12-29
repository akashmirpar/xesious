package app.xesious.live

import android.Manifest
import android.app.Activity
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * The screen: the call's page while there is a call, otherwise the setup (the link,
 * the settings, the battery setting). A /live link shared to the app, or tapped once
 * links are set to open in it, starts the call straight away.
 */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var root: FrameLayout
    private var service: CallService? = null
    private var bound = false
    private var settingsOpen = false
    private var pendingLink: String? = null
    private var note: String? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val s = (binder as CallService.LocalBinder).service
            service = s
            s.onChange = { runOnUiThread { show() } }
            show()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
            show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        root = FrameLayout(this)
        root.setBackgroundColor(BG)
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsets.CONSUMED
        }
        setContentView(root)
        handle(intent)
        if (savedInstanceState == null) openCall(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent)
        openCall(intent)
    }

    /**
     * Opened from its icon: straight into the call, on the link it has (links don't
     * expire), with no tap. Not when a call is on already, nor when the last one ended
     * because its link no longer works: then the screen says why.
     */
    private fun openCall(i: Intent?) {
        if (i?.action != Intent.ACTION_MAIN || CallService.live || pendingLink != null) return
        if (CallService.lastEnd != null) return
        val l = Prefs.linkIn(prefs.link) ?: return
        begin(l)
    }

    override fun onStart() {
        super.onStart()
        // 0: only connect to a call that is running, never start one by binding
        bound = bindService(Intent(this, CallService::class.java), connection, 0)
        show()
    }

    override fun onStop() {
        service?.let { it.onChange = null; it.detach() }
        if (bound) { unbindService(connection); bound = false }
        service = null
        super.onStop()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (settingsOpen && service?.webView != null) {
            settingsOpen = false
            show()
        } else {
            // Back leaves the call running, like going home.
            moveTaskToBack(true)
        }
    }

    private fun handle(i: Intent?) {
        val text = when (i?.action) {
            Intent.ACTION_SEND -> i.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> i.dataString
            else -> null
        }
        val link = Prefs.linkIn(text) ?: return
        prefs.link = link
        begin(link)
    }

    private fun begin(link: String) {
        val need = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            need += Manifest.permission.RECORD_AUDIO
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            need += Manifest.permission.POST_NOTIFICATIONS
        }
        if (need.isNotEmpty()) {
            pendingLink = link
            requestPermissions(need.toTypedArray(), 1)
            return
        }
        note = null
        settingsOpen = false
        startForegroundService(
            Intent(this, CallService::class.java)
                .setAction(CallService.ACTION_START)
                .putExtra(CallService.EXTRA_LINK, link)
        )
        show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val link = pendingLink ?: return
        pendingLink = null
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            begin(link)
        } else {
            note = "The app needs the microphone to hear you. Allow it in Android's settings for this app."
            show()
        }
    }

    // ---- screens ------------------------------------------------------------------

    private fun show() {
        val s = service
        root.removeAllViews()
        if (s != null && s.webView != null && !settingsOpen) {
            val page = FrameLayout(this)
            root.addView(callScreen(page))
            s.attachTo(this, page)
        } else {
            s?.detach()
            root.addView(setupScreen(s?.webView != null))
        }
    }

    private fun callScreen(page: FrameLayout): View {
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.setPadding(dp(12), 0, dp(4), 0)
        bar.setBackgroundColor(BAR)
        bar.addView(text(getString(R.string.app_name), 15f, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(smallButton("Settings") { settingsOpen = true; show() })
        bar.addView(smallButton("End") {
            startService(Intent(this, CallService::class.java).setAction(CallService.ACTION_END))
        })
        col.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)))
        col.addView(page, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return col
    }

    private fun setupScreen(callRunning: Boolean): View {
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(20), dp(24), dp(20), dp(32))

        col.addView(text(getString(R.string.app_name), 24f, bold = true))
        (note ?: CallService.lastEnd)?.let { col.addView(text(it, 15f, color = WARN), margins(top = 12)) }
        col.addView(text("Send /live in your Telegram topic, then share the link to this app, or paste it here.", 15f), margins(top = 12))

        val link = EditText(this)
        link.setText(prefs.link)
        link.hint = "https://…/xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx"
        link.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        link.setTextColor(Color.WHITE)
        link.setHintTextColor(DIM)
        link.setSingleLine(true)
        col.addView(link, margins(top = 8))

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.addView(button("Paste") {
            val clip = getSystemService(ClipboardManager::class.java).primaryClip
            val t = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
            val l = Prefs.linkIn(t)
            if (l != null) link.setText(l) else { note = "No /live link in what was copied."; show() }
        })
        row.addView(button(if (callRunning) "Use this link" else "Start") {
            val l = Prefs.linkIn(link.text.toString())
            if (l == null) { note = "That isn't a /live link."; show(); return@button }
            prefs.link = l
            begin(l)
        })
        col.addView(row, margins(top = 4))
        if (callRunning) col.addView(button("Back to the call") { settingsOpen = false; show() }, margins(top = 4))

        col.addView(text("Music", 17f, bold = true), margins(top = 28))
        col.addView(checkbox("Let the music play while it works on the request", prefs.musicWhileThinking) { prefs.musicWhileThinking = it })
        col.addView(checkbox("Also press the music app's pause key (only if your music app doesn't pause by itself)", prefs.keyFallback) { prefs.keyFallback = it })

        col.addView(text("Microphone", 17f, bold = true), margins(top = 20))
        val group = RadioGroup(this)
        val modes = listOf(
            "auto" to "Automatic: echo-cancelling only while an answer plays on the loudspeaker",
            "recognition" to "Plain mic always (best for Bluetooth music)",
            "communication" to "Echo-cancelling mic always",
        )
        for ((key, label) in modes) {
            val r = RadioButton(this)
            r.id = View.generateViewId()
            r.text = label
            r.setTextColor(Color.WHITE)
            r.isChecked = prefs.micMode == key
            r.setOnCheckedChangeListener { _, on -> if (on) prefs.micMode = key }
            group.addView(r)
        }
        col.addView(group)
        col.addView(checkbox("Use the app's own mic and wake word instead of the page's (experimental)", prefs.appMic) { prefs.appMic = it })
        col.addView(text("A change applies to the next call.", 13f, color = DIM))

        col.addView(text("Hears with", 17f, bold = true), margins(top = 20))
        val hears = RadioGroup(this)
        val choices = listOf(
            Prefs.PHONE to "This phone: your voice stays on it, only the words are sent (tinyasr)",
            "tinyasr" to "The server (tinyasr)",
            "soniox" to "Soniox: the cloud, tells voices apart",
        ).filter { it.first != Prefs.PHONE || AsrFiles.available(this) }
        for ((key, label) in choices) {
            val r = RadioButton(this)
            r.id = View.generateViewId()
            r.text = label
            r.setTextColor(Color.WHITE)
            r.isChecked = prefs.hears == key
            r.setOnCheckedChangeListener { _, on -> if (on) prefs.hears = key }
            hears.addView(r)
        }
        col.addView(hears)
        col.addView(text("Picked as a call starts, for the whole call. If the server is set to only one, it uses that one (tinyasr there allows this phone too).", 13f, color = DIM))

        col.addView(text("Claude", 17f, bold = true), margins(top = 20))
        col.addView(text("If Claude is signed out on the server, it can't answer. Sign it in again from here: the sign-in link comes to you in Telegram, and you send back the code it shows.", 13f, color = DIM))
        col.addView(button("Sign in to Claude again") {
            val s = service
            if (s != null && s.askLogin()) {
                Toast.makeText(this, "Asking the bot for a sign-in link…", Toast.LENGTH_SHORT).show()
            } else {
                note = "Start the call first: the sign-in is asked for through it. Or send /login in Telegram."
                show()
            }
        }, margins(top = 4))

        col.addView(text("Running in the background", 17f, bold = true), margins(top = 20))
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            col.addView(text("Battery: unrestricted ✓", 15f))
        } else {
            col.addView(text("Android may stop the app when the screen is off. Set its battery use to Unrestricted.", 15f))
            col.addView(button("Set battery to Unrestricted") { askBattery() }, margins(top = 4))
        }
        col.addView(
            text("On Samsung, also check Settings → Battery → Background usage limits: the app must not be in \"Sleeping apps\" or \"Deep sleeping apps\".", 13f, color = DIM),
            margins(top = 8),
        )

        val scroll = ScrollView(this)
        scroll.addView(col)
        return scroll
    }

    private fun askBattery() {
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: RuntimeException) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    // ---- small helpers ------------------------------------------------------------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun text(s: String, size: Float, bold: Boolean = false, color: Int = Color.WHITE): TextView {
        val t = TextView(this)
        t.text = s
        t.textSize = size
        t.setTextColor(color)
        if (bold) t.setTypeface(t.typeface, Typeface.BOLD)
        return t
    }

    private fun button(label: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = label
        b.isAllCaps = false
        b.setOnClickListener { onClick() }
        return b
    }

    private fun smallButton(label: String, onClick: () -> Unit): Button {
        val b = button(label, onClick)
        b.textSize = 13f
        b.minHeight = 0
        b.minimumHeight = 0
        return b
    }

    private fun checkbox(label: String, on: Boolean, changed: (Boolean) -> Unit): CheckBox {
        val c = CheckBox(this)
        c.text = label
        c.setTextColor(Color.WHITE)
        c.isChecked = on
        c.setOnCheckedChangeListener { _, v -> changed(v) }
        return c
    }

    private fun margins(top: Int = 0): LinearLayout.LayoutParams {
        val p = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        p.topMargin = dp(top)
        return p
    }

    companion object {
        private val BG = Color.rgb(11, 17, 32)
        private val BAR = Color.rgb(23, 33, 43)
        private val DIM = Color.rgb(130, 146, 171)
        private val WARN = Color.rgb(240, 166, 138)
    }
}
