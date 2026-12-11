package dev.arohi.agent.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayInputStream
import java.io.IOException
import kotlin.coroutines.resume

private const val CANVAS_BASE = "https://$CANVAS_HOST/"
private const val LIB_PATH = "/lib/"
private const val MAX_SCRIPT_ERRORS = 5
private const val MAX_ERROR_CHARS = 300
private val LibName = Regex("[A-Za-z0-9._-]+")
private val LibTypes = mapOf("js" to "text/javascript", "wasm" to "application/wasm")

/**
 * The web views behind the canvas and browser tabs. A view lives as long as its tab, also while the
 * tab is not the one shown. Every view is a closed box: it has no way to reach the app's files, keys
 * or tools, and a canvas page can load nothing except the libraries bundled with the app.
 * All of it must be used from the main thread.
 */
internal class DisplayPages(private val context: Context, private val workspace: Workspace) {
    private class Page(val version: Int, val view: WebView)

    private val pages = HashMap<Int, Page>()

    /** The tab's view taken out of wherever it was shown, ready to be put on the screen. */
    fun viewFor(tab: DisplayTab): WebView = load(tab).also { (it.parent as? ViewGroup)?.removeView(it) }

    /** Makes and loads the tab's view when the tab is new or its content was replaced. */
    fun load(tab: DisplayTab): WebView {
        val known = pages[tab.id]
        if (known != null && known.version == tab.version) return known.view
        known?.let { discard(it.view) }
        val view = make(tab)
        pages[tab.id] = Page(tab.version, view)
        workspace.beginReport(tab.id, tab.version)
        if (tab.kind == DisplayKind.CANVAS) {
            view.loadDataWithBaseURL(CANVAS_BASE, canvasPage(tab.source), "text/html", "utf-8", null)
        } else {
            view.loadUrl(tab.source)
        }
        return view
    }

    /** Ends the views of all tabs that are not in [ids]. */
    fun keepOnly(ids: Set<Int>) {
        val gone = pages.keys - ids
        gone.forEach { id -> pages.remove(id)?.let { discard(it.view) } }
    }

    /** Runs [script] in the tab's page. Null when the tab has no page. */
    suspend fun evaluate(id: Int, script: String): String? {
        val view = pages[id]?.view ?: return null
        return suspendCancellableCoroutine { waiting ->
            view.evaluateJavascript(script) { result -> if (waiting.isActive) waiting.resume(result) }
        }
    }

    private fun discard(view: WebView) {
        (view.parent as? ViewGroup)?.removeView(view)
        view.stopLoading()
        view.destroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun make(tab: DisplayTab): WebView {
        val canvas = tab.kind == DisplayKind.CANVAS
        val view = WebView(context)
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            setGeolocationEnabled(false)
            builtInZoomControls = !canvas
            displayZoomControls = false
        }
        view.webViewClient = Client(tab.id, tab.version, canvas)
        view.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    val line = "${message.message()} (line ${message.lineNumber()})".take(MAX_ERROR_CHARS)
                    workspace.report(tab.id, tab.version) { it.copy(scriptErrors = (it.scriptErrors + line).takeLast(MAX_SCRIPT_ERRORS)) }
                }
                return true
            }
        }
        return view
    }

    /** Writes what the page really did into the tab's report and keeps a canvas page inside its box. */
    private inner class Client(private val id: Int, private val version: Int, private val canvas: Boolean) : WebViewClient() {
        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            workspace.report(id, version) { TabReport(version, url = url) }
        }

        override fun onPageFinished(view: WebView, url: String) {
            workspace.report(id, version) { it.copy(loaded = true, pageTitle = view.title.orEmpty(), url = url) }
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) workspace.report(id, version) { it.copy(failure = "${error.description} (${request.url})") }
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (request.isForMainFrame) {
                workspace.report(id, version) { it.copy(failure = "The site answered ${response.statusCode} for ${request.url}") }
            }
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val scheme = request.url.scheme
            return canvas || (scheme != "http" && scheme != "https")
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            if (!canvas) return null
            val path = request.url.path.orEmpty()
            if (request.url.host != CANVAS_HOST || !path.startsWith(LIB_PATH)) return refused()
            val name = path.removePrefix(LIB_PATH)
            val type = LibTypes[name.substringAfterLast('.')]
            if (type == null || !LibName.matches(name)) return refused()
            return try {
                WebResourceResponse(type, null, context.assets.open("canvas/lib/$name"))
            } catch (_: IOException) {
                // Not one of the bundled libraries.
                refused()
            }
        }

        private fun refused() =
            WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
    }
}
