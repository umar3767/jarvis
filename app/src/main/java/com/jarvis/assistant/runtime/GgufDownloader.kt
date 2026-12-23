package com.jarvis.assistant.runtime

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest

/**
 * Downloads one large model file (a GGUF) safely: checks free storage first, resumes an interrupted download from
 * where it stopped, follows redirects only over HTTPS, and verifies the finished file (size, GGUF header and SHA-256) before it is put in place. A file that is already complete is never downloaded again.
 * No Android classes, so it is unit-tested on the JVM. Call [download] from a background thread.
 */
class GgufDownloader(
    private val url: String,
    private val dest: File,
    /** Overrides what the server reports. */
    private val expectedSha256: String? = null,
    private val expectedSize: Long? = null,
    private val freeSpace: () -> Long = { (dest.absoluteFile.parentFile ?: File(".")).usableSpace },
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 30_000,
    private val maxAttempts: Int = 5,
    private val retryPauseMs: Long = 1500L,
) {
    sealed interface Result {
        data class Ok(val file: File, val alreadyPresent: Boolean) : Result
        data class Failed(val reason: String, val retryable: Boolean) : Result
        data object Cancelled : Result
    }

    private class Remote(val size: Long?, val sha256: String?)

    @Volatile private var cancelled = false
    fun cancel() { cancelled = true }

    private val part = File(dest.path + ".part")
    private val marker = File(dest.path + ".ok")

    /** Quick local check. Older length-only markers have no proof that a digest was checked. */
    fun isComplete(): Boolean {
        if (!dest.isFile || !marker.isFile || marker.length() !in 1..128) return false
        val saved = try { marker.readText().trim() } catch (_: IOException) { return false }
        val sha = saved.substringAfterLast(' ')
        return SHA.matches(sha) && saved == stamp(sha) &&
            (expectedSha256 == null || expectedSha256.equals(sha, ignoreCase = true)) &&
            (expectedSize == null || dest.length() == expectedSize) && hasGgufHeader(dest)
    }

    private fun stamp(sha: String) = "${dest.length()} ${dest.lastModified()} $sha"

    fun download(onProgress: (done: Long, total: Long) -> Unit = { _, _ -> }, onPhase: (String) -> Unit = {}): Result {
        if (cancelled) return Result.Cancelled
        if (isComplete()) return Result.Ok(dest, alreadyPresent = true)
        dest.absoluteFile.parentFile?.mkdirs()

        onPhase("Проверяю параметры модели")
        val remote = try { fetchRemote() } catch (_: IOException) { return Result.Failed("Сервер модели недоступен.", true) }
        val total = (expectedSize ?: remote.size)?.takeIf { it in 4..(Long.MAX_VALUE - SPACE_MARGIN) }
            ?: return Result.Failed("Некорректный размер модели.", true)
        val sha = (expectedSha256 ?: remote.sha256)?.lowercase()?.takeIf { SHA.matches(it) }
            ?: return Result.Failed("Сервер не предоставил SHA-256 модели.", true)
        if (dest.isFile && dest.length() == total && hasGgufHeader(dest) && sha256Of(dest) == sha) {
            if (cancelled) return Result.Cancelled
            marker.writeText(stamp(sha))
            return Result.Ok(dest, alreadyPresent = true)
        }

        val have = if (part.isFile) part.length() else 0L
        if (have > total) part.delete()
        val needed = total - (if (part.isFile) part.length() else 0L) + SPACE_MARGIN
        if (freeSpace() < needed) {
            return Result.Failed("Not enough storage: about ${needed / 1_000_000} MB free space is needed.", false)
        }

        var attempt = 0
        while (attempt < maxAttempts) {
            if (cancelled) return Result.Cancelled
            attempt++
            onPhase("Загружаю модель")
            try {
                if (!fetchInto(part, total, onProgress)) return Result.Cancelled
                break
            } catch (_: IOException) {
                if (attempt >= maxAttempts) return Result.Failed("Загрузка прервана. Продолжите позже.", true)
                onPhase("Восстанавливаю соединение")
                if (!pause(retryPauseMs * attempt)) return Result.Cancelled
            }
        }

        onPhase("Проверяю модель")
        onProgress(total, total)
        if (part.length() != total) {
            part.delete()
            return Result.Failed("Неверный размер файла модели.", true)
        }
        if (!hasGgufHeader(part)) {
            part.delete()
            return Result.Failed("Неверный формат модели.", true)
        }
        if (sha256Of(part) != sha) {
            part.delete()
            return Result.Failed("SHA-256 модели не совпадает. Повторите загрузку.", true)
        }
        if (cancelled) return Result.Cancelled
        if (!part.renameTo(dest)) return Result.Failed("Не удалось сохранить модель.", false)
        marker.writeText(stamp(sha))
        return Result.Ok(dest, alreadyPresent = false)
    }

    // ---- network ----

    private fun open(target: String, method: String, rangeFrom: Long?): HttpURLConnection {
        var current = target
        repeat(MAX_REDIRECTS) {
            val u = URL(current)
            val local = u.host == "localhost" || u.host == "127.0.0.1"
            if (u.protocol != "https" && !local) throw IOException("Refusing a non-HTTPS download address")
            val c = u.openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = connectTimeoutMs
            c.readTimeout = readTimeoutMs
            c.requestMethod = method
            c.setRequestProperty("User-Agent", "JarvisAssistant")
            if (rangeFrom != null && rangeFrom > 0) c.setRequestProperty("Range", "bytes=$rangeFrom-")
            val code = c.responseCode
            if (code in intArrayOf(301, 302, 303, 307, 308)) {
                val next = c.getHeaderField("Location") ?: throw IOException("Redirect without a location")
                c.disconnect()
                current = URI(current).resolve(next).toString()
                return@repeat
            }
            return c
        }
        throw IOException("Too many redirects")
    }

    /** HEAD without following the first redirect: Hugging Face puts the file's size and SHA-256 on that response. */
    private fun fetchRemote(): Remote {
        var size: Long? = null
        var sha: String? = null
        val first = URL(url).openConnection() as HttpURLConnection
        try {
            val u = URL(url)
            if (u.protocol != "https" && u.host != "localhost" && u.host != "127.0.0.1") throw IOException("Refusing a non-HTTPS download address")
            first.instanceFollowRedirects = false
            first.connectTimeout = connectTimeoutMs
            first.readTimeout = readTimeoutMs
            first.requestMethod = "HEAD"
            first.setRequestProperty("User-Agent", "JarvisAssistant")
            if (first.responseCode !in 200..399) throw IOException("Invalid model response")
            size = first.getHeaderField("X-Linked-Size")?.toLongOrNull()
            sha = first.getHeaderField("X-Linked-ETag")?.trim('"', ' ')?.takeIf { it.length == 64 }
        } finally {
            first.disconnect()
        }
        if (size == null) {
            val c = open(url, "HEAD", null)
            try {
                if (c.responseCode !in 200..299) throw IOException("The server answered ${c.responseCode}")
                size = c.getHeaderField("Content-Length")?.toLongOrNull()
                if (sha == null) sha = c.getHeaderField("X-Linked-ETag")?.trim('"', ' ')?.takeIf { it.length == 64 }
            } finally {
                c.disconnect()
            }
        }
        return Remote(size, sha)
    }

    /** Returns false if cancelled. Throws IOException when the connection drops. */
    private fun fetchInto(target: File, total: Long, onProgress: (Long, Long) -> Unit): Boolean {
        var done = if (target.isFile) target.length() else 0L
        if (done == total) return true
        val c = open(url, "GET", done)
        try {
            val code = c.responseCode
            if (code == 200 && done > 0) { target.delete(); done = 0 } // server ignored the Range header: start over
            else if (code != 200 && code != 206) throw IOException("The server answered $code")
            if (code == 206) {
                val start = c.getHeaderField("Content-Range")?.substringAfter("bytes ")?.substringBefore('-')?.trim()?.toLongOrNull()
                if (start != done) throw IOException("The server resumed from the wrong place")
            }
            RandomAccessFile(target, "rw").use { out ->
                out.seek(done)
                c.inputStream.use { input ->
                    val buf = ByteArray(64 * 1024)
                    var lastReport = 0L
                    while (true) {
                        if (cancelled) return false
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n > total - done) throw IOException("Model exceeds announced size")
                        out.write(buf, 0, n)
                        done += n
                        if (done - lastReport >= 256 * 1024 || done == total) { lastReport = done; onProgress(done, total) }
                    }
                }
            }
        } finally {
            c.disconnect()
        }
        if (done < total) throw IOException("Connection closed early")
        return true
    }

    private fun pause(ms: Long): Boolean {
        var waited = 0L
        while (waited < ms) {
            if (cancelled) return false
            Thread.sleep(50)
            waited += 50
        }
        return true
    }

    companion object {
        private val SHA = Regex("[0-9a-f]{64}")
        private const val MAX_REDIRECTS = 6
        private const val SPACE_MARGIN = 64L * 1024 * 1024

        fun hasGgufHeader(f: File): Boolean = try {
            f.inputStream().use { s -> val h = ByteArray(4); s.read(h) == 4 && String(h, Charsets.US_ASCII) == "GGUF" }
        } catch (_: IOException) {
            false
        }

        fun sha256Of(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { s ->
                val buf = ByteArray(1 shl 20)
                while (true) { val n = s.read(buf); if (n < 0) break; md.update(buf, 0, n) }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
