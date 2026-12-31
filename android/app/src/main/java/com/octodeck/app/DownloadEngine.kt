package com.octodeck.app

import android.content.Context
import android.net.Uri
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLongArray

/**
 * Process-wide download engine.
 *
 * The engine owns every transfer so a download survives the activity being
 * destroyed, the screen turning off and the process being killed:
 *
 * - bytes always land in a private temporary file, then move to the user's
 *   destination once complete;
 * - unfinished tasks (url, destination, ETag, bytes per segment) are persisted,
 *   so a restarted process resumes instead of starting over;
 * - listeners receive every state change plus a replay of the current state, so
 *   a freshly created WebView shows transfers that started before it existed.
 *
 * The engine has no WebView dependency; [OctoBridge] only forwards events.
 */
object DownloadEngine {

    private const val PREFS = "octodeck"
    private const val TASKS_KEY = "download_tasks"
    private const val MAX_PAYLOADS = 40
    private const val PERSIST_INTERVAL_MS = 2000L
    private const val SINGLE_RESTARTS = 2

    private class Task(
        val id: String,
        val url: String,
        var name: String,
        val accept: String,
        val tree: String?,
        val fallback: String? = null,
        var total: Long = 0,
        var etag: String? = null,
        var segments: Int = 1,
        var written: AtomicLongArray = AtomicLongArray(1),
        val createdAt: Long = System.currentTimeMillis(),
    )

    /** A failure that will not get better by retrying (bad URL, no access). */
    private class PermanentFailure(message: String) : Exception(message)

    private lateinit var app: Context
    private var initialized = false

