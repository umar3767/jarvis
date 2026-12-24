package com.jarvis.assistant.voice

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.ArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/** Downloads and unpacks the on-device voice models. */
object ModelDownloader {

    /** The "Hey Jarvis" keyword model: a 17 MB download, of which only ~5 MB of int8 files are kept. */
    fun downloadWakeWord(context: Context, progress: (Int) -> Unit) {
        download(context, WakeModel.URL, WakeModel.dir(context), progress,
            "f170013b4716e41b62b9bfd809687c207cef798ef9bc6534d524e17af9b6561a")
        prune(WakeModel.dir(context), WakeModel.KEEP_FILES)
    }

    /** Offline speech recognition for commands (57 MB download). */
    fun downloadSpeech(context: Context, progress: (Int) -> Unit) {
        download(context, SpeechModel.URL, SpeechModel.dir(context), progress,
            "c8676e5ff9ac2a85296e53ee0fd4d5fb1db6770e7a7647166eeafe349ade6834")
        prune(SpeechModel.dir(context), SpeechModel.KEEP_FILES)
    }

    /** Deletes everything in [dir] except [keep] (sample audio, unused model variants). */
    internal fun prune(dir: File, keep: Set<String>) =
        dir.walkBottomUp().filter { it != dir && it.name !in keep && it.name != "jarvis_keywords.txt" }.forEach { it.delete() }

    /** The ~100 MB Kokoro voice. */
    fun downloadKokoro(context: Context, progress: (Int) -> Unit) =
        download(context, Kokoro.MODEL_URL, Kokoro.modelDir(context), progress,
            "c9f0dd393615805b0bab050c340834d5e684e732aec91c0e860cd30e982c08bd")

    fun downloadRussianSpeech(context: Context, progress: (Int) -> Unit) {
        val dir = File(context.filesDir, "asr-ru")
        download(context, "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/${RussianVoice.ASR}.tar.bz2",
            dir, progress, "6ba68a01ff3c5445aaf2d61e9b97b026f1149dcc9049d11af3f44f55176341d8")
        prune(dir, RussianVoice.speechFiles)
    }

    fun downloadDmitri(context: Context, progress: (Int) -> Unit) =
        download(context, "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/${RussianVoice.TTS}.tar.bz2",
            File(context.filesDir, "piper-ru"), progress, "c86d0803737de13d441923ff3b3f309482fab8d7af3ec85949942809eb9a3660")

