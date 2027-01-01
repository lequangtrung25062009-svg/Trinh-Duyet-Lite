package app.br

import android.content.ComponentCallbacks2
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.*
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import uniffi.browser_core.Core
import java.io.File
import java.net.URL
import kotlin.concurrent.thread

private const val HOME = "https://duckduckgo.com/"
private const val MAX_LIVE = 4

class MainActivity : ComponentActivity() {
    private lateinit var core: Core
    private val tabs = mutableStateListOf(Tab(0, HOME))
    private var active by mutableStateOf(tabs[0])
    private val recent = mutableListOf<Tab>()
    private var nextId = 1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        highRefresh()
        core = Core(getDatabasePath("br.db").apply { parentFile?.mkdirs() }.path)
        thread { loadRules() }
        ServiceWorkerController.getInstance().setServiceWorkerClient(object : ServiceWorkerClient() {
            override fun shouldInterceptRequest(r: WebResourceRequest) =
                if (core.shouldBlock(r.url.toString(), r.requestHeaders["Referer"] ?: "")) blocked() else null
        })
        select(active)
        setContent {
            MaterialTheme(if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) { Browser() }
        }
    }

    private fun highRefresh() {
        @Suppress("DEPRECATION")
        val d = if (Build.VERSION.SDK_INT >= 30) display else windowManager.defaultDisplay
        val now = d?.mode ?: return
        val best = d.supportedModes
            .filter { it.physicalWidth == now.physicalWidth && it.physicalHeight == now.physicalHeight }
            .maxByOrNull { it.refreshRate } ?: return
        window.attributes = window.attributes.apply { preferredDisplayModeId = best.modeId }
    }

    private fun loadRules() {
        val base = assets.open("rules.txt").bufferedReader().use { it.readText() }
        val extra = File(filesDir, "easylist.txt").let { if (it.exists()) it.readText() else "" }
        core.setRules(base + "\n" + extra)
    }

    private fun updateRules() = thread {
        val message = runCatching {
            val text = URL("https://easylist.to/easylist/easylist.txt").openStream().bufferedReader().use { it.readText() }
            File(filesDir, "easylist.txt").writeText(text)
            loadRules()
            "Đã cập nhật bộ lọc"
        }.getOrElse { "Lỗi tải bộ lọc" }
        runOnUiThread { Toast.makeText(this, message, Toast.LENGTH_SHORT).show() }
    }

    private fun select(tab: Tab) {
        active = tab
        recent.remove(tab); recent.add(0, tab)
        recent.drop(MAX_LIVE).forEach { it.sleep() }
    }

    private fun newTab(url: String = HOME) = Tab(nextId++, url).also { tabs.add(it); select(it) }

    private fun close(tab: Tab) {
        tabs.remove(tab); recent.remove(tab)
        if (tabs.isEmpty()) newTab() else if (tab == active) select(recent.firstOrNull() ?: tabs.last())
        tab.sleep()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) recent.drop(1).forEach { it.sleep() }
    }

    @Composable
    private fun Browser() {
        var panel by remember { mutableStateOf("") } // "", tabs, bookmarks, history
        var menu by remember { mutableStateOf(false) }
        val focus = LocalFocusManager.current
        val tab = active
        var text by remember(tab, tab.url) { mutableStateOf(tab.url) }
        BackHandler {
            val w = tab.web
            if (panel != "") panel = "" else if (w?.canGoBack() == true) w.goBack() else finish()
        }
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding()) {
                if (tab.progress < 100) LinearProgressIndicator({ tab.progress / 100f }, Modifier.fillMaxWidth())
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    key(tab.id) {
                        AndroidView({ c ->
                            tab.view(c, core).also {
                                (it.parent as? ViewGroup)?.removeView(it)
                                it.layoutParams = ViewGroup.LayoutParams(-1, -1)
                            }
                        }, Modifier.fillMaxSize())
                    }
                    if (panel != "") Panel(panel) { panel = "" }
                }
                Surface(Modifier.padding(8.dp), CircleShape, tonalElevation = 6.dp) {
                    Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        TextButton({ panel = if (panel == "tabs") "" else "tabs" }) { Text("[${tabs.size}]") }
                        TextField(text, { text = it }, Modifier.weight(1f), singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                            keyboardActions = KeyboardActions(onGo = {
                                focus.clearFocus(); panel = ""
                                tab.web?.loadUrl(core.resolve(text))
                            }))
                        Box {
                            TextButton({ menu = true }) { Text("⋮") }
                            DropdownMenu(menu, { menu = false }) {
                                @Composable fun item(label: String, action: () -> Unit) =
                                    DropdownMenuItem({ Text(label) }, { menu = false; action() })
                                item("Tab mới") { newTab(); panel = "" }
                                item("Tải lại") { tab.web?.reload() }
                                item("Lưu / bỏ dấu trang") {
                                    val saved = core.toggleBookmark(tab.url, tab.title)
                                    Toast.makeText(this@MainActivity, if (saved) "Đã lưu" else "Đã bỏ", Toast.LENGTH_SHORT).show()
                                }
                                item("Dấu trang") { panel = "bookmarks" }
                                item("Lịch sử") { panel = "history" }
                                item("Xoá lịch sử") { core.clearHistory(); panel = "" }
                                item("Cập nhật bộ lọc") { updateRules() }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun Panel(kind: String, done: () -> Unit) {
        Surface(Modifier.fillMaxSize()) {
            if (kind == "tabs") LazyColumn {
                items(tabs, key = { it.id }) { t ->
                    ListItem({ Text(t.title.ifEmpty { t.url }, maxLines = 1) }, Modifier.clickable { select(t); done() },
                        trailingContent = { TextButton({ close(t) }) { Text("✕") } })
                }
            } else {
                val pages = remember(kind) { core.pages(kind == "bookmarks") }
                LazyColumn {
                    items(pages) { p ->
                        ListItem({ Text(p.title, maxLines = 1) }, Modifier.clickable { active.web?.loadUrl(p.url); done() },
                            supportingContent = { Text(p.url, maxLines = 1) })
                    }
                }
            }
        }
    }
}
