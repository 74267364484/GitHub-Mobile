package com.octodeck.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebView
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.net.InetAddress
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * JS bridge. Network requests are performed by OkHttp with a custom Dns,
 * so the selected GitHub host mapping really changes the resolved IPv4 edge.
 *
 * File downloads are owned by [DownloadEngine]; this class only validates the
 * request, asks for a destination folder and forwards engine events to the
 * WebView.
 */
class OctoBridge(
    private val context: Context,
    private val webView: WebView,
    private val onTheme: (String) -> Unit,
) {
    private val prefs = context.getSharedPreferences("octodeck", Context.MODE_PRIVATE)
    private val secure = SecurePrefs(context)
    private val io = Executors.newFixedThreadPool(4)
    // Avatars are requested one by one from the page; a slow image host used to
    // occupy every API thread and made the whole app feel slow.
    private val imagePool = Executors.newFixedThreadPool(8)
    private val avatarDir by lazy {
        File(context.cacheDir, "avatars").apply { if (!exists()) mkdirs() }
    }
    private val testPool = Executors.newFixedThreadPool(8)
    private val hostState = AtomicReference(loadHostState())
    private var webViewUsable = true
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val bodyMethods = setOf("POST", "PUT", "PATCH")
    private val userAgent = "GitHub Mobile/${BuildConfig.VERSION_NAME} Android"
    private val unsubscribeDownloads: () -> Unit

    init {
        DownloadEngine.init(context)
        unsubscribeDownloads = DownloadEngine.addListener { id, payload -> emitDownload(id, payload) }
    }

    private val mappingDns = MappedDns { hostState.get() }

    private val client: OkHttpClient = OkHttpClient.Builder()
        .dns(mappingDns)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private fun loadHostState(): HostState =
        HostState.fromJson(prefs.getString("host_state", null), HostState(mappingId = HostConfig.defaultMappingId))

    // ---------------- synchronous config methods ----------------

    @JavascriptInterface
    fun getConfig(): String {
        val hasToken = !secure.get().isNullOrBlank()
        return JSONObject().apply {
            put("hasToken", hasToken)
            put("tokenSource", if (hasToken) "native" else "none")
            put("tokenEncrypted", secure.isEncrypted())
            put("login", prefs.getString("login", "") ?: "")
            put("defaultRepo", "")
            put("host", hostState.get().toJson())
            put("native", true)
            put("version", BuildConfig.VERSION_NAME)
            put("proxy", false)
        }.toString()
    }

    @JavascriptInterface
    fun setToken(token: String): String {
        if (token.isBlank()) secure.clear() else secure.save(token.trim())
        return JSONObject().put("ok", true).toString()
    }

    @JavascriptInterface
    fun clearToken(): String {
        secure.clear()
        prefs.edit().remove("login").apply()
        return JSONObject().put("ok", true).toString()
    }

    @JavascriptInterface
    fun setHost(json: String): String {
        return try {
            val current = hostState.get()
            val next = HostState.fromJson(JSONObject(json), current)
            hostState.set(next)
            prefs.edit().putString("host_state", next.toJson().toString()).apply()
            client.connectionPool.evictAll()
            DownloadEngine.onHostChanged()
            JSONObject().put("ok", true).put("host", next.toJson()).toString()
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("message", e.message ?: "Invalid host state").toString()
        }
    }

    @JavascriptInterface
    fun setTheme(theme: String) {
        onTheme(theme)
    }

    // ---------------- feature switches / floating window ----------------

    @JavascriptInterface
    fun getFeatures(): String = FeatureFlags.toJson(context)

    @JavascriptInterface
    fun setFeature(key: String, enabled: Boolean): String {
        return try {
            when (key) {
                FeatureFlags.ACCEL, FeatureFlags.KEEPALIVE, FeatureFlags.LINKS -> FeatureFlags.set(context, key, enabled)
                FeatureFlags.FLOATING -> {
                    if (enabled && !android.provider.Settings.canDrawOverlays(context)) {
                        requestOverlayPermission()
                        return JSONObject()
                            .put("ok", false)
                            .put("message", "需要悬浮窗权限，请在系统设置中允许后重试")
                            .put("features", JSONObject(FeatureFlags.toJson(context)))
                            .toString()
                    }
                    setFloatingWindow(enabled)
                }
                else -> return JSONObject().put("ok", false).put("message", "未知开关").toString()
            }
            JSONObject().put("ok", true).put("features", JSONObject(FeatureFlags.toJson(context))).toString()
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("message", e.message ?: "设置失败").toString()
        }
    }

    @JavascriptInterface
    fun setAccelSegments(value: Int): String {
        FeatureFlags.setSegments(context, value)
        return JSONObject().put("ok", true).put("segments", FeatureFlags.segments(context)).toString()
    }

    /** 下载镜像前缀，例如 https://ghproxy.net/；传空字符串表示使用内置镜像列表。 */
    @JavascriptInterface
    fun setDownloadMirror(prefix: String): String {
        val clean = prefix.trim()
        if (clean.isNotEmpty()) {
            val uri = Uri.parse(clean)
            if (uri.scheme != "https" || uri.host.isNullOrBlank()) {
                return JSONObject().put("ok", false).put("message", "镜像地址必须以 https:// 开头").toString()
            }
        }
        FeatureFlags.setMirror(context, clean)
        return JSONObject().put("ok", true).put("features", JSONObject(FeatureFlags.toJson(context))).toString()
    }

    @JavascriptInterface
    fun setDownloadMirrorAuto(enabled: Boolean): String {
        FeatureFlags.setMirrorAuto(context, enabled)
        return JSONObject().put("ok", true).put("features", JSONObject(FeatureFlags.toJson(context))).toString()
    }

    /** 切换内置镜像源（按 id、名称或下标）。 */
    @JavascriptInterface
    fun setMirrorSource(id: String): String {
        val index = FeatureFlags.MIRRORS.indexOfFirst { it.id == id || it.name == id }
            .takeIf { it >= 0 }
            ?: (id.toIntOrNull() ?: 0)
        FeatureFlags.setMirrorIndex(context, index)
        return JSONObject().put("ok", true).put("features", JSONObject(FeatureFlags.toJson(context))).toString()
    }

    @JavascriptInterface
    fun setFloatingWindow(enabled: Boolean) {
        if (enabled) {
            if (!android.provider.Settings.canDrawOverlays(context)) {
                requestOverlayPermission()
                return
            }
            FeatureFlags.set(context, FeatureFlags.FLOATING, true)
            FloatingControlService.start(context)
        } else {
            FeatureFlags.set(context, FeatureFlags.FLOATING, false)
            FloatingControlService.stop(context)
        }
    }

    @JavascriptInterface
    fun requestOverlayPermission() {
        try {
            val intent = Intent(
                android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (_: Exception) {
        }
    }

    @JavascriptInterface
    fun requestIgnoreBatteryOptimizations() {
        try {
            val intent = Intent(
                android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (_: Exception) {
            try {
                context.startActivity(
                    Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            } catch (_: Exception) {
            }
        }
    }

    // ---------------- GitHub OAuth device flow (normal account login) ----------------

    @JavascriptInterface
    fun deviceCode(id: String, clientId: String, scope: String) {
        io.execute {
            try {
                if (clientId.isBlank()) {
                    reject(id, "请先在设置中填写 GitHub OAuth App Client ID")
                    return@execute
                }
                val form = FormBody.Builder()
                    .add("client_id", clientId.trim())
                    .add("scope", scope.ifBlank { "repo read:user workflow notifications gist" })
                    .build()
                val req = Request.Builder()
                    .url("https://github.com/login/device/code")
                    .header("Accept", "application/json")
                    .header("User-Agent", userAgent)
                    .post(form)
                    .build()
                client.newCall(req).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        reject(id, "GitHub 设备授权失败（HTTP ${response.code}）")
                        return@execute
                    }
                    resolve(id, text)
                }
            } catch (e: Exception) {
                reject(id, e.message ?: "设备授权请求失败")
            }
        }
    }

    @JavascriptInterface
    fun deviceToken(id: String, clientId: String, deviceCode: String) {
        io.execute {
            try {
                val form = FormBody.Builder()
                    .add("client_id", clientId.trim())
                    .add("device_code", deviceCode)
                    .add("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
                    .build()
                val req = Request.Builder()
                    .url("https://github.com/login/oauth/access_token")
                    .header("Accept", "application/json")
                    .header("User-Agent", userAgent)
                    .post(form)
                    .build()
                client.newCall(req).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    resolve(id, text.ifBlank { JSONObject().put("error", "empty_response").toString() })
                }
            } catch (e: Exception) {
                reject(id, e.message ?: "设备授权轮询失败")
            }
        }
    }

    @JavascriptInterface
    fun openExternal(url: String) {
        ExternalLinks.open(context, Uri.parse(url))
    }

    /** 在应用内的 GitHub 网页视图中打开 web-only 页面（登录、OAuth 授权、Token 管理等）。 */
    @JavascriptInterface
    fun openWebSheet(url: String) {
        val uri = Uri.parse(url)
        if (uri.scheme != "https") return
        val host = uri.host.orEmpty().lowercase()
        if (host != "github.com" && host != "www.github.com" && host != "gist.github.com" && host != "docs.github.com") {
            return
        }
        try {
            context.startActivity(
                Intent(context, GitHubWebActivity::class.java)
                    .putExtra("url", url)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (_: Exception) {
        }
    }

    @JavascriptInterface
    fun openLinkSettings() {
        try {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Intent(android.provider.Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS, Uri.parse("package:${context.packageName}"))
            } else {
                Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
            }
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
        }
    }

    /** Web 应用完成 JS 初始化后调用，MainActivity 才会派发积压的深链。 */
    @JavascriptInterface
    fun markReady() {
        onWebReady?.invoke()
        DownloadEngine.replay { id, payload -> emitDownload(id, payload) }
        // Warm the TLS connection so the first API call does not pay for it.
        io.execute {
            try {
                client.newCall(
                    Request.Builder()
                        .url("https://api.github.com/rate_limit")
                        .head()
                        .header("User-Agent", userAgent)
                        .build(),
                ).execute().close()
            } catch (_: Exception) {
            }
        }
    }

    /** MainActivity 注入：页面 JS 就绪。 */
    var onWebReady: (() -> Unit)? = null

    // ---------------- async GitHub API ----------------

    @JavascriptInterface
    fun request(id: String, method: String, path: String, body: String) {
        performRequest(id, method, path, body, null)
    }

    /** Same as [request] but with a candidate token that is not stored yet. */
    @JavascriptInterface
    fun requestWithToken(id: String, method: String, path: String, body: String, token: String) {
        performRequest(id, method, path, body, token.trim().takeIf { it.isNotBlank() })
    }

    private fun performRequest(id: String, method: String, path: String, body: String, overrideToken: String?) {
        io.execute {
            if (!path.startsWith("/")) {
                reject(id, "Invalid API path")
                return@execute
            }
            try {
                val httpMethod = method.uppercase()
                val builder = Request.Builder()
                    .url("https://api.github.com$path")
                    .header("Accept", "application/vnd.github+json")
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .header("User-Agent", userAgent)
                val token = overrideToken ?: secure.get()
                if (!token.isNullOrBlank()) builder.header("Authorization", "Bearer $token")
                val reqBody = if (body.isBlank()) null else body.toRequestBody(jsonMedia)
                if (reqBody == null && httpMethod in bodyMethods) {
                    builder.method(httpMethod, ByteArray(0).toRequestBody(null))
                } else {
                    builder.method(httpMethod, reqBody)
                }
                client.newCall(builder.build()).execute().use { response ->
                    val bytes = response.body?.bytes() ?: ByteArray(0)
                    val text = bytes.toString(Charsets.UTF_8)
                    val contentType = response.header("Content-Type") ?: ""
                    val data: Any = when {
                        text.isBlank() -> JSONObject.NULL
                        contentType.contains("json", ignoreCase = true) -> try {
                            JSONTokener(text).nextValue()
                        } catch (e: Exception) {
                            text
                        }
                        else -> text
                    }
                    if (overrideToken == null && path == "/user" && response.code == 200 && data is JSONObject) {
                        val login = data.optString("login", "")
                        if (login.isNotBlank()) prefs.edit().putString("login", login).apply()
                    }
                    val headers = JSONObject()
                    for (name in response.headers.names()) {
                        headers.put(name.lowercase(), response.headers.values(name).joinToString(", "))
                    }
                    val payload = JSONObject()
                        .put("status", response.code)
                        .put("headers", headers)
                        .put("data", data)
                    resolve(id, payload.toString())
                }
            } catch (e: Exception) {
                reject(id, e.message ?: "GitHub 请求失败")
            }
        }
    }

    /** Resolves `{ status, body }` so the web layer can react to 401 and rate limits. */
    @JavascriptInterface
    fun graphql(id: String, body: String) {
        io.execute {
            try {
                val token = secure.get()
                if (token.isNullOrBlank()) {
                    resolve(
                        id,
                        JSONObject()
                            .put("status", 401)
                            .put("body", JSONObject().put("errors", JSONArray().put(JSONObject().put("message", "未配置 Token"))))
                            .toString(),
                    )
                    return@execute
                }
                val req = Request.Builder()
                    .url("https://api.github.com/graphql")
                    .header("Authorization", "Bearer $token")
                    .header("User-Agent", userAgent)
                    .header("Accept", "application/vnd.github+json")
                    .post(body.toRequestBody(jsonMedia))
                    .build()
                client.newCall(req).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    val parsed: Any = when {
                        text.isBlank() -> JSONObject()
                            .put("errors", JSONArray().put(JSONObject().put("message", "HTTP ${response.code}")))
                        else -> try {
                            JSONTokener(text).nextValue()
                        } catch (e: Exception) {
                            text
                        }
                    }
                    resolve(id, JSONObject().put("status", response.code).put("body", parsed).toString())
                }
            } catch (e: Exception) {
                resolve(
                    id,
                    JSONObject()
                        .put("status", 0)
                        .put("body", JSONObject().put("errors", JSONArray().put(JSONObject().put("message", e.message ?: "GraphQL 失败"))))
                        .toString(),
                )
            }
        }
    }

    // ---------------- host mapping health check ----------------

    @JavascriptInterface
    fun testHosts(id: String) {
        io.execute {
            try {
                val state = hostState.get()
                val mappings = HostConfig.mappings
                val results = Collections.synchronizedList(mutableListOf<JSONObject>())
                val latch = CountDownLatch(mappings.size)
                for (mapping in mappings) {
                    testPool.execute {
                        val started = System.nanoTime()
                        var ip: String? = null
                        try {
                            val hosts: Map<String, String> = when (mapping.id) {
                                "official" -> emptyMap()
                                "custom" -> state.custom
                                else -> mapping.hosts
                            }
                            ip = hosts["api.github.com"]
                            if (mapping.id == "custom" && !HostResolver.isIpv4(ip)) {
                                results.add(
                                    JSONObject().put("id", mapping.id).put("ok", false)
                                        .put("ms", 0).put("ip", JSONObject.NULL).put("error", "未配置 API IP"),
                                )
                            } else {
                                val testClient = clientFor(hosts)
                                try {
                                    val req = Request.Builder()
                                        .url("https://api.github.com/rate_limit")
                                        .header("User-Agent", "GitHub Mobile-Healthcheck")
                                        .header("Accept", "application/vnd.github+json")
                                        .build()
                                    testClient.newCall(req).execute().use { r ->
                                        val ms = ((System.nanoTime() - started) / 1_000_000).toInt()
                                        results.add(
                                            JSONObject().put("id", mapping.id)
                                                .put("ok", r.code in 200..499)
                                                .put("ms", ms)
                                                .put("status", r.code)
                                                .put("ip", ip ?: JSONObject.NULL),
                                        )
                                    }
                                } finally {
                                    testClient.connectionPool.evictAll()
                                    testClient.dispatcher.executorService.shutdown()
                                }
                            }
                        } catch (e: Exception) {
                            val ms = ((System.nanoTime() - started) / 1_000_000).toInt()
                            results.add(
                                JSONObject().put("id", mapping.id).put("ok", false).put("ms", ms).put("ip", ip ?: JSONObject.NULL)
                                    .put("error", e.message ?: "连接失败"),
                            )
                        } finally {
                            latch.countDown()
                        }
                    }
                }
                latch.await(22, TimeUnit.SECONDS)
                val ordered = HostConfig.mappings.mapNotNull { m -> results.firstOrNull { it.optString("id") == m.id } }
                val payload = JSONObject().put("proxy", false).put("results", JSONArray(ordered))
                resolve(id, payload.toString())
            } catch (e: Exception) {
                reject(id, e.message ?: "测速失败")
            }
        }
    }

    private fun clientFor(hosts: Map<String, String>): OkHttpClient {
        val dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val ip = hosts[hostname]
                return if (HostResolver.isIpv4(ip)) listOf(InetAddress.getByName(ip)) else Dns.SYSTEM.lookup(hostname)
            }
        }
        return OkHttpClient.Builder()
            .dns(dns)
            .connectionPool(ConnectionPool(0, 1, TimeUnit.NANOSECONDS))
            .dispatcher(okhttp3.Dispatcher())
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    // ---------------- images through the mapped client ----------------

    @JavascriptInterface
    fun fetchText(id: String, url: String) {
        io.execute {
            try {
                val uri = Uri.parse(url)
                val host = uri.host.orEmpty()
                if (uri.scheme != "https" || host != "raw.githubusercontent.com" || !uri.path.orEmpty().startsWith("/wiki/")) {
                    reject(id, "文本地址不在白名单")
                    return@execute
                }
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", userAgent)
                    .header("Accept", "text/plain")
                    .build()
                client.newCall(req).execute().use { response ->
                    if (response.code == 404) {
                        resolve(id, JSONObject().put("status", 404).put("text", "").toString())
                        return@execute
                    }
                    if (!response.isSuccessful) {
                        reject(id, "HTTP ${response.code}")
                        return@execute
                    }
                    resolve(id, JSONObject().put("status", response.code).put("text", response.body?.string().orEmpty()).toString())
                }
            } catch (e: Exception) {
                reject(id, e.message ?: "读取文本失败")
            }
        }
    }

    @JavascriptInterface
    fun fetchImage(id: String, url: String) {
        imagePool.execute {
            try {
                val uri = Uri.parse(url)
                val host = uri.host.orEmpty()
                if (uri.scheme != "https" || !allowedImageHost(host)) {
                    reject(id, "图片域名不在白名单")
                    return@execute
                }
                // Avatars repeat on every screen; serving them from the disk
                // cache removes a full TLS round trip per image.
                readAvatarCache(url)?.let { bytes ->
                    resolve(id, JSONObject().put("dataUrl", dataUrl(bytes)).toString())
                    return@execute
                }
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Mozilla/5.0 GitHub Mobile")
                    .header("Accept", "image/avif,image/webp,image/png,image/svg+xml,image/*,*/*;q=0.8")
                    .build()
                client.newCall(req).execute().use { response ->
                    if (!response.isSuccessful) {
                        reject(id, "HTTP ${response.code}")
                        return@execute
                    }
                    val body = response.body
                    if (body == null) {
                        reject(id, "空响应")
                        return@execute
                    }
                    if (body.contentLength() > MAX_IMAGE_BYTES) {
                        reject(id, "图片过大")
                        return@execute
                    }
                    val bytes = body.bytes()
                    if (bytes.size > MAX_IMAGE_BYTES) {
                        reject(id, "图片过大")
                        return@execute
                    }
                    writeAvatarCache(url, bytes)
                    resolve(id, JSONObject().put("dataUrl", dataUrl(bytes)).toString())
                }
            } catch (e: Exception) {
                reject(id, e.message ?: "图片加载失败")
            }
        }
    }

    private fun dataUrl(bytes: ByteArray): String {
        val mime = sniffMime(bytes)
        return "data:$mime;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    private fun sniffMime(bytes: ByteArray): String {
        fun startsWith(vararg prefix: Int): Boolean {
            if (bytes.size < prefix.size) return false
            return prefix.indices.all { (bytes[it].toInt() and 0xFF) == prefix[it] }
        }
        return when {
            startsWith(0x89, 0x50, 0x4E, 0x47) -> "image/png"
            startsWith(0xFF, 0xD8) -> "image/jpeg"
            startsWith(0x47, 0x49, 0x46) -> "image/gif"
            bytes.size > 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" -> "image/webp"
            else -> "image/png"
        }
    }

    private fun avatarFile(url: String): File {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
        val name = digest.joinToString("") { "%02x".format(it) }.take(40)
        return File(avatarDir, name)
    }

    private fun readAvatarCache(url: String): ByteArray? {
        val file = avatarFile(url)
        if (!file.isFile) return null
        if (System.currentTimeMillis() - file.lastModified() > AVATAR_TTL_MS) {
            file.delete()
            return null
        }
        return try {
            file.readBytes()
        } catch (_: Exception) {
            null
        }
    }

    private fun writeAvatarCache(url: String, bytes: ByteArray) {
        try {
            avatarFile(url).writeBytes(bytes)
        } catch (_: Exception) {
        }
    }

    private fun allowedImageHost(host: String): Boolean {
        if (host.isBlank()) return false
        if (host.endsWith(".githubusercontent.com")) return true
        return IMAGE_HOSTS.any { host == it || host.endsWith(".$it") }
    }

    // ---------------- downloads (forwarded to DownloadEngine) ----------------

    /** MainActivity 注入：没有保存过目录时，弹一次系统目录选择器。 */
    var askDownloadTree: ((String, String, String, String, String) -> Unit)? = null

    /** MainActivity 注入：下载开始时请求通知权限（Android 13+）。 */
    var onDownloadRequested: (() -> Unit)? = null

    /** MainActivity 注入：设置在设置页更改下载目录。 */
    var askDownloadDir: ((String) -> Unit)? = null

    @JavascriptInterface
    fun getDownloadDir(): String {
        val tree = DownloadFiles.savedTree(context)
        return JSONObject().apply {
            put("configured", tree != null)
            put("uri", tree?.toString() ?: "")
            put("label", tree?.let { DownloadFiles.treeLabel(it) } ?: "下载/GitHub Mobile")
        }.toString()
    }

    @JavascriptInterface
    fun chooseDownloadDir(id: String) {
        val ask = askDownloadDir
        if (ask == null) {
            reject(id, "当前环境不支持选择目录")
            return
        }
        ask(id)
    }

    fun resolveDownloadDir(id: String, uri: Uri) {
        resolve(id, JSONObject().apply {
            put("configured", true)
            put("uri", uri.toString())
            put("label", DownloadFiles.treeLabel(uri))
        }.toString())
    }

    fun rejectDownloadDir(id: String, message: String) {
        reject(id, message)
    }

    @JavascriptInterface
    fun startDownload(id: String, url: String, filename: String, accept: String, fallback: String) {
        val uri = Uri.parse(url)
        if (uri.scheme != "https" || !DownloadFiles.allowedDownloadHost(uri.host.orEmpty())) {
            emitDownload(id, JSONObject().put("state", "error").put("error", "下载域名不在白名单").toString())
            return
        }
        val name = DownloadFiles.sanitizeName(filename).ifBlank { "download" }
        val saved = DownloadFiles.savedTree(context)
        if (saved != null) {
            // The app is foreground here, so the foreground service can start
            // even on Android 12+ where background starts are rejected.
            onDownloadRequested?.invoke()
            DownloadEngine.start(context, id, url, name, accept, saved, fallback)
            return
        }
        val ask = askDownloadTree
        if (ask != null) {
            // Start the service before the directory picker opens. The picker
            // result callback runs while the app is still returning to the
            // foreground, and starting a foreground service there is rejected.
            DownloadService.start(context.applicationContext)
            try {
                ask(id, url, name, accept, fallback)
            } catch (e: Exception) {
                DownloadService.sync(context.applicationContext)
                emitDownload(id, JSONObject().put("state", "error").put("error", e.message ?: "无法打开文件夹选择器").toString())
            }
        } else {
            onDownloadRequested?.invoke()
            DownloadEngine.start(context, id, url, name, accept, null, fallback)
        }
    }

    /** 兼容旧调用：没有 API 备用地址。 */
    @JavascriptInterface
    fun startDownload(id: String, url: String, filename: String, accept: String) {
        startDownload(id, url, filename, accept, "")
    }

    /** Web 侧取消：中断传输并丢弃已下载的字节。 */
    @JavascriptInterface
    fun cancelDownload(id: String) {
        DownloadEngine.cancel(context, id)
    }

    /** Web 侧主动拉取当前所有任务状态（页面重建或下载事件监听注册之后）。 */
    @JavascriptInterface
    fun requestDownloadState() {
        DownloadEngine.replay { id, payload -> emitDownload(id, payload) }
    }

    fun downloadCancelled(id: String) {
        DownloadService.sync(context.applicationContext)
        emitDownload(id, JSONObject().put("state", "cancelled").toString())
    }

    fun startDownloadToDefault(id: String, url: String, filename: String, accept: String, fallback: String = "") {
        DownloadEngine.start(context, id, url, filename, accept, null, fallback)
    }

    fun startDownloadToTree(id: String, url: String, filename: String, accept: String, tree: Uri, fallback: String = "") {
        DownloadEngine.start(context, id, url, filename, accept, tree, fallback)
    }

    private fun emitDownload(id: String, payload: String) {
        if (!webViewUsable) return
        val script = "window.__octoDownloadProgress && window.__octoDownloadProgress(${JSONObject.quote(id)}, ${JSONObject.quote(payload)})"
        try {
            webView.post {
                if (!webViewUsable) return@post
                try {
                    webView.evaluateJavascript(script, null)
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
    }

    // ---------------- JS callbacks ----------------

    private fun resolve(id: String, payload: String) {
        val script = "window.__octoDeckResolve(${JSONObject.quote(id)}, ${JSONObject.quote(payload)}, \"\")"
        webView.post {
            try {
                webView.evaluateJavascript(script, null)
            } catch (_: Exception) {
            }
        }
    }

    private fun reject(id: String, message: String) {
        val script = "window.__octoDeckResolve(${JSONObject.quote(id)}, \"\", ${JSONObject.quote(message)})"
        webView.post {
            try {
                webView.evaluateJavascript(script, null)
            } catch (_: Exception) {
            }
        }
    }

    fun shutdown() {
        // Stop touching the WebView from background threads: the activity may be
        // destroyed while a transfer is still running. The engine keeps going
        // and the next activity replays its state.
        webViewUsable = false
        unsubscribeDownloads()
        io.shutdownNow()
        imagePool.shutdownNow()
        testPool.shutdownNow()
        client.connectionPool.evictAll()
    }

    companion object {
        private const val MAX_IMAGE_BYTES = 3 * 1024 * 1024
        private const val AVATAR_TTL_MS = 7L * 24 * 60 * 60 * 1000
        private val IMAGE_HOSTS = listOf(
            "github.com",
            "avatars.githubusercontent.com",
            "raw.githubusercontent.com",
            "user-images.githubusercontent.com",
            "private-user-images.githubusercontent.com",
            "camo.githubusercontent.com",
            "objects.githubusercontent.com",
            "github.githubassets.com",
            "img.shields.io",
            "shields.io",
            "badgen.net",
        )
    }
}