    private val secure by lazy { SecurePrefs(app) }
    private val prefs by lazy { app.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val tasks = ConcurrentHashMap<String, Task>()
    private val cancelFlags = ConcurrentHashMap<String, AtomicBoolean>()
    private val pausing = ConcurrentHashMap.newKeySet<String>()
    private val calls = ConcurrentHashMap<String, MutableSet<Call>>()
    private val payloads = LinkedHashMap<String, String>()
    private val payloadLock = Any()
    private val listeners = CopyOnWriteArraySet<(String, String) -> Unit>()
    private val pool = (Executors.newFixedThreadPool(3) as ThreadPoolExecutor).apply {
        setKeepAliveTime(30, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
    }

    @Volatile
    private var lastPersist = 0L

    private val client: OkHttpClient by lazy {
        val dispatcher = Dispatcher().apply {
            maxRequests = 16
            maxRequestsPerHost = 16
        }
        OkHttpClient.Builder()
            .dns(MappedDns { hostState() })
            .dispatcher(dispatcher)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    /**
     * Segmented transfers force HTTP/1.1.
     *
     * GitHub's CDN speaks HTTP/2, so eight "parallel" Range requests would be
     * multiplexed over one TCP connection and share a single congestion window —
     * on a lossy mobile link that is barely faster than one stream. One
     * connection per segment is what actually adds bandwidth.
     */
    private val segmentedClient: OkHttpClient by lazy {
        client.newBuilder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectionPool(ConnectionPool(32, 5, TimeUnit.MINUTES))
            .dispatcher(Dispatcher().apply {
                maxRequests = 64
                maxRequestsPerHost = 64
            })
            .build()
    }

    /** Short-timeout client used only to rank mirrors. */
    private val raceClient: OkHttpClient by lazy {
        client.newBuilder()
            .callTimeout(2500, TimeUnit.MILLISECONDS)
            .build()
    }

    /** mirror host -> (time to first byte in ns, measured at ms). */
    private val mirrorSpeed = ConcurrentHashMap<String, Pair<Long, Long>>()

    @Volatile
    private var warming = false

    private const val MIRROR_SPEED_TTL_MS = 10 * 60 * 1000L

    // ---------------- lifecycle ----------------

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        app = context.applicationContext
        if (HostConfig.mappings.isEmpty()) HostConfig.load(app)
        loadTasks()
        cleanOrphans()
        initialized = true
        warmMirrors()
    }

    /**
     * Probes all enabled mirrors once in the background so the floating window
     * can show the fastest source before the first download starts. The results
     * land in the same ten-minute cache [rankMirrors] reads.
     */
    fun warmMirrors() {
        if (!initialized || warming) return
        val candidates = FeatureFlags.mirrorCandidates(app)
        if (candidates.size < 2) return
        warming = true
        Thread {
            try {
                val probeTarget = "https://github.com/octocat/Hello-World/archive/refs/heads/master.zip"
                val urls = candidates.mapNotNull { mirrorUrl(it, probeTarget) }
                rankMirrors(urls).firstOrNull()?.let { noteFastest(it) }
            } catch (_: Exception) {
                // Probing is best effort: a failure just means the first download ranks again.
            } finally {
                warming = false
            }
        }.apply { isDaemon = true }.start()
    }

    fun onHostChanged() {
        if (!initialized) return
        client.connectionPool.evictAll()
    }

    fun activeCount(): Int = cancelFlags.size

    fun hasResumable(): Boolean = initialized && tasks.isNotEmpty()

    fun start(
        context: Context,
        id: String,
        url: String,
        name: String,
        accept: String,
        tree: Uri?,
        fallback: String? = null,
    ) {
        init(context)
        val uri = Uri.parse(url)
        if (uri.scheme != "https" || !DownloadFiles.allowedDownloadHost(uri.host.orEmpty())) {
            emit(id, JSONObject().put("state", "error").put("error", "下载域名不在白名单").toString())
            return
        }
        val task = Task(
            id = id,
            url = url,
            name = DownloadFiles.sanitizeName(name).ifBlank { "download" },
            accept = accept,
            tree = tree?.toString(),
            fallback = fallback?.takeIf { it.isNotBlank() },
        )
        tasks[id] = task
        persist()
        launch(task)
    }

    fun cancel(context: Context, id: String) {
        init(context)
        cancelFlags[id]?.set(true)
        calls[id]?.toList()?.forEach { call ->
            try {
                call.cancel()
            } catch (_: Exception) {
            }
        }
        if (!cancelFlags.containsKey(id)) {
            // Nothing is running: drop the persisted task right away.
            tasks.remove(id)
            tempFile(id).delete()
            persist()
            emit(id, JSONObject().put("state", "cancelled").toString())
        }
    }

    fun resumeAll(context: Context) {
        init(context)
        for (task in tasks.values) {
            if (!cancelFlags.containsKey(task.id)) launch(task)
        }
    }

    /** Stops every transfer but keeps the bytes so they can be resumed later. */
    fun pauseAll() {
        for (id in cancelFlags.keys.toList()) {
            pausing.add(id)
            cancelFlags[id]?.set(true)
            calls[id]?.toList()?.forEach { call ->
                try {
                    call.cancel()
                } catch (_: Exception) {
                }
            }
        }
    }

    fun addListener(listener: (String, String) -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    /** Pushes the current state of every known task to [listener]. */
    fun replay(listener: (String, String) -> Unit) {
        val snapshot = synchronized(payloadLock) { payloads.entries.map { it.key to it.value } }
        for ((id, payload) in snapshot) {
            try {
                listener(id, payload)
            } catch (_: Exception) {
            }
        }
    }

    // ---------------- transfer ----------------

    private fun launch(task: Task) {
        if (cancelFlags.containsKey(task.id)) return
        val flag = AtomicBoolean(false)
        cancelFlags[task.id] = flag
        DownloadService.sync(app)
        try {
            pool.execute {
                try {
                    transfer(task, flag)
                } finally {
                    cancelFlags.remove(task.id)
                    calls.remove(task.id)
                    pausing.remove(task.id)
                    DownloadService.sync(app)
                }
            }
        } catch (e: Exception) {
            cancelFlags.remove(task.id)
            emit(task.id, JSONObject().put("state", "error").put("error", e.message ?: "无法启动下载").toString())
            DownloadService.sync(app)
        }
    }

    private fun transfer(task: Task, cancelled: AtomicBoolean) {
        val id = task.id
        try {
            if (cancelled.get()) throw SegmentedDownloader.Cancelled()
            val token = secure.get()?.takeIf { it.isNotBlank() }
            val temp = tempFile(id)
            temp.parentFile?.mkdirs()

            var lastError: Exception? = null
            for (candidate in candidates(task, token)) {
                if (cancelled.get()) throw SegmentedDownloader.Cancelled()
                try {
                    attempt(task, candidate.token, candidate.url, temp, cancelled)
                    val size = temp.length()
                    val saved = save(task, temp)
                    temp.delete()
                    tasks.remove(id)
                    persist()
                    emit(
                        id,
                        JSONObject()
                            .put("state", "done")
                            .put("name", task.name)
                            .put("path", saved)
                            .put("received", size)
                            .put("total", if (size > 0) size else JSONObject.NULL)
                            .toString(),
                    )
                    return
                } catch (e: SegmentedDownloader.Cancelled) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                    // The next candidate is a different source (mirror or direct),
                    // so bytes and validators from this one cannot be reused.
                    resetProgress(task, temp)
                }
            }
            throw lastError ?: IOException("下载失败")
        } catch (e: SegmentedDownloader.Cancelled) {
            finishAborted(task)
        } catch (e: Exception) {
            val cause = if (e is ExecutionException && e.cause != null) e.cause!! else e
            if (cause is SegmentedDownloader.Cancelled) {
                finishAborted(task)
                return
            }
            val message = cause.message ?: "下载失败"
            if (cause is PermanentFailure) {
                tempFile(id).delete()
                tasks.remove(id)
            }
            persist()
            emit(
                id,
                JSONObject().put("state", "error").put("name", task.name).put("error", message).toString(),
            )
        }
    }

    /** Segmented when the server allows it, single stream otherwise. */
    private fun attempt(task: Task, token: String?, url: String, temp: File, cancelled: AtomicBoolean) {
        val base = baseRequest(task, url, token)
        if (FeatureFlags.isEnabled(app, FeatureFlags.ACCEL)) {
            val probe = SegmentedDownloader.probe(segmentedClient, base)
            if (probe != null) {
                try {
                    segmented(task, base, probe, temp, cancelled)
                    return
                } catch (e: SegmentedDownloader.RestartRequired) {
                    resetProgress(task, temp)
                } catch (e: ExecutionException) {
                    if (e.cause is SegmentedDownloader.RestartRequired) {
                        resetProgress(task, temp)
                    } else {
                        throw e
                    }
                }
            }
        }
        single(task, base, temp, cancelled)
    }

    /**
     * URLs to try in order. Anonymous public downloads may start with a mirror;
     * a mirror failure falls through to the next source and finally to GitHub
     * itself. Token requests are never sent to a third party.
     */
    private fun candidates(task: Task, token: String?): List<Candidate> {
        val out = LinkedHashSet<Candidate>()
        if (isMirrorEligible(task.url)) {
            val mirrors = FeatureFlags.mirrorCandidates(app).mapNotNull { mirrorUrl(it, task.url) }
            // Race the mirrors with a one-byte Range request and use the fastest
            // responder first; dead or slow sources sink to the end.
            val ranked = rankMirrors(mirrors)
            ranked.firstOrNull()?.let { noteFastest(it) }
            for (url in ranked) {
                out.add(Candidate(url, null))
            }
        }
        // Public GitHub URLs do not get the Authorization header: GitHub's web
        // endpoints do not reliably accept it, and private content falls back to
        // the API URL below.
        out.add(Candidate(task.url, if (isApiUrl(task.url)) token else null))
        val fallback = task.fallback
        if (!fallback.isNullOrBlank() && fallback != task.url) {
            out.add(Candidate(fallback, token))
        }
        return out.toList()
    }

    /**
     * Orders mirror URLs by time-to-first-byte; failures end up last.
     *
     * Results are cached per host for ten minutes, so a queue of downloads
     * probes each mirror once instead of once per file. Failures are not
     * cached: a mirror that recovers gets another chance on the next download.
     */
    private fun rankMirrors(urls: List<String>): List<String> {
        if (urls.size < 2) return urls
        val now = System.currentTimeMillis()
        val ranked = LinkedHashMap<String, Long>()
        val pending = ArrayList<String>()
        for (url in urls) {
            val cached = mirrorSpeed[mirrorKey(url)]
            if (cached != null && now - cached.second < MIRROR_SPEED_TTL_MS) {
                ranked[url] = cached.first
            } else {
                pending.add(url)
            }
        }
        if (pending.isNotEmpty()) {
            val pool = Executors.newFixedThreadPool(pending.size)
            try {
                val futures = pending.map { url -> pool.submit<Pair<String, Long>> { url to probeMirror(url) } }
                for (future in futures) {
                    val probe = try {
                        future.get(3, TimeUnit.SECONDS)
                    } catch (_: Exception) {
                        null
                    } ?: continue
                    ranked[probe.first] = probe.second
                    if (probe.second != Long.MAX_VALUE) {
                        mirrorSpeed[mirrorKey(probe.first)] = probe.second to now
                    }
                }
            } finally {
                pool.shutdownNow()
            }
        }
        return ranked.entries.sortedBy { it.value }.map { it.key }.ifEmpty { urls }
    }

    /** Time to first byte for one mirror URL, or [Long.MAX_VALUE] when it fails. */
    private fun probeMirror(url: String): Long {
        val started = System.nanoTime()
        val ok = try {
            val req = Request.Builder()
                .url(url)
                .header("Range", "bytes=0-0")
                .header("Accept-Encoding", "identity")
                .header("User-Agent", "GitHub Mobile/${BuildConfig.VERSION_NAME} Android")
                .build()
            raceClient.newCall(req).execute().use { it.code == 206 || it.code == 200 }
        } catch (_: Exception) {
            false
        }
        return if (ok) System.nanoTime() - started else Long.MAX_VALUE
    }

    private fun mirrorKey(url: String): String = try {
        java.net.URI(url).host ?: url
    } catch (_: Exception) {
        url
    }

    /** Remembers the winner so the floating window and settings can name it. */
    private fun noteFastest(url: String) {
        val score = mirrorSpeed[mirrorKey(url)]?.first ?: return
        if (score == Long.MAX_VALUE) return
        FeatureFlags.recordFastest(app, url)
    }

    private data class Candidate(val url: String, val token: String?)

    private fun isApiUrl(url: String): Boolean = url.startsWith("https://api.github.com/")

    private fun isMirrorEligible(url: String): Boolean =
        url.startsWith("https://github.com/") ||
            url.startsWith("https://codeload.github.com/") ||
            url.startsWith("https://raw.githubusercontent.com/")

    private fun mirrorUrl(prefix: String, url: String): String? {
        if (!isMirrorEligible(url)) return null
        val normalized = if (prefix.endsWith("/")) prefix else "$prefix/"
        return normalized + url
    }

    private fun finishAborted(task: Task) {
        if (pausing.contains(task.id)) {
            // Paused by the system (foreground-service budget): keep the bytes.
            persist()
            emit(task.id, statePayload(task, "paused").toString())
            return
        }
        tempFile(task.id).delete()
        tasks.remove(task.id)
        persist()
        emit(task.id, JSONObject().put("state", "cancelled").put("name", task.name).toString())
    }

    private fun segmented(
        task: Task,
        base: Request,
        probe: SegmentedDownloader.Probe,
        temp: File,
        cancelled: AtomicBoolean,
    ) {
        val plan = SegmentedDownloader.plan(probe.total, FeatureFlags.segments(app))
        if (plan.isEmpty()) throw SegmentedDownloader.RestartRequired("无效的分段计划")
        if (task.segments != plan.size || task.written.length() != plan.size) {
            resetProgress(task, temp, plan.size)
        }
        if (!task.etag.isNullOrBlank() && !probe.etag.isNullOrBlank() && task.etag != probe.etag) {
            resetProgress(task, temp, plan.size)
        }
        task.total = probe.total
        task.etag = probe.etag ?: task.etag
        task.segments = plan.size
        resolveName(task, probe.disposition, probe.contentType)
        SegmentedDownloader.download(
            segmentedClient,
            base,
            probe,
            plan,
            temp,
            task.written,
            { cancelled.get() },
            { call -> track(task.id, call) },
            { received -> progress(task, received) },
        )
        if (task.written.length() == plan.size) {
            var sum = 0L
            for (i in 0 until plan.size) sum += task.written.get(i)
            if (sum != probe.total) throw SegmentedDownloader.RestartRequired("分段总长度不一致")
        }
        persist()
    }

    private fun single(task: Task, base: Request, temp: File, cancelled: AtomicBoolean) {
        if (task.segments != 1 || task.written.length() != 1) {
            // Bytes of a segmented transfer are scattered, a single stream cannot reuse them.
            resetProgress(task, temp)
        }
        var restarts = 0
        while (true) {
            try {
                singleOnce(task, base, temp, cancelled)
                return
            } catch (e: SegmentedDownloader.RestartRequired) {
                restarts += 1
                if (restarts > SINGLE_RESTARTS) throw e
                resetProgress(task, temp)
            }
        }
    }

    private fun singleOnce(task: Task, base: Request, temp: File, cancelled: AtomicBoolean) {
        var written = task.written.get(0)
        val builder = base.newBuilder()
        if (written > 0) {
            builder.header("Range", "bytes=$written-")
            task.etag?.takeIf { it.isNotBlank() }?.let { builder.header("If-Range", it) }
        }
        val call = client.newCall(builder.build())
        track(task.id, call)
        call.execute().use { response ->
            if (response.code == 416) {
                if (task.total > 0 && written >= task.total) return
                throw SegmentedDownloader.RestartRequired("服务器拒绝了续传区间")
            }
            if (!response.isSuccessful) {
                val detail = try {
                    response.body?.string()?.take(300)
                } catch (_: Exception) {
                    null
                }
                val message = "HTTP ${response.code}" + (detail?.takeIf { it.isNotBlank() }?.let { "：$it" } ?: "")
                if (response.code in 400..499 && response.code != 408 && response.code != 429) {
                    throw PermanentFailure(message)
                }
                throw IOException(message)
            }
            val body = response.body ?: throw IOException("服务器返回了空响应")
            if (response.code == 206) {
                val range = SegmentedDownloader.parseContentRangeFull(response.header("Content-Range"))
                    ?: throw SegmentedDownloader.RestartRequired("续传响应缺少 Content-Range")
                if (range.start != written) throw SegmentedDownloader.RestartRequired("续传区间不匹配")
                if (task.total > 0 && range.total != null && range.total != task.total) {
                    throw SegmentedDownloader.RestartRequired("文件长度发生变化")
                }
            } else if (written > 0) {
                // The server ignored the range (or If-Range failed): start over.
                resetProgress(task, temp)
                written = 0
            }
            val etag = response.header("ETag")
            if (!etag.isNullOrBlank()) {
                if (written > 0 && !task.etag.isNullOrBlank() && task.etag != etag) {
                    throw SegmentedDownloader.RestartRequired("文件内容已变化")
                }
                task.etag = etag
            }
            val length = body.contentLength()
            if (length > 0) task.total = written + length
            resolveName(task, response.header("Content-Disposition"), response.header("Content-Type"))

            FileOutputStream(temp, written > 0).use { output ->
                val buffer = ByteArray(64 * 1024)
                val input = body.byteStream()
                var last = 0L
                while (true) {
                    if (cancelled.get()) throw SegmentedDownloader.Cancelled()
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (task.total > 0 && written + read > task.total) {
                        throw SegmentedDownloader.RestartRequired("响应超出文件长度")
                    }
                    output.write(buffer, 0, read)
                    written += read
                    task.written.set(0, written)
                    val now = System.currentTimeMillis()
                    if (now - last >= 200) {
                        last = now
                        progress(task, written)
                        checkpoint()
                    }
                }
                output.flush()
            }
            progress(task, written)
            persist()
        }
    }

    private fun save(task: Task, temp: File): String {
        val tree = task.tree?.let { raw ->
            try {
                Uri.parse(raw)
            } catch (_: Exception) {
                null
            }
        }
        return temp.inputStream().use { input ->
            if (tree != null) DownloadFiles.saveToTree(app, tree, task.name, input)
            else DownloadFiles.saveToDownloads(app, task.name, input)
        }
    }

    private fun baseRequest(task: Task, url: String, token: String?): Request {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", "GitHub Mobile/${BuildConfig.VERSION_NAME} Android")
            .header("Accept", task.accept.ifBlank { "application/octet-stream" })
            .header("Accept-Encoding", "identity")
            .header("X-GitHub-Api-Version", "2022-11-28")
        if (token != null) builder.header("Authorization", "Bearer $token")
        return builder.build()
    }

    private fun resolveName(task: Task, disposition: String?, contentType: String?) {
        var name = task.name
        if (name.isBlank() || name == "download" || name.endsWith(".bin")) {
            val fromHeader = DownloadFiles.filenameFromDisposition(disposition)
            if (fromHeader.isNotBlank()) name = fromHeader
        }
        if (name.isBlank() || name == "download") name = DownloadFiles.urlFilename(task.url) ?: "download"
        task.name = DownloadFiles.sanitizeName(DownloadFiles.ensureExtension(name, contentType)).ifBlank { "download" }
    }

    private fun resetProgress(task: Task, temp: File, segments: Int = 1) {
        temp.delete()
        task.total = 0
        task.etag = null
        task.segments = segments
        task.written = AtomicLongArray(segments)
    }

    private fun track(id: String, call: Call) {
        calls.computeIfAbsent(id) { ConcurrentHashMap.newKeySet() }.add(call)
    }

    // ---------------- events ----------------

    private fun progress(task: Task, received: Long) {
        emit(task.id, statePayload(task, "downloading").put("received", received).toString())
        if (FeatureFlags.isEnabled(app, FeatureFlags.KEEPALIVE)) {
            DownloadService.updateProgress(app, received, task.total)
        }
    }

    private fun statePayload(task: Task, state: String): JSONObject = JSONObject()
        .put("state", state)
        .put("name", task.name)
        .put("received", received(task))
        .put("total", if (task.total > 0) task.total else JSONObject.NULL)

    private fun received(task: Task): Long {
        var sum = 0L
        for (i in 0 until task.written.length()) sum += task.written.get(i)
        return sum
    }

    private fun emit(id: String, payload: String) {
        synchronized(payloadLock) {
            payloads.remove(id)
            payloads[id] = payload
            while (payloads.size > MAX_PAYLOADS) {
                val first = payloads.entries.first()
                payloads.remove(first.key)
            }
        }
        for (listener in listeners) {
            try {
                listener(id, payload)
            } catch (_: Exception) {
            }
        }
    }

    // ---------------- persistence ----------------

    private fun tempDir(): File = File(app.cacheDir, "ghm-dl")

    private fun tempFile(id: String): File {
        val safe = id.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return File(tempDir(), "$safe.part")
    }

    private fun cleanOrphans() {
        val dir = tempDir()
        val files = dir.listFiles() ?: return
        for (file in files) {
            val id = file.name.removeSuffix(".part")
            if (!tasks.containsKey(id)) {
                try {
                    file.delete()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun checkpoint() {
        val now = System.currentTimeMillis()
        if (now - lastPersist < PERSIST_INTERVAL_MS) return
        persist()
    }

    private fun persist() {
        if (!initialized) return
        lastPersist = System.currentTimeMillis()
        val array = JSONArray()
        for (task in tasks.values) {
            val written = JSONArray()
            for (i in 0 until task.written.length()) written.put(task.written.get(i))
            array.put(
                JSONObject()
                    .put("id", task.id)
                    .put("url", task.url)
                    .put("name", task.name)
                    .put("accept", task.accept)
                    .put("tree", task.tree ?: JSONObject.NULL)
                    .put("fallback", task.fallback ?: JSONObject.NULL)
                    .put("total", task.total)
                    .put("etag", task.etag ?: JSONObject.NULL)
                    .put("segments", task.segments)
                    .put("written", written)
                    .put("createdAt", task.createdAt),
            )
        }
        prefs.edit().putString(TASKS_KEY, array.toString()).apply()
    }

    private fun loadTasks() {
        val raw = prefs.getString(TASKS_KEY, null) ?: return
        val array = try {
            JSONArray(raw)
        } catch (_: Exception) {
            return
        }
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val id = obj.optString("id", "")
            val url = obj.optString("url", "")
            if (id.isBlank() || url.isBlank()) continue
            val segments = obj.optInt("segments", 1).coerceIn(1, 8)
            val stored = obj.optJSONArray("written")
            val written = AtomicLongArray(segments)
            if (stored != null) {
                for (s in 0 until minOf(segments, stored.length())) {
                    written.set(s, stored.optLong(s, 0).coerceAtLeast(0))
                }
            }
            tasks[id] = Task(
                id = id,
                url = url,
                name = obj.optString("name", "download").ifBlank { "download" },
                accept = obj.optString("accept", ""),
                tree = if (obj.isNull("tree")) null else obj.optString("tree", "").ifBlank { null },
                fallback = if (obj.isNull("fallback")) null else obj.optString("fallback", "").ifBlank { null },
                total = obj.optLong("total", 0),
                etag = if (obj.isNull("etag")) null else obj.optString("etag", "").ifBlank { null },
                segments = segments,
                written = written,
                createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
            )
        }
    }

    private fun hostState(): HostState = HostState.fromJson(
        prefs.getString("host_state", null),
        HostState(mappingId = HostConfig.defaultMappingId),
    )

}
