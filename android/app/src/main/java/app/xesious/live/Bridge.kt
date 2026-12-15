package app.xesious.live

import android.net.Uri
import android.webkit.WebView
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONException
import org.json.JSONObject

/**
 * The channel between the app and the /live page: the page sees an object
 * `XesiousNative` with postMessage() and onmessage, as live/index.html expects.
 *
 * It is given to the call's own address only (the link's scheme://host:port), so no
 * other site the page might open can reach it. Messages are JSON strings both ways.
 * Everything here runs on the main thread.
 */
class Bridge(private val onMessage: (view: WebView, m: JSONObject) -> Unit) : WebViewCompat.WebMessageListener {

    private var proxy: JavaScriptReplyProxy? = null

    /** The page has loaded and said hello: messages can go to it. */
    val connected: Boolean get() = proxy != null

    /** Call before the page is loaded. False when this phone's WebView is too old for it. */
    fun attach(view: WebView, origin: String): Boolean {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return false
        WebViewCompat.addWebMessageListener(view, NAME, setOf(origin), this)
        return true
    }

    fun detach(view: WebView) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.removeWebMessageListener(view, NAME)
        }
        proxy = null
    }

    /** A new page (a reload): nothing goes out until it says hello again. */
    fun reset() {
        proxy = null
    }

    override fun onPostMessage(
        view: WebView,
        message: WebMessageCompat,
        sourceOrigin: Uri,
        isMainFrame: Boolean,
        replyProxy: JavaScriptReplyProxy,
    ) {
        if (!isMainFrame) return
        val text = message.data ?: return
        val m = try { JSONObject(text) } catch (e: JSONException) { return }
        if (m.optString("type") == "hello") proxy = replyProxy
        // A page that has not said hello (an old one still closing) is not listened to.
        if (proxy == null) return
        onMessage(view, m)
    }

    fun send(m: JSONObject) {
        val p = proxy ?: return
        try {
            p.postMessage(m.toString())
        } catch (e: RuntimeException) {
            // the page went away between the check and the send
        }
    }

    companion object {
        const val NAME = "XesiousNative"
    }
}
