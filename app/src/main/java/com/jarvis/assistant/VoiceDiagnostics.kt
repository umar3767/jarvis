package com.jarvis.assistant

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Native aborts cannot run a JVM handler. Only typed events and numeric counters go to disk. */
internal object VoiceDiagnostics {
    enum class Event {
        START, SERVICE, DESTROY, OFF, IDLE, LISTENING, WORKING, SPEAKING,
        FOCUS_GAIN, FOCUS_LOSS, FOCUS_RELEASE, RECORD_START, RECORD_END,
        ASR_LOAD, ASR_CLOSE, ASR_START, ASR_CANCEL, ASR_END, PIPER, KOKORO,
        SYSTEM, CLOUD, TTS_LOAD, TTS_CLOSE, ENQUEUE, DEQUEUE, PLAY, STOP, END, ERROR
    }

    private val incidentLock = Any()
    private val writer = Executors.newSingleThreadScheduledExecutor()
    private const val MAX_EVENTS = 48
    internal const val MAX_TRACE = 4 * 1024 * 1024
    private val events = ArrayDeque<String>()
    private var destination: File? = null
    private var scheduled = false
    private var session = 0
    private val start = System.currentTimeMillis()
    private val prefix = "voice-events-"

    @Synchronized fun install(context: Context) {
        if (destination != null) return
        val dir = context.noBackupFilesDir
        val file = File(dir, "$prefix$start-${Process.myPid()}")
        destination = file
        writer.execute {
            dir.listFiles()?.filter { it.name.startsWith(prefix) && it != file }
                ?.sortedByDescending { it.lastModified() }?.drop(2)?.forEach { it.delete() }
        }
        record(Event.START)
    }

