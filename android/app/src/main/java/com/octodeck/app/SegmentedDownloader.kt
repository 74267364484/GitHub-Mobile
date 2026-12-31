package com.octodeck.app

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.math.min

/**
 * Token-backed multi-connection download used by the "令牌加速" switch.
 *
 * GitHub API / codeload / release assets frequently support Range requests. We
 * probe with a one-byte range, split the file into parallel segments and write
 * them into a temporary file that the caller keeps between runs, so an
 * interrupted transfer resumes from the bytes already on disk.
 *
 * Every segment response is verified before it is trusted: it must be a 206
 * whose `Content-Range` matches the requested window exactly, it must not
 * change the file length or ETag observed by the probe, and it may never write
 * more bytes than the segment owns. Anything else raises [RestartRequired] so
 * the caller can fall back to a single stream.
 */
object SegmentedDownloader {

    data class Probe(
        val total: Long,
        val contentType: String?,
        val disposition: String?,
        val etag: String?,
    )

    data class Segment(val index: Int, val start: Long, val end: Long)

    data class ContentRange(val start: Long, val end: Long, val total: Long?)

    /** Thrown when the transfer was cancelled by the user or the system. */
    class Cancelled : Exception("下载已取消")

    /** Thrown when the server state no longer matches the plan; restart from scratch. */
    class RestartRequired(message: String) : Exception(message)

    private const val MIN_SIZE = 2L * 1024 * 1024
    private const val MIN_SEGMENT = 512L * 1024
    const val MAX_SEGMENTS = 16
    private const val MAX_ATTEMPTS = 4
    private val CONTENT_RANGE = Regex("""^\s*bytes\s+(\d+)-(\d+)/(\*|\d+)\s*$""", RegexOption.IGNORE_CASE)

    fun parseContentRange(value: String?): Long? = parseContentRangeFull(value)?.total

    fun parseContentRangeFull(value: String?): ContentRange? {
        if (value.isNullOrBlank()) return null
        val match = CONTENT_RANGE.find(value) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        if (end < start) return null
        val total = match.groupValues[3].toLongOrNull()?.takeIf { it > 0 }
        return ContentRange(start, end, total)
    }

    fun plan(total: Long, requested: Int): List<Segment> {
        if (total <= 0) return emptyList()
        // Integer division keeps every segment at or above the minimum size.
        val maxBySize = (total / MIN_SEGMENT).toInt().coerceAtLeast(1)
        val count = min(requested.coerceIn(1, MAX_SEGMENTS), maxBySize)
        val chunk = total / count
        val out = ArrayList<Segment>(count)
        var start = 0L
        for (i in 0 until count) {
            val end = if (i == count - 1) total - 1 else start + chunk - 1
            out.add(Segment(i, start, end))
            start = end + 1
        }
        return out
    }

    fun probe(client: OkHttpClient, base: Request, minSize: Long = MIN_SIZE): Probe? {
        return try {
            val req = base.newBuilder().header("Range", "bytes=0-0").build()
            client.newCall(req).execute().use { response ->
                if (response.code != 206) return null
                val total = parseContentRange(response.header("Content-Range")) ?: return null
                if (total < minSize) return null
                Probe(
                    total,
                    response.header("Content-Type"),
                    response.header("Content-Disposition"),
                    response.header("ETag"),
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Downloads [plan] into [file]. [written] carries the bytes already on disk
     * for every segment and is updated in place, so a retry or a resumed task
     * never counts the same byte twice.
     */
    fun download(
        client: OkHttpClient,
        base: Request,
        probe: Probe,
        plan: List<Segment>,
        file: File,
        written: AtomicLongArray,
        cancelled: () -> Boolean,
        onCall: (Call) -> Unit = {},
        onProgress: (Long) -> Unit = {},
    ) {
        if (plan.isEmpty()) throw IllegalStateException("无效的分段计划")
        if (written.length() < plan.size) throw IllegalArgumentException("分段进度数组长度不足")
        RandomAccessFile(file, "rw").use { if (it.length() < probe.total) it.setLength(probe.total) }

        val pool = Executors.newFixedThreadPool(plan.size)
        try {
            val futures = plan.map { seg ->
                pool.submit {
                    var attempt = 0
                    while (true) {
                        if (cancelled()) throw Cancelled()
                        try {
                            downloadSegment(client, base, probe, file, seg, written, cancelled, onCall, onProgress)
                            return@submit
                        } catch (e: Cancelled) {
                            throw e
                        } catch (e: RestartRequired) {
                            throw e
                        } catch (e: Exception) {
                            attempt += 1
                            if (attempt >= MAX_ATTEMPTS) throw e
                            Thread.sleep(400L * attempt)
                        }
                    }
                }
            }
            for (f in futures) f.get()
        } finally {
            pool.shutdownNow()
        }

        for (seg in plan) {
            val expected = seg.end - seg.start + 1
            if (written.get(seg.index) != expected) {
                throw IllegalStateException("分段 ${seg.index} 不完整")
            }
        }
        onProgress(sum(written))
    }

    private fun downloadSegment(
        client: OkHttpClient,
        base: Request,
        probe: Probe,
        file: File,
        seg: Segment,
        written: AtomicLongArray,
        cancelled: () -> Boolean,
        onCall: (Call) -> Unit,
        onProgress: (Long) -> Unit,
    ) {
        val expected = seg.end - seg.start + 1
        val already = written.get(seg.index)
        if (already == expected) return
        if (already > expected) throw RestartRequired("分段 ${seg.index} 进度异常")
        val from = seg.start + already

        val req = base.newBuilder().header("Range", "bytes=$from-${seg.end}").build()
        val call = client.newCall(req)
        onCall(call)
        call.execute().use { response ->
            if (response.code == 200) throw RestartRequired("服务器忽略了分段请求")
            if (response.code != 206) throw IllegalStateException("分段请求未被接受（HTTP ${response.code}）")
            val range = parseContentRangeFull(response.header("Content-Range"))
                ?: throw RestartRequired("分段响应缺少 Content-Range")
            if (range.start != from || range.end != seg.end) throw RestartRequired("分段响应区间不匹配")
            if (range.total != null && range.total != probe.total) throw RestartRequired("文件长度发生变化")
            val etag = response.header("ETag")
            if (!probe.etag.isNullOrBlank() && !etag.isNullOrBlank() && etag != probe.etag) {
                throw RestartRequired("文件内容已变化")
            }
            val body = response.body ?: throw IllegalStateException("空响应")

            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(from)
                val buffer = ByteArray(64 * 1024)
                val input = body.byteStream()
                while (true) {
                    if (cancelled()) throw Cancelled()
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (written.get(seg.index) + read > expected) throw RestartRequired("分段响应超出请求区间")
                    raf.write(buffer, 0, read)
                    written.addAndGet(seg.index, read.toLong())
                    onProgress(sum(written))
                }
                raf.fd.sync()
            }
        }
    }

    private fun sum(written: AtomicLongArray): Long {
        var total = 0L
        for (i in 0 until written.length()) total += written.get(i)
        return total
    }
}
