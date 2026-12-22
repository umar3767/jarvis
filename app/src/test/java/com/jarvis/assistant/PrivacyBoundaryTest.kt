package com.jarvis.assistant

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.accessibility.ScreenReader
import com.jarvis.assistant.agent.SensitiveActions
import com.jarvis.assistant.ai.AiMode
import com.jarvis.assistant.ai.AiRouter
import com.jarvis.assistant.ai.LocalServerManager
import com.jarvis.assistant.ai.TaskKind
import com.jarvis.assistant.memory.MemoryStore
import com.jarvis.assistant.runtime.EmbeddedRuntime
import com.jarvis.assistant.runtime.RuntimeSocketFactory
import com.jarvis.assistant.service.JarvisService
import com.jarvis.assistant.router.FastActionExecutor
import com.jarvis.assistant.router.FastCommand
import com.jarvis.assistant.router.MemoryIntentParser
import com.jarvis.assistant.tasks.TaskControl
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.InetSocketAddress
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PrivacyBoundaryTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val settings = Settings(app)
    private val memory = MemoryStore.get(app)

    @Before fun reset() {
        app.getSharedPreferences("jarvis", Context.MODE_PRIVATE).edit().clear().commit()
        memory.clearAll()
        JarvisService.resetForTest()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        settings.embeddedRuntimeEnabled = false
    }

    private fun request(service: JarvisService, task: String) = service.onStartCommand(
        Intent().setAction(JarvisService.ACTION_RUN).putExtra(JarvisService.EXTRA_TASK, task), 0, 1)

    @Test fun forgettingUsesTheLocalDeletionPath() {
        val controller = Robolectric.buildService(JarvisService::class.java).create()
        try {
            memory.addFact("my wifi name is test", false)
            request(controller.get(), "forget my wifi name")
            assertTrue(memory.search("wifi").isNotEmpty())
            val executor = FastActionExecutor(app, settings) { memory }
            val intent = requireNotNull(MemoryIntentParser.parse("forget my wifi name"))
            assertFalse(executor.handleMemory(intent, { true }) { "нет" }.success)
            var unlocked = true
            assertFalse(executor.handleMemory(intent, { unlocked }) { unlocked = false; "да" }.success)
            assertTrue(memory.search("wifi").isNotEmpty())
            assertTrue(executor.handleMemory(intent, { true }) { "да" }.success)
            assertTrue(memory.search("wifi").isEmpty())
            assertTrue(memory.history().isEmpty())
            assertEquals("forget my wifi name", JarvisService.lastTask)
            assertEquals(TaskControl.Cancel(null), TaskControl.parse("forget it"))
        } finally { controller.destroy() }
    }

    @Test fun controlFailsClosedWithoutNotificationAccessAndOnLock() {
        val executor = FastActionExecutor(app, settings) { memory }
        val result = executor.execute(FastCommand.Notifications("telegram", true)) { error("No grant") }
        assertTrue(result.handled)
        assertFalse(result.success)
        val lock = shadowOf(app.getSystemService(KeyguardManager::class.java))
        lock.setKeyguardLocked(true)
        try {
            assertFalse(executor.execute(FastCommand.SetAlarm(7, 0)).success)
            assertNull(shadowOf(app).nextStartedActivity)
        } finally { lock.setKeyguardLocked(false) }
    }

    @Test fun cancelledLockedRequestNeverDeletesTheFactAfterUnlock() {
        val lock = shadowOf(app.getSystemService(KeyguardManager::class.java))
        lock.setKeyguardLocked(true)
        val controller = Robolectric.buildService(JarvisService::class.java).create()
        try {
            memory.addFact("my wifi name is test", false)
            request(controller.get(), "forget my wifi name")
            controller.get().onStartCommand(Intent().setAction(JarvisService.ACTION_STOP_TASK), 0, 2)
            lock.setKeyguardLocked(false)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            assertTrue(memory.search("wifi").isNotEmpty())
        } finally { controller.destroy() }
    }

    @Test fun offlineExcludesAllSavedServersEvenOnLoopback() {
        for (url in listOf("https://localhost/v1", "https://192.168.1.6/v1", "https://model.example/v1")) {
            settings.saveProfile(ModelProfile(name = url, providerId = "custom", baseUrl = url, apiKey = "", model = "test"))
        }
        settings.aiMode = AiMode.OFFLINE
        val router = AiRouter(app, settings, LocalServerManager(app, settings), { memory })
        for (kind in TaskKind.entries) assertTrue(router.plan("hello", kind).isEmpty())
    }

    @Test fun savedCredentialsRequireMatchingProviderAndOrigin() {
        val profile = ModelProfile(name = "Mine", providerId = "custom", baseUrl = "https://one.example/v1", apiKey = "dummy", model = "m")
        assertEquals("dummy", ModelProfile.fromJson(profile.toJson()).toConfig().apiKey)
        assertEquals("", ModelProfile.fromJson(profile.toJson().put("base", "https://two.example/v1")).toConfig().apiKey)
        assertEquals("", ModelProfile.fromJson(profile.toJson().put("provider", "openai")).toConfig().apiKey)
        assertEquals("", ModelProfile.fromJson(profile.toJson().also { it.remove("keyOrigin") }).toConfig().apiKey)
    }

    @Test fun screenInspectionWithholdsSensitiveTrees() {
        val root = AccessibilityNodeInfo.obtain()
        for (hint in listOf("Код подтверждения", "Пароль", "Номер карты", "OTP", "CVV", "Код 123456")) {
            root.hintText = hint
            assertTrue(hint, ScreenReader.containsSensitiveContent(root))
        }
        root.hintText = null
        root.isPassword = true
        assertTrue(ScreenReader.containsSensitiveContent(root))
        root.isPassword = false
        root.inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
        assertTrue(ScreenReader.containsSensitiveContent(root))
    }

    @Test fun sensitiveAndUnidentifiedControlsRequireThePersonAtTheScreen() {
        assertTrue(SensitiveActions.canNavigate("Search", false))
        for (label in listOf("Send", "Pay now", "भेजें", "")) assertFalse(SensitiveActions.canNavigate(label, false))
        assertFalse(SensitiveActions.isYes("okay but change the number first"))
    }

    @Test fun runtimeWithoutOwnedChildCannotConnect() {
        assertEquals(com.jarvis.assistant.ai.ServerHealth.State.DOWN, EmbeddedRuntime.get(app).health())
        val factory = RuntimeSocketFactory { null }
        assertThrows(IOException::class.java) {
            factory.createSocket().connect(InetSocketAddress.createUnresolved("localhost", 80), 500)
        }
    }

    @Test fun stickyRestartNeverReplaysACommandAndStopsWhenSwitchedOff() {
        settings.wakeWordEnabled = false
        settings.switchedOn = true
        val service = Robolectric.buildService(JarvisService::class.java).create()
        try {
            val instance = service.get()
            assertEquals(android.app.Service.START_STICKY, instance.onStartCommand(null, 0, 1))
            instance.onTrimMemory(20)
            instance.onTrimMemory(15)
            assertNull(JarvisService.lastTask)
            settings.switchedOn = false
            assertEquals(android.app.Service.START_NOT_STICKY, instance.onStartCommand(null, 0, 2))
        } finally { service.destroy() }
        assertFalse(JarvisService.running)
    }

    @Test fun revokedMicrophoneRejectsNewWork() {
        val controller = Robolectric.buildService(JarvisService::class.java).create()
        try {
            shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
            assertEquals(android.app.Service.START_NOT_STICKY, request(controller.get(), "включи фонарик"))
            assertNull(JarvisService.lastTask)
        } finally { controller.destroy() }
    }

    @Test fun noActiveNetworkExcludesRemoteModels() {
        val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
        shadowOf(cm).setActiveNetworkInfo(null)
        assertTrue(com.jarvis.assistant.ai.Connectivity.disconnected(app))
        settings.aiMode = AiMode.AUTO
        settings.saveProfile(ModelProfile(name = "Cloud", providerId = "custom", baseUrl = "https://example.org/v1", apiKey = "dummy", model = "test"))
        val router = AiRouter(app, settings, LocalServerManager(app, settings), { memory })
        for (kind in TaskKind.entries) assertTrue(router.plan("hello", kind).isEmpty())
    }
}