    @Synchronized fun record(event: Event, generation: Int = 0, size: Int = 0) {
        val file = destination ?: return
        if (event == Event.SERVICE) session++
        if (events.size == MAX_EVENTS) events.removeFirst()
        events.addLast("${SystemClock.elapsedRealtime()} $session/$generation ${event.name} $size")
        if (scheduled) return
        scheduled = true
        writer.schedule({
            val snapshot = synchronized(this) {
                scheduled = false
                events.joinToString("\n")
            }
            val header = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) ${BuildConfig.FLAVOR} ${BuildConfig.BUILD_TYPE} ${BuildConfig.COMMIT} pid=${Process.myPid()}\n"
            try {
                atomic(file) { it.write((header + snapshot).toByteArray()) }
            } catch (_: IOException) {
                Log.w("VoiceDiagnostics", "Cannot persist events")
            }
        }, 100, TimeUnit.MILLISECONDS)
    }

    internal fun atomic(file: File, block: (OutputStream) -> Unit) {
        val target = AtomicFile(file)
        val out = target.startWrite()
        try {
            block(out)
            target.finishWrite(out)
        } catch (failure: Throwable) {
            target.failWrite(out)
            throw failure
        }
    }

    internal fun copyBounded(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(16384)
        var total = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (count == 0 || count > MAX_TRACE - total) throw IOException("Invalid trace length")
            output.write(buffer, 0, count)
            total += count
        }
        if (total == 0) throw IOException("Empty trace")
    }

    private fun incident(context: Context) = File(context.noBackupFilesDir, "last-exit.txt")
    private fun raw(context: Context) = File(context.noBackupFilesDir, "native-trace.pb")

    private fun recent(context: Context, pid: Int, timestamp: Long): String {
        val previous = context.noBackupFilesDir.listFiles()?.filter {
            it.name.startsWith(prefix) && it.name.endsWith("-$pid") && it.length() in 1..8192 &&
                (it.name.removePrefix(prefix).substringBefore('-').toLongOrNull() ?: Long.MAX_VALUE) <= timestamp
        }?.maxByOrNull { it.lastModified() } ?: return "unavailable"
        return try { previous.readText() } catch (_: IOException) { "unavailable" }
    }

    // Android ELF files are little endian. Read only the GNU Build ID note, never paths or addresses.
    internal fun buildId(bytes: ByteArray): String? {
        if (bytes.size < 32 || bytes[5] != 1.toByte()) return null
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (buffer.getInt(0) != 0x464c457f) return null
        for (i in 0..bytes.size - 16 step 4) {
            if (buffer.getInt(i) != 4 || buffer.getInt(i + 8) != 3 || buffer.getInt(i + 12) != 0x00554e47) continue
            val n = buffer.getInt(i + 4)
            if (n in 8..64 && i + 16 + n <= bytes.size)
                return bytes.copyOfRange(i + 16, i + 16 + n).joinToString("") { "%02x".format(it) }
        }
        return null
    }

    private fun libraries(context: Context) = listOf("libsherpa-onnx-jni.so", "libonnxruntime.so").joinToString("\n") {
        val id = try {
            File(context.applicationInfo.nativeLibraryDir, it).inputStream().use { stream ->
                val bytes = ByteArray(65536)
                val size = stream.read(bytes)
                if (size <= 0) null else buildId(bytes.copyOf(size))
            }
        } catch (_: IOException) { null }
        "$it Build ID: ${id ?: "unavailable"}"
    }

    @Volatile private var available = false
    fun hasTrace() = available

    fun export(context: Context, output: OutputStream) = synchronized(incidentLock) {
        if (!available) throw IOException("No trace")
        raw(context).inputStream().use { copyBounded(it, output) }
    }

    @RequiresApi(30)
    fun pending(context: Context, seen: Long, header: String): String? = synchronized(incidentLock) {
        val saved = incident(context)
        val cached = try {
            if (saved.length() in 1..32768) saved.readText() else null
        } catch (_: IOException) { null }
        val recorded = cached?.substringBefore(':')?.toLongOrNull() ?: 0
        available = cached?.contains("Trace: protobuf") == true && raw(context).length() in 1..MAX_TRACE.toLong()
        val history = try {
            context.getSystemService(ActivityManager::class.java)
                ?.getHistoricalProcessExitReasons(context.packageName, 0, 16).orEmpty()
        } catch (_: RuntimeException) { emptyList() }
        val exit = history.filter {
            it.timestamp > maxOf(recorded, seen) && it.processName == context.packageName &&
                it.reason in listOf(ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_ANR)
        }.maxByOrNull { it.timestamp } ?: return cached?.takeIf { recorded > seen }
        val native = exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE
        available = false
        // Invalidate the old correlation first, even if the process dies during trace replacement.
        AtomicFile(saved).delete()
        AtomicFile(raw(context)).delete()
        if (native && Build.VERSION.SDK_INT >= 31) {
            try {
                exit.traceInputStream?.use { input ->
                    atomic(raw(context)) { output -> copyBounded(input, output) }
                    available = true
                }
            } catch (_: IOException) {
                Log.w("VoiceDiagnostics", "Missing, incomplete or oversized native trace")
            } catch (_: RuntimeException) {
                Log.w("VoiceDiagnostics", "Native trace unavailable")
            }
        }
        val text = buildString {
            appendLine("${exit.timestamp}:${exit.pid}  Incident (epoch ms:pid)")
            appendLine("Reporting build (may differ from crashed build):")
            append(header)
            appendLine("Process: ${context.packageName} pid=${exit.pid} ABI=${if (Process.is64Bit()) "64" else "32"} bit ${Build.SUPPORTED_ABIS.joinToString()}")
            appendLine("Reason: ${exit.reason} ${if (native) "Native crash" else if (exit.reason == ApplicationExitInfo.REASON_ANR) "ANR" else "Crash"}")
            appendLine("Status: ${exit.status}" + if (native && exit.status == 6) " (consistent with SIGABRT)" else "")
            appendLine("Description: " + if (exit.description == null) "absent" else "[redacted]")
            appendLine("Trace: " + if (available) "protobuf (private)" else "unavailable")
            appendLine("Installed libraries (reporting build):")
            appendLine(libraries(context))
            appendLine("Previous events: ms session/generation event size")
            appendLine(recent(context, exit.pid, exit.timestamp))
        }
        try {
            atomic(saved) { it.write(text.toByteArray()) }
        } catch (_: IOException) { Log.w("VoiceDiagnostics", "Cannot persist exit report") }
        return text
    }

    fun dismiss(context: Context) = synchronized(incidentLock) {
        available = false
        AtomicFile(raw(context)).delete()
        AtomicFile(incident(context)).delete()
        context.noBackupFilesDir.listFiles()?.filter { it.name.startsWith(prefix) && it != destination }?.forEach { it.delete() }
    }
}
