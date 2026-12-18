package com.octodeck.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * File-name, directory and destination helpers shared by the download engine.
 *
 * Bytes always land in a private temporary file first; these helpers only move
 * a finished file into the user-visible destination (SAF tree or MediaStore).
 */
object DownloadFiles {

    private val DOWNLOAD_HOSTS = listOf(
        "api.github.com",
        "github.com",
        "codeload.github.com",
        "raw.githubusercontent.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "github-releases.githubusercontent.com",
        "uploads.github.com",
    )

    fun allowedDownloadHost(host: String): Boolean {
        if (host.isBlank()) return false
        if (host.endsWith(".githubusercontent.com")) return true
        return DOWNLOAD_HOSTS.any { host == it || host.endsWith(".$it") }
    }

    fun savedTree(context: Context): Uri? {
        val raw = context.getSharedPreferences("octodeck", Context.MODE_PRIVATE)
            .getString("download_tree", null) ?: return null
        return try {
            Uri.parse(raw)
        } catch (_: Exception) {
            null
        }
    }

    fun treeLabel(uri: Uri): String {
        val id = try {
            DocumentsContract.getTreeDocumentId(uri)
        } catch (_: Exception) {
            ""
        }
        val path = id.substringAfter(':', id)
        return if (path.isBlank()) "所选文件夹" else path
    }

    fun sanitizeName(raw: String): String {
        val cleaned = raw.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").trim().trimStart('.')
        return cleaned.take(180)
    }

    fun filenameFromDisposition(value: String?): String {
        if (value.isNullOrBlank()) return ""
        val star = Regex("filename\\*\\s*=\\s*UTF-8''([^;]+)", RegexOption.IGNORE_CASE).find(value)
        if (star != null) {
            return try {
                sanitizeName(Uri.decode(star.groupValues[1].trim().trim('"')))
            } catch (_: Exception) {
                ""
            }
        }
        val plain = Regex("filename\\s*=\\s*\"?([^\";]+)", RegexOption.IGNORE_CASE).find(value)
        return plain?.let { sanitizeName(it.groupValues[1]) } ?: ""
    }

    fun urlFilename(rawUrl: String): String? {
        return try {
            val path = Uri.parse(rawUrl).lastPathSegment ?: return null
            sanitizeName(path).ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    fun ensureExtension(name: String, contentType: String?): String {
        if (name.substringAfterLast('.', "").length in 1..5) return name
        val ext = when (contentType?.substringBefore(';')?.lowercase()) {
            "application/zip" -> ".zip"
            "application/x-tar" -> ".tar"
            "application/gzip" -> ".tar.gz"
            "application/vnd.android.package-archive" -> ".apk"
            "application/pdf" -> ".pdf"
            "image/png" -> ".png"
            "image/jpeg" -> ".jpg"
            "text/plain" -> ".txt"
            else -> ""
        }
        return name + ext
    }

    fun mimeFor(name: String): String {
        return when (name.substringAfterLast('.', "").lowercase()) {
            "zip" -> "application/zip"
            "gz", "tgz" -> "application/gzip"
            "tar" -> "application/x-tar"
            "diff", "patch", "txt", "md", "json", "yml", "yaml", "xml", "log", "csv" -> "text/plain"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "svg" -> "image/svg+xml"
            "webp" -> "image/webp"
            "pdf" -> "application/pdf"
            "apk" -> "application/vnd.android.package-archive"
            "jar" -> "application/java-archive"
            "mp4" -> "video/mp4"
            "mp3" -> "audio/mpeg"
            else -> "application/octet-stream"
        }
    }

    fun saveToTree(context: Context, tree: Uri, name: String, input: InputStream): String {
        val resolver = context.contentResolver
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val doc = DocumentsContract.createDocument(resolver, parent, mimeFor(name), name)
            ?: throw IllegalStateException("无法在所选目录创建文件")
        try {
            resolver.openOutputStream(doc)?.use { output -> copyStream(input, output) }
                ?: throw IllegalStateException("无法写入所选目录")
            return "${treeLabel(tree)}/$name"
        } catch (e: Exception) {
            try {
                DocumentsContract.deleteDocument(resolver, doc)
            } catch (_: Exception) {
            }
            throw e
        }
    }

    fun saveToDownloads(context: Context, name: String, input: InputStream): String {
        val mime = mimeFor(name)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/GitHub Mobile")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val target = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("无法创建下载文件")
            try {
                resolver.openOutputStream(target)?.use { output -> copyStream(input, output) }
                    ?: throw IllegalStateException("无法写入下载文件")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(target, values, null, null)
                return "Downloads/GitHub Mobile/$name"
            } catch (e: Exception) {
                try {
                    resolver.delete(target, null, null)
                } catch (_: Exception) {
                }
                throw e
            }
        }
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
        dir.mkdirs()
        val file = uniqueFile(dir, name)
        FileOutputStream(file).use { output -> copyStream(input, output) }
        return file.absolutePath
    }

    private fun copyStream(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
        }
        output.flush()
    }

    private fun uniqueFile(dir: File, name: String): File {
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var candidate = File(dir, name)
        var index = 1
        while (candidate.exists()) {
            candidate = File(dir, "$stem($index)$ext")
            index++
        }
        return candidate
    }
}