    // SHA-256 over sorted relative paths and binary file digests from the pinned upstream archives.
    // Called only on a model worker, under the same lock as installation.
    internal fun valid(dir: File): Boolean {
        val expected = when (dir.name) {
            "asr-ru" -> "b9df033c69dc87b4a7a432647d434db2578bc0739b8d46e4df7e0de6a34b710b"
            "piper-ru" -> "a67a94a5cef07dc1501568b622a543dd8102be8fa7b7e30507cba406cc25e3dd"
            "kws" -> "6221f532aec1df7d506fb835ae3732723ffc11eac48e4cf01d948b4b7d738d49"
            "asr" -> "2f2a0798d11df34be6b15d51d74041b486c95745a1871bde9ace691cee447137"
            "kokoro" -> "38ff0ad338fc89d6c6635c9eb905fb31ec47ad5d8df57feee1a5a70aff0a55e0"
            else -> return false
        }
        val names = when (dir.name) {
            "kws" -> WakeModel.KEEP_FILES
            "asr" -> SpeechModel.KEEP_FILES
            "asr-ru" -> RussianVoice.speechFiles
            else -> {
                val weights = if (dir.name == "piper-ru") listOf("ru_RU-dmitri-medium.onnx")
                    else listOf("model.int8.onnx", "voices.bin")
                weights + "tokens.txt" + File(dir, "espeak-ng-data").walkTopDown()
                    .filter { it.isFile }.map { it.relativeTo(dir).invariantSeparatorsPath }.take(1024)
            }
        }
        return try {
            val total = MessageDigest.getInstance("SHA-256")
            val part = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(65536)
            for (name in names.sorted()) {
                total.update(name.toByteArray())
                File(dir, name).inputStream().use { input ->
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        part.update(buffer, 0, count)
                    }
                }
                total.update(part.digest())
            }
            total.digest().joinToString("") { "%02x".format(it) } == expected
        } catch (_: IOException) { false }
    }

    private val downloads = Any()
    private fun download(
        context: Context,
        url: String,
        target: File,
        progress: (Int) -> Unit,
        expected: String,
    ) {
        synchronized(downloads) {
            val tmp = File(context.cacheDir, target.name + ".download")
            val digest = MessageDigest.getInstance("SHA-256")
            try {
                OkHttpClient.Builder().callTimeout(15, java.util.concurrent.TimeUnit.MINUTES).followSslRedirects(false).build().newCall(Request.Builder().url(url).build()).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("Download failed: HTTP ${resp.code}")
                    val body = resp.body ?: throw IOException("Empty download")
                    val total = body.contentLength()
                    body.byteStream().use { input ->
                        tmp.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            var done = 0L
                            var last = -1
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                if (done + n > 160L * 1024 * 1024) throw IOException("Model archive too large")
                                digest.update(buf, 0, n)
                                out.write(buf, 0, n)
                                done += n
                                // The last 10% of the bar covers unpacking.
                                val pct = if (total > 0) (done * 90 / total).toInt() else 0
                                if (pct != last) { last = pct; progress(pct) }
                            }
                        }
                    }
                }
                if (digest.digest().joinToString("") { "%02x".format(it) } != expected) throw IOException("Invalid model SHA-256")
                unpack(tmp, target, ::openTarBz2)
            } finally {
                tmp.delete()
            }
            progress(100)
        }
    }

    /** A killed process may have moved the working model but not yet installed its replacement. */
    internal fun recover(files: File) {
        for (name in listOf("asr", "kws", "kokoro", "asr-ru", "piper-ru")) {
            val previous = File(files, "$name.previous")
            val target = File(files, name)
            if (previous.isDirectory && !target.exists() && !previous.renameTo(target))
                android.util.Log.w("ModelDownloader", "Model recovery deferred")
        }
    }

    /** Unpacks [file] into [target], dropping the archive's top-level folder. */
    internal fun unpack(file: File, target: File, open: (InputStream) -> ArchiveInputStream<*>) {
        // Unpack next to the target, then swap in, so a failed unpack never leaves a half-installed model.
        val staging = File(target.parentFile, target.name + ".new")
        if (!staging.deleteRecursively() || !staging.mkdirs()) throw IOException("Could not prepare staging directory")
        val root = staging.canonicalPath + File.separator
        try {
            var extracted = false
            var remaining = 512L * 1024 * 1024
            var entries = 0
            val buffer = ByteArray(32768)
            file.inputStream().use { input ->
                open(input).use { archive ->
                    while (true) {
                        val entry = archive.nextEntry ?: break
                        if (++entries > 8192 || entry.size > remaining ||
                            entry is org.apache.commons.compress.archivers.tar.TarArchiveEntry &&
                            (entry.isLink || entry.isSymbolicLink || entry.isSparse)) throw IOException("Unsafe archive")
                        if (entry.name.startsWith('/') || ".." in entry.name.split('/')) throw IOException("Bad archive path")
                        // Strip the archive's top-level folder.
                        val relative = entry.name.substringAfter('/', "")
                        if (relative.isEmpty()) continue
                        val file = File(staging, relative)
                        if (!file.canonicalPath.startsWith(root)) throw IOException("Bad archive entry ${entry.name}")
                        if (entry.isDirectory) file.mkdirs()
                        else {
                            file.parentFile?.mkdirs()
                            file.outputStream().use { output ->
                                while (true) {
                                    val count = archive.read(buffer)
                                    if (count < 0) break
                                    if (count == 0 || count > remaining) throw IOException("Invalid model size")
                                    output.write(buffer, 0, count)
                                    remaining -= count
                                    extracted = true
                                }
                            }
                        }
                    }
                }
            }
            if (!extracted) throw IOException("Empty model archive")
            synchronized(this) {
                val previous = File(target.parentFile, target.name + ".previous")
                if (target.exists() && (!previous.deleteRecursively() || !target.renameTo(previous)))
                    throw IOException("Could not preserve installed model")
                if (!staging.renameTo(target)) {
                    if (previous.exists() && !previous.renameTo(target)) throw IOException("Model recovery pending")
                    throw IOException("Could not install model")
                }
                previous.deleteRecursively()
            }
        } finally {
            staging.deleteRecursively()
        }
    }

    internal fun openTarBz2(input: InputStream): ArchiveInputStream<*> =
        TarArchiveInputStream(BZip2CompressorInputStream(input.buffered()))
}
