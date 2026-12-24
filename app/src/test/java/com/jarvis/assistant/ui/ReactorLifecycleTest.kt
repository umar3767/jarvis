package com.jarvis.assistant.ui

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.Settings
import com.jarvis.assistant.service.JarvisService
import com.jarvis.assistant.service.JarvisService.Companion.Phase
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class ReactorLifecycleTest {
    private fun reactor(v: View): ArcReactorView? = when (v) {
        is ArcReactorView -> v
        is ViewGroup -> (0 until v.childCount).firstNotNullOfOrNull { reactor(v.getChildAt(it)) }
        else -> null
    }

    @Test fun speakingTransitionUpdatesRealComposeView() {
        Settings(ApplicationProvider.getApplicationContext()).apply { onboarded = true; textOnly = true }
        val running = JarvisService::class.java.getDeclaredField("running").apply { isAccessible = true }
        val random = kotlin.random.Random(901)
        val phase = JarvisService::class.java.getDeclaredField("phase").apply { isAccessible = true }
        try {
            running.setBoolean(null, true)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                repeat(2) {
                    scenario.onActivity { a ->
                        a.supportFragmentManager.executePendingTransactions()
                        for (p in Phase.entries.flatMap { a -> Phase.entries.flatMap { b -> listOf(a, b) } }) {
                            phase.set(null, p)
                            requireNotNull(JarvisService.statusListener).invoke("")
                            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(80))
                            val wave = requireNotNull(reactor(a.window.decorView))
                            assertEquals(p.name, wave.mode.name)
                            repeat(100) {
                                val next = ArcReactorView.Mode.entries.random(random)
                                wave.mode = next
                                assertSame(next, wave.mode)
                            }
                            wave.mode = ArcReactorView.Mode.entries.single { it.name == p.name }
                        }
                    }
                    scenario.recreate()
                }
            }
        } finally {
            running.setBoolean(null, false)
            JarvisService.resetForTest()
        }
    }
}
