package com.jarvis.assistant

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NativeDiagnosticsTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()

    private fun record(time: Long, trace: InputStream?, name: String = ctx.packageName) {
        val info = ApplicationExitInfoBuilder.newBuilder()
            .setProcessName(name).setDescription("private path")
            .setReason(ApplicationExitInfo.REASON_CRASH_NATIVE)
            .setTimestamp(time).setPid(345).setStatus(6)
            .apply { if (trace != null) setTraceInputStream(trace) }.build()
        shadowOf(ctx.getSystemService(ActivityManager::class.java)).addApplicationExitInfo(info)
    }

    @Test @Config(sdk = [30, 31, 33, 34, 35])
    fun signalIsSeparateFromJavaAndTraceStaysBinary() {
        val bytes = byteArrayOf(0, -1, 3, 4)
        record(100, bytes.inputStream())
        record(101, null, "unrelated")
        val report = requireNotNull(CrashReporter.pending(ctx))
        assertTrue(report.startsWith("100:345"))
        assertTrue(report.contains("Native crash"))
        assertTrue(report.contains("6 (consistent with SIGABRT)"))
        assertFalse(report.contains("private path"))
        assertEquals(report, CrashReporter.pending(ctx))
        assertEquals(Build.VERSION.SDK_INT >= 31, VoiceDiagnostics.hasTrace())
        if (Build.VERSION.SDK_INT >= 31) {
            val output = ByteArrayOutputStream()
            VoiceDiagnostics.export(ctx, output)
            assertArrayEquals(bytes, output.toByteArray())
        }
        CrashReporter.dismiss(ctx)
        assertNull(CrashReporter.pending(ctx))
        assertFalse(VoiceDiagnostics.hasTrace())
        assertThrows(IOException::class.java) { VoiceDiagnostics.export(ctx, ByteArrayOutputStream()) }
    }

    @Test fun rotatedOrOversizedTraceCannotExposeAnOlderIncident() {
        record(1, byteArrayOf(1).inputStream())
        assertNotNull(CrashReporter.pending(ctx))
        assertTrue(VoiceDiagnostics.hasTrace())
        record(2, object : InputStream() { override fun read(): Int = throw IOException("rotated") })
        assertTrue(CrashReporter.pending(ctx)!!.startsWith("2:345"))
        assertFalse(VoiceDiagnostics.hasTrace())
        record(3, ByteArray(VoiceDiagnostics.MAX_TRACE + 1).inputStream())
        assertTrue(CrashReporter.pending(ctx)!!.contains("Trace: unavailable"))
        assertFalse(File(ctx.noBackupFilesDir, "native-trace.pb").exists())
        record(4, null)
        assertTrue(CrashReporter.pending(ctx)!!.startsWith("4:345"))
    }

    @Test fun extractsOnlyBoundedBuildId() {
        val bytes = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x464c457f).put(2).put(1).apply { position(16) }
            .putInt(4).putInt(8).putInt(3).putInt(0x00554e47).putLong(0x0102030405060708).array()
        assertEquals("0807060504030201", VoiceDiagnostics.buildId(bytes))
        for (n in 0..39) assertNull(VoiceDiagnostics.buildId(bytes.copyOf(n)))
    }
}
