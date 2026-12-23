package com.jarvis.assistant

import android.Manifest
import android.media.AudioManager
import com.jarvis.assistant.service.SpeechAudio
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.service.JarvisService
import com.jarvis.assistant.voice.VoiceInput
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** "Turn off" must stop listening and stay off. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TurnOffTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val app get() = shadowOf(ApplicationProvider.getApplicationContext<android.app.Application>())

    @Before
    fun setUp() {
        ctx.getSharedPreferences("jarvis", Context.MODE_PRIVATE).edit().clear().commit()
        app.grantPermissions(Manifest.permission.RECORD_AUDIO)
        if (android.os.Build.VERSION.SDK_INT < 33) {
            // Robolectric 26 doesn't auto-grant AndroidX's own signature permission like PackageManager.
            val permission = ctx.packageName + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
            val pm = ctx.packageManager
            val info = pm.getPackageInfo(ctx.packageName, android.content.pm.PackageManager.GET_PERMISSIONS)
            assertTrue(permission in info.requestedPermissions.orEmpty())
            assertTrue(pm.getPermissionInfo(permission, 0).protectionLevel == android.content.pm.PermissionInfo.PROTECTION_SIGNATURE)
            app.grantPermissions(permission)
        }
        JarvisService.resetForTest()
    }

    @Test
    fun turningOffStopsTheServiceWithoutStartingItAgain() {
        assertTrue(JarvisService.start(ctx))
        assertTrue(Settings(ctx).switchedOn)
        app.clearStartedServices()

        JarvisService.stop(ctx)
        assertFalse(Settings(ctx).switchedOn)
        assertNull("turning off must not start the service", app.nextStartedService)
    }

    @Test
    fun missingPermissionAndDisabledWakeCannotOpenTheMic() {
        app.clearStartedServices()
        app.denyPermissions(Manifest.permission.RECORD_AUDIO)
        assertFalse(JarvisService.start(ctx, JarvisService.ACTION_LISTEN))
        assertNull(app.nextStartedService)
        app.grantPermissions(Manifest.permission.RECORD_AUDIO)
        Settings(ctx).apply { switchedOn = true; wakeWordEnabled = false }
        JarvisService.startIfSwitchedOn(ctx)
        assertNull(app.nextStartedService)
    }

    @Test
    fun russianIsDefaultAndEnglishModelsCannotSatisfyRussianSetup() {
        val settings = Settings(ctx)
        val setup = com.jarvis.assistant.ui.Setup
        assertTrue(settings.speechLanguage == "ru" && settings.wakePromptPhrase == "Джарвис")
        assertTrue(settings.followUp && settings.interruptByTalking)
        assertTrue(settings.voiceEngine == "dmitri")
        val speech = com.jarvis.assistant.voice.SpeechModel
        speech.dir(ctx).mkdirs()
        speech.KEEP_FILES.forEach { java.io.File(speech.dir(ctx), it).writeText("fixture") }
        assertFalse(setup.isDone(ctx, com.jarvis.assistant.ui.Setup.Item.SPEECH))
        settings.speechLanguage = "en"
        assertTrue(setup.isDone(ctx, com.jarvis.assistant.ui.Setup.Item.SPEECH))
    }

    @Test
    fun automaticStartsRespectTurnOff() {
        JarvisService.stop(ctx)
        app.clearStartedServices()
        JarvisService.startIfSwitchedOn(ctx) // e.g. phone control reconnecting, or boot
        assertNull(app.nextStartedService)

        JarvisService.start(ctx)
        app.clearStartedServices()
        JarvisService.startIfSwitchedOn(ctx)
        assertTrue(app.nextStartedService != null)
    }

    @Test
    fun aModelLoadFinishingAfterTurnOffDoesNotListenAgain() {
        val voice = VoiceInput(ctx) {}
        var readyCalled = false
        voice.load { readyCalled = true; voice.start() }
        voice.release() // turned off while the models were still loading
        Thread.sleep(300)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertFalse("no callback after release", readyCalled)

        voice.load { readyCalled = true }
        Thread.sleep(300)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertFalse(readyCalled)
    }

    @Test
    fun screenOffCancelsPendingListenAndDiscardsPrivateResult() {
        Settings(ctx).apply { switchedOn = true; wakeWordEnabled = false; embeddedRuntimeEnabled = false }
        val controller = Robolectric.buildService(JarvisService::class.java).create()
        try {
            controller.get().onStartCommand(Intent(JarvisService.ACTION_LISTEN), 0, 1)
            ctx.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
            assertNull(JarvisService.lastResult)
            assertFalse(JarvisService.phase == JarvisService.Companion.Phase.LISTENING)
        } finally { controller.destroy() }
        assertFalse(JarvisService.running)
    }

    @Test
    fun microphoneDoesNotStartAtBootOnAndroid15() {
        Settings(ctx).apply { switchedOn = true; startOnBoot = true }
        app.clearStartedServices()
        com.jarvis.assistant.service.BootReceiver().onReceive(ctx, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertNull(app.nextStartedService)
    }

    @Test
    fun destroyedServiceIsOff() {
        val controller = Robolectric.buildService(JarvisService::class.java).create()
        controller.destroy()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertFalse(JarvisService.running)
    }

    @Config(sdk = [26, 35])
    @Test fun textModeWithoutMicrophoneCannotStartListeningOrRestartItself() {
        Settings(ctx).apply { textOnly = true; embeddedRuntimeEnabled = false; ttsEnabled = false }
        app.denyPermissions(Manifest.permission.RECORD_AUDIO)
        assertFalse(JarvisService.start(ctx, JarvisService.ACTION_LISTEN))
        assertTrue(JarvisService.start(ctx, JarvisService.ACTION_RUN, "Привет"))
        assertFalse(Settings(ctx).switchedOn)
        val controller = Robolectric.buildService(JarvisService::class.java).create()
        try {
            val service = controller.get()
            val turn = Intent(JarvisService.ACTION_RUN).putExtra(JarvisService.EXTRA_TASK, "Почему небо голубое?")
            assertTrue(service.onStartCommand(turn, 0, 1) == android.app.Service.START_NOT_STICKY)
            assertTrue(JarvisService.lastTask == "Почему небо голубое?")
            service.onStartCommand(Intent(JarvisService.ACTION_STOP_TASK), 0, 2)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(JarvisService.phase == JarvisService.Companion.Phase.IDLE)
            assertTrue(service.onStartCommand(null, 0, 3) == android.app.Service.START_NOT_STICKY)
        } finally { controller.destroy() }
    }

    @Test fun revocationStopsBeforeAttemptingToResume() {
        Settings(ctx).apply { switchedOn = true; wakeWordEnabled = false; embeddedRuntimeEnabled = false }
        val controller = Robolectric.buildService(JarvisService::class.java).create()
        try {
            app.denyPermissions(Manifest.permission.RECORD_AUDIO)
            controller.get().onStartCommand(Intent(JarvisService.ACTION_LISTEN), 0, 1)
            assertFalse(Settings(ctx).switchedOn)
            assertNull(JarvisService.lastTask)
        } finally { controller.destroy() }
    }

    @Config(sdk = [26, 35])
    @Test fun oneOfflineServiceDoesNotLeakQuestionsToPhoneOrReplayAfterStop() {
        Settings(ctx).apply {
            textOnly = true
            embeddedRuntimeEnabled = false
            aiMode = com.jarvis.assistant.ai.AiMode.OFFLINE
        }
        val controller = Robolectric.buildService(JarvisService::class.java).create()
        val service = controller.get()
        try {
            val turns = listOf("Привет", "2+2", "Почему небо голубое?", "Эйнштейн", "А почему?",
                "Сколько будет два плюс два", "Доброе утро", "Что такое Telegram?", "Объясни", "Спасибо")
            turns.forEachIndexed { index, question ->
                val intent = Intent(JarvisService.ACTION_RUN).putExtra(JarvisService.EXTRA_TASK, question)
                service.onStartCommand(intent, 0, index + 1)
                val deadline = System.nanoTime() + 5_000_000_000L
                while (JarvisService.lastResult == null && System.nanoTime() < deadline) {
                    shadowOf(Looper.getMainLooper()).idle()
                    Thread.sleep(5)
                }
                org.junit.Assert.assertEquals(question, question, JarvisService.lastTask)
                org.junit.Assert.assertEquals(question, "Выберите модель в настройках.", JarvisService.lastResult)
                assertTrue(JarvisService.phase == JarvisService.Companion.Phase.IDLE)
            }
            service.onStartCommand(Intent(JarvisService.ACTION_STOP_TASK), 0, 11)
            ctx.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(JarvisService.lastResult)
            assertNull(JarvisService.lastTask)
        } finally { controller.destroy() }
    }

    @Config(sdk = [26, 35])
    @Test fun audioFocusDenialAndStaleCallbacksDoNotInterruptAnotherTurn() {
        val manager = shadowOf(ctx.getSystemService(AudioManager::class.java))
        var losses = 0
        val audio = SpeechAudio(ctx, android.os.Handler(Looper.getMainLooper()), { losses++ }, {})
        try {
            manager.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
            assertFalse(audio.acquire())
            manager.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            assertTrue(audio.acquire())
            val first = manager.lastAudioFocusRequest
            audio.release()
            assertTrue(manager.lastAbandonedAudioFocusRequest === first.audioFocusRequest)
            assertTrue(audio.acquire())
            first.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
            assertTrue(losses == 0)
            manager.lastAudioFocusRequest.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            assertTrue(losses == 1)
        } finally { audio.close() }
    }
}
