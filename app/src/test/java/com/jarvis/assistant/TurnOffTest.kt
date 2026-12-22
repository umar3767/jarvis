package com.jarvis.assistant

import android.Manifest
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
}
