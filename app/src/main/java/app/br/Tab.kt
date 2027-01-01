package app.br

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.webkit.*
import androidx.compose.runtime.*
import org.json.JSONObject
import uniffi.browser_core.Core
import java.io.ByteArrayInputStream

fun blocked() = WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))

class Tab(val id: Int, start: String) {
    var url by mutableStateOf(start)
    var title by mutableStateOf("")
    var progress by mutableIntStateOf(100)
    var web: WebView? = null
    private var state: Bundle? = null
    @Volatile private var page = start
    private val upgraded = HashSet<String>()

    @SuppressLint("SetJavaScriptEnabled")
    fun view(context: Context, core: Core): WebView = web ?: WebView(context).also { w ->
        web = w
        w.settings.apply {
            javaScriptEnabled = true; domStorageEnabled = true; allowFileAccess = false
            builtInZoomControls = true; displayZoomControls = false
            useWideViewPort = true; loadWithOverviewMode = true
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, false)
        w.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(v: WebView, p: Int) { progress = p }
        }
        w.setDownloadListener { link, _, _, _, _ -> open(context, link) }
        w.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest) =
                if (!r.isForMainFrame && core.shouldBlock(r.url.toString(), page)) blocked() else null

            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                val link = r.url.toString()
                if (r.url.scheme != "http" && r.url.scheme != "https") {
                    if (r.hasGesture()) open(context, link)
                    return true
                }
                if (r.isForMainFrame) {
                    // Upgrade once; if the site redirects back to http, let it.
                    if (r.url.scheme == "http" && upgraded.add(link)) {
                        v.loadUrl("https" + link.removePrefix("http")); return true
                    }
                    page = link
                }
                return false
            }
            override fun onPageStarted(v: WebView, u: String, icon: Bitmap?) { page = u; url = u }
            override fun onPageCommitVisible(v: WebView, u: String) = hide(v, core, u)
            override fun onPageFinished(v: WebView, u: String) {
                url = u; title = v.title ?: u
                hide(v, core, u)
                if (u.startsWith("http")) runCatching { core.visit(u, title) }
            }
        }
        val saved = state
        if (saved == null || w.restoreState(saved) == null) w.loadUrl(url)
    }

    private fun hide(v: WebView, core: Core, u: String) {
        val css = JSONObject.quote(core.cssFor(u))
        v.evaluateJavascript("(function(){var s=document.getElementById('_ab')||document.createElement('style');" +
            "s.id='_ab';s.textContent=$css;document.documentElement.appendChild(s)})()", null)
    }

    private fun open(context: Context, link: String) {
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)).addCategory(Intent.CATEGORY_BROWSABLE))
        }
    }

    fun sleep() {
        val w = web ?: return
        state = Bundle().also { w.saveState(it) }
        w.destroy(); web = null; progress = 100
    }
}
