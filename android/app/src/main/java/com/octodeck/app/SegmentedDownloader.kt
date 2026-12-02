package com.octodeck.app

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil
import kotlin.math.min

/**
 * Token-backed multi-connection download used by the "令牌加速" switch.
 *
 * GitHub API / codeload / release assets frequently support Range requests. We
 * probe with a one-byte range, split the file into parallel segments, write
 * them into a temporary file and only then hand the completed file to SAF or
 * MediaStore. If the server does not support ranges the caller falls back to
 * the original single-stream path.
 */
object SegmentedDownloader {

    data class Probe(
        val total: Long,
        val contentType: String?,
        val disposition: String?,
    )

    data class Segment(val index: Int, val start: Long, val end: Long)

    data class Result(val file: File, val total: Long, val probe: Probe)

    private const val MIN_SIZE = 2L * 1024 * 1024
    private const val MIN_SEGMENT = 1L * 1024 * 1024

    fun parseContentRange(value: String?): Long? {
        if (value.isNullOrBlank()) return null
        val total = value.substringAfterLast('/', "").trim()
        if (total == "*" || total.isEmpty()) return null
        return total.toLongOrNull()?.takeIf { it > 0 }
    }

    fun plan(total: Long, requested: Int): List<Segment> {
        if (total <= 0) return emptyList()
        val maxBySize = ceil(total.toDouble() / MIN_SEGMENT).toInt().coerceAtLeast(1)
        val count = min(requested.coerceIn(1, 8), maxBySize)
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
                Probe(total, response.header("Content-Type"), response.header("Content-Disposition"))
            }
        } catch (_: Exception) {
            null
        }
    }

    fun download(
        client: OkHttpClient,
        base: Request,
        probe: Probe,
        segments: Int,
        tempDir: File,
        id: String,
        onProgress: (Long, Long) -> Unit,
    ): Result {
        val plan = plan(probe.total, segments)
        if (plan.isEmpty()) throw IllegalStateException("无效的分段计划")
        val file = File(tempDir, "ghm-accel-${id}.part")
        if (file.exists()) file.delete()
        RandomAccessFile(file, "rw").use { it.setLength(probe.total) }

        val received = AtomicLong(0)
        val lastEmit = AtomicLong(0)
        val pool = Executors.newFixedThreadPool(plan.size)
        try {
            val futures = plan.map { seg ->
                pool.submit {
                    var attempt = 0
                    while (true) {
                        try {
                            downloadSegment(client, base, file, seg, received, probe.total, lastEmit, onProgress)
                            return@submit
                        } catch (e: Exception) {
                            attempt += 1
                            if (attempt >= 3) throw e
                            Thread.sleep(400L * attempt)
                        }
                    }
                }
            }
            for (f in futures) f.get()
        } catch (e: Exception) {
            file.delete()
            throw e
        } finally {
            pool.shutdownNow()
        }

        if (file.length() != probe.total) {
            file.delete()
            throw IllegalStateException("分段下载长度不一致")
        }
        onProgress(probe.total, probe.total)
        return Result(file, probe.total, probe)
    }

    private fun downloadSegment(
        client: OkHttpClient,
        base: Request,
        file: File,
        seg: Segment,
        received: AtomicLong,
        total: Long,
        lastEmit: AtomicLong,
        onProgress: (Long, Long) -> Unit,
    ) {
        val req = base.newBuilder().header("Range", "bytes=${seg.start}-${seg.end}").build()
        client.newCall(req).execute().use { response ->
            if (response.code != 206) throw IllegalStateException("分段请求未被接受（HTTP ${response.code}）")
            val body = response.body ?: throw IllegalStateException("空响应")
            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(seg.start)
                val buffer = ByteArray(64 * 1024)
                val input = body.byteStream()
                var written = 0L
                val expected = seg.end - seg.start + 1
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    raf.write(buffer, 0, read)
                    written += read
                    val now = received.addAndGet(read.toLong())
                    val t = System.currentTimeMillis()
                    val prev = lastEmit.get()
                    if (t - prev >= 200 && lastEmit.compareAndSet(prev, t)) onProgress(now, total)
                }
                if (written != expected) throw IllegalStateException("分段 ${seg.index} 不完整")
            }
        }
    }
}
