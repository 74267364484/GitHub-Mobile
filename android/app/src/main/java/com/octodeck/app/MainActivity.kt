package com.octodeck.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewAssetLoader
import android.graphics.Typeface
import android.widget.Toast
import org.json.JSONArray
import java.io.ByteArrayInputStream

class MainActivity : ComponentActivity() {

    private lateinit var root: FrameLayout
    private lateinit var webView: WebView
    private lateinit var splash: FrameLayout
    private lateinit var splashStatus: TextView
    private lateinit var splashProgress: ProgressBar
    private lateinit var bridge: OctoBridge
    private var splashHidden = false
    private var pendingDownload: PendingDownload? = null
    private var pendingDirId: String? = null
    private val pendingLinks = mutableListOf<String>()
    private var webReady = false
    private var notificationAsked = false

    private val requestNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /** Pending <input type="file"> callback from the WebView. */
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null

    private val pickUploadFiles = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val callback = fileChooserCallback
        fileChooserCallback = null
        if (callback == null) return@registerForActivityResult
        val data = result.data
        if (result.resultCode != RESULT_OK || data == null) {
            callback.onReceiveValue(null)
            return@registerForActivityResult
        }
        val uris = mutableListOf<Uri>()
        data.clipData?.let { clip ->
            for (index in 0 until clip.itemCount) {
                clip.getItemAt(index)?.uri?.let { uris.add(it) }
            }
        }
        data.data?.let { if (uris.isEmpty()) uris.add(it) }
        callback.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
    }

    private data class PendingDownload(val id: String, val url: String, val name: String, val accept: String, val fallback: String)

    private val pickDownloadTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val pending = pendingDownload
        val dirId = pendingDirId
        pendingDownload = null
        pendingDirId = null
        if (uri == null) {
            if (pending != null) bridge.downloadCancelled(pending.id)
            if (dirId != null) bridge.rejectDownloadDir(dirId, "已取消选择文件夹")
            return@registerForActivityResult
        }
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        } catch (_: Exception) {
        }
        getSharedPreferences("octodeck", MODE_PRIVATE).edit().putString("download_tree", uri.toString()).apply()
        if (pending != null) {
            ensureNotificationPermission()
            bridge.startDownloadToTree(pending.id, pending.url, pending.name, pending.accept, uri, pending.fallback)
        }
        if (dirId != null) {
            bridge.resolveDownloadDir(dirId, uri)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }

        root = FrameLayout(this).apply { setBackgroundColor(Color.WHITE) }
        webView = WebView(this).apply { setBackgroundColor(Color.WHITE) }
        root.addView(webView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        buildSplash()
        root.addView(splash, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(root)

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }
        WindowInsetsControllerCompat(window, root).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }

        HostConfig.load(this)
        setupWebView()
        bridge = OctoBridge(this, webView) { theme -> applyTheme(theme) }
        bridge.askDownloadTree = { id, url, name, accept, fallback ->
            runOnUiThread {
                pendingDownload = PendingDownload(id, url, name, accept, fallback)
                try {
                    pickDownloadTree.launch(null)
                } catch (e: Exception) {
                    pendingDownload = null
                    bridge.startDownloadToDefault(id, url, name, accept, fallback)
                }
            }
        }
        bridge.askDownloadDir = { id ->
            runOnUiThread {
                pendingDirId = id
                try {
                    pickDownloadTree.launch(null)
                } catch (e: Exception) {
                    pendingDirId = null
                    bridge.rejectDownloadDir(id, "无法打开文件夹选择器")
                }
            }
        }
        bridge.onDownloadRequested = {
            runOnUiThread { ensureNotificationPermission() }
        }
        webView.addJavascriptInterface(bridge, "OctoDeck")
        bridge.onWebReady = {
            runOnUiThread {
                webReady = true
                flushPendingLinks()
            }
        }
        webView.loadUrl(APP_URL)
        handleDeepLinkIntent(intent)
        flushPendingLinks()
        if (FeatureFlags.isEnabled(this, FeatureFlags.FLOATING) && android.provider.Settings.canDrawOverlays(this)) {
            FloatingControlService.start(this)
        }
        // Transfers interrupted by a process kill continue from the bytes that
        // are already on disk.
        if (DownloadEngine.hasResumable()) DownloadEngine.resumeAll(this)

        onBackPressedDispatcher.addCallback(this) { handleBack() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLinkIntent(intent)
        flushPendingLinks()
    }

    private fun handleDeepLinkIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_VIEW -> {
                val data = intent.data ?: return
                if (!takeoverEnabled() && (data.scheme == "http" || data.scheme == "https")) {
                    // The user turned link takeover off: hand the link to a real
                    // browser instead of opening it inside the app.
                    if (!ExternalLinks.open(this, data)) {
                        Toast.makeText(this, "没有可用的浏览器", Toast.LENGTH_SHORT).show()
                    }
                    return
                }
                enqueueDeepLink(data.toString())
            }
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
                if (text.isNotBlank()) {
                    val matches = GITHUB_URL_RE.findAll(text).map { it.value }.toList()
                    if (matches.isNotEmpty()) {
                        matches.forEach { enqueueDeepLink(it) }
                    } else {
                        val bare = BARE_GITHUB_RE.find(text)?.value
                        if (bare != null) enqueueDeepLink("https://$bare")
                    }
                }
            }
        }
    }

    private fun takeoverEnabled(): Boolean = FeatureFlags.isEnabled(this, FeatureFlags.LINKS)

    private fun enqueueDeepLink(url: String) {
        if (url.isBlank()) return
        pendingLinks.add(url)
    }

    /** Delivers every queued link in one batch so the web layer can offer a choice. */
    private fun flushPendingLinks() {
        if (!webReady || pendingLinks.isEmpty()) return
        val batch = pendingLinks.toList()
        pendingLinks.clear()
        val script = "window.__octoOpenUrls && window.__octoOpenUrls(${JSONArray(batch)})"
        try {
            webView.evaluateJavascript(script, null)
        } catch (_: Exception) {
        }
    }

    private fun buildSplash() {
        splash = FrameLayout(this).apply { setBackgroundColor(getColor(R.color.splash_bg)) }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER)
        }

        val logo = ImageView(this).apply {
            setImageResource(R.drawable.splash_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(104), dp(104))
        }
        val title = TextView(this).apply {
            text = "GitHub Mobile"
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(getColor(R.color.splash_fg))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(18) }
        }
        val subtitle = TextView(this).apply {
            text = getString(R.string.splash_subtitle)
            textSize = 12f
            setTextColor(getColor(R.color.splash_muted))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(4) }
        }
        splashProgress = ProgressBar(this).apply {
            indeterminateTintList = ColorStateList.valueOf(getColor(R.color.brand_green))
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply { topMargin = dp(22) }
        }
        splashStatus = TextView(this).apply {
            text = getString(R.string.splash_loading)
            textSize = 11f
            setTextColor(getColor(R.color.splash_muted))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(10) }
        }

        box.addView(logo)
        box.addView(title)
        box.addView(subtitle)
        box.addView(splashProgress)
        box.addView(splashStatus)
        splash.addView(box)
    }

    private fun setupWebView() {
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)

        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            // 上传文件需要 WebView 读取系统选择器返回的 content:// URI。
            allowContentAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            mediaPlaybackRequiresUserGesture = true
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            loadsImagesAutomatically = true
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = userAgentString + " GitHub Mobile/${BuildConfig.VERSION_NAME} Android"
        }

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                // The bridge is only exposed to our local asset origin. Never load remote pages here.
                if (request.url.host != "appassets.androidplatform.net") {
                    return WebResourceResponse(
                        "text/plain", "utf-8", 403, "Forbidden", emptyMap(),
                        ByteArrayInputStream(ByteArray(0)),
                    )
                }
                return assetLoader.shouldInterceptRequest(request.url)
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url
                if (uri.host == "appassets.androidplatform.net") return false
                val host = uri.host.orEmpty().lowercase()
                if (host == "github.com" || host == "www.github.com" || host == "gist.github.com") {
                    enqueueDeepLink(uri.toString())
                    return true
                }
                openExternal(uri)
                return true
            }

            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                webReady = false
            }

            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                view.postDelayed({ hideSplash() }, 260)
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                super.onReceivedError(view, request, error)
                if (request.isForMainFrame) {
                    runOnUiThread {
                        splashProgress.visibility = View.GONE
                        splashStatus.text = "界面加载失败：${error.description}"
                    }
                }
            }
        }

        webView.setDownloadListener { url, _, contentDisposition, mimeType, _ ->
            val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
            bridge.startDownload("web" + System.currentTimeMillis().toString(36), url, name, mimeType.ifBlank { "*/*" })
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(cm: ConsoleMessage): Boolean {
                if (BuildConfig.DEBUG) {
                    Log.d("OctoDeckWeb", "${cm.message()} (${cm.sourceId()}:${cm.lineNumber()})")
                }
                return true
            }

            /**
             * 仓库「上传文件」用 <input type="file">，WebView 必须把选择请求
             * 转给系统文件选择器，否则点击没有任何反应。
             */
            override fun onShowFileChooser(
                view: WebView,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams,
            ): Boolean {
                fileChooserCallback?.onReceiveValue(null)
                fileChooserCallback = filePathCallback
                val intent = fileChooserParams.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                return try {
                    pickUploadFiles.launch(intent)
                    true
                } catch (e: Exception) {
                    fileChooserCallback = null
                    filePathCallback.onReceiveValue(null)
                    false
                }
            }
        }
    }

    private fun hideSplash() {
        if (splashHidden) return
        splashHidden = true
        if (splash.parent == null) return
        splash.animate().alpha(0f).setDuration(240).withEndAction {
            if (splash.parent != null) root.removeView(splash)
        }.start()
    }

    private fun openExternal(uri: Uri) {
        if (!ExternalLinks.open(this, uri)) {
            Toast.makeText(this, "无法打开链接", Toast.LENGTH_SHORT).show()
        }
    }

    private fun applyTheme(theme: String) {
        runOnUiThread {
            val dark = theme == "dark"
            val bg = if (dark) Color.parseColor("#0D1117") else Color.WHITE
            root.setBackgroundColor(bg)
            webView.setBackgroundColor(bg)
            WindowInsetsControllerCompat(window, root).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
        }
    }

    private fun handleBack() {
        webView.evaluateJavascript(BACK_JS) { result ->
            val handled = result != null && result != "null" && result != "\"\""
            if (!handled) {
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        }
    }

    override fun onPause() {
        webView.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
        // The floating window can flip switches while the app is in the
        // background, so tell the page to re-read them.
        try {
            webView.evaluateJavascript("window.__octoFeaturesChanged && window.__octoFeaturesChanged()", null)
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        pendingDownload?.let { bridge.downloadCancelled(it.id) }
        pendingDownload = null
        fileChooserCallback?.onReceiveValue(null)
        fileChooserCallback = null
        webView.removeJavascriptInterface("OctoDeck")
        bridge.shutdown()
        webView.loadUrl("about:blank")
        webView.destroy()
        super.onDestroy()
    }

    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || notificationAsked) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        notificationAsked = true
        try {
            requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } catch (_: Exception) {
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val APP_URL = "https://appassets.androidplatform.net/assets/www/index.html"

        private val GITHUB_URL_RE = Regex(
            """https?://(?:www\.)?(?:gist\.)?github\.com/[^\s<>"']+""",
            RegexOption.IGNORE_CASE,
        )
        // A bare link must not be the tail of another host or path, so
        // "mygithub.com/x" and "example.com/blog/github.com/x" are ignored.
        private val BARE_GITHUB_RE = Regex(
            """(?<![\w.\-/@])(?:www\.)?(?:gist\.)?github\.com/[^\s<>"']+""",
            RegexOption.IGNORE_CASE,
        )

        private val BACK_JS = """
            (function () {
              var cancel = document.querySelector('.mobile-search-cancel');
              if (cancel) { cancel.click(); return 'search'; }
              var dialog = document.querySelector('.dialog-backdrop');
              if (dialog) {
                document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }));
                return 'dialog';
              }
              var rail = document.querySelector('.rail-backdrop');
              if (rail) { rail.click(); return 'drawer'; }
              return '';
            })();
        """.trimIndent()
    }
}
