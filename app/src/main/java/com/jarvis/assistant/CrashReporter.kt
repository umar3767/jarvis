package com.jarvis.assistant

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.AtomicFile
import com.jarvis.assistant.service.JarvisService.Companion.Phase
import java.io.File
import java.io.IOException
import java.util.IdentityHashMap
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Keeps a report of the last crash so the user can share it, since we can't attach a debugger to their phone. */
object CrashReporter {
    private fun file(context: Context) = File(context.filesDir, "last_crash.txt")
    private fun prefs(context: Context) = context.getSharedPreferences("crash", Context.MODE_PRIVATE)

    private const val LIMIT = 48 * 1024
    private fun archive(context: Context) = File(context.filesDir, "previous_crash.txt")
    @Volatile private var phases = listOf(Phase.OFF)

    // Only transitions, never status strings, commands, URLs or provider messages.
    fun record(phase: Phase) {
        if (phases.last() != phase) phases = phases.takeLast(15) + phase
    }

    private fun safeMessage(t: Throwable) = when (t.message) {
        "No enum constant com.jarvis.assistant.ui.ArcReactorView.Mode.SPEAKING",
        "timeout", "Canceled", "Socket closed", "Broken pipe", "Connection reset" -> t.message
        null -> "(none)"
        else -> "[redacted]"
    }

    internal fun report(thread: Thread, error: Throwable): String = buildString {
        val history = phases
        append(header())
        val label = thread.name.takeIf { it == "main" || it == "FinalizerDaemon" } ?: "worker"
        appendLine("Thread: $label #${thread.id}")
        appendLine("State: ${history.last().name}  Events: ${history.joinToString(" > ") { it.name }}")
        val seen = IdentityHashMap<Throwable, Boolean>()
        fun trace(t: Throwable, prefix: String) {
            if (length >= LIMIT || seen.put(t, true) != null) return
            if (seen.size > 128) {
                appendLine("[truncated]")
                return
            }
            appendLine("$prefix${t.javaClass.name}: ${safeMessage(t)}")
            for (frame in t.stackTrace) {
                if (length >= LIMIT) return
                appendLine("    at $frame")
            }
            t.cause?.let { trace(it, "Caused by: ") }
            for (other in t.suppressed) trace(other, "Suppressed: ")
        }
        trace(error, "")
        if (length >= LIMIT) {
            setLength(LIMIT - 16)
            appendLine("[truncated]")
        }
    }

    fun install(app: Application) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val bytes = report(thread, error).toByteArray()
                val target = file(app)
                if (target.exists()) target.renameTo(archive(app))
                val log = AtomicFile(target)
                val out = log.startWrite()
                try {
                    out.write(bytes)
                    log.finishWrite(out)
                } catch (failure: IOException) {
                    log.failWrite(out)
                    throw failure
                }
            } finally {
                // Always delegate termination, even when storage is full or memory is exhausted.
                previous?.uncaughtException(thread, error)
            }
        }
    }

    /** Called from a worker, including the binder query on Android 11+. */
    fun pending(context: Context): String? {
        for (log in listOf(file(context), archive(context))) {
            if (!log.isFile) continue
            val value = try {
                log.bufferedReader().use { reader ->
                    val buf = CharArray(LIMIT)
                    var n = 0
                    while (n < LIMIT) {
                        val count = reader.read(buf, n, LIMIT - n)
                        if (count <= 0) break
                        n += count
                    }
                    if (n > 0) String(buf, 0, n) else null
                }
            } catch (_: IOException) { null } // Try the previous report or Android exit record.
            if (value != null) return value
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val am = context.getSystemService(ActivityManager::class.java)
        val exit = runCatching { am.getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull() }.getOrNull() ?: return null
        val crashed = exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
            exit.reason == ApplicationExitInfo.REASON_CRASH || exit.reason == ApplicationExitInfo.REASON_ANR
        if (!crashed || exit.timestamp <= (prefs(context).all["seen"] as? Long ?: 0L)) return null
        val kind = when (exit.reason) {
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "Native crash"
            ApplicationExitInfo.REASON_ANR -> "App not responding"
            else -> "Crash"
        }
        // Exit descriptions and system ANR dumps can contain private text.
        return header() + "$kind at ${fmt(exit.timestamp)}\nStatus: ${exit.status}\n"
    }

    fun dismiss(context: Context) {
        AtomicFile(file(context)).delete()
        archive(context).delete()
        prefs(context).edit().putLong("seen", System.currentTimeMillis()).apply()
    }

    private fun header() = "Jarvis ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) " +
        "${BuildConfig.FLAVOR} ${BuildConfig.BUILD_TYPE} ${BuildConfig.COMMIT}\n" +
        "Phone: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n" +
        "Time: ${fmt(System.currentTimeMillis())}\n"

    private fun fmt(t: Long) = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(t))
}

open class JarvisApp : Application() {
    internal open fun credentialKey(create: Boolean) = Credentials.deviceKey(create)

    override fun onCreate() {
        super.onCreate()
        CrashReporter.install(this)
        com.jarvis.assistant.voice.ModelDownloader.recover(filesDir)
        Settings(this).migrateCredentials()
    }
}
