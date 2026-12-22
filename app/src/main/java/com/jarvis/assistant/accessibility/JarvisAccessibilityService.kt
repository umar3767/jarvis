package com.jarvis.assistant.accessibility

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.app.KeyguardManager
import com.jarvis.assistant.apps.ScreenItem
import com.jarvis.assistant.apps.YouTubeAction
import com.jarvis.assistant.agent.SensitiveActions
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.RequiresApi
import com.jarvis.assistant.Settings
import com.jarvis.assistant.service.JarvisService
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The agent's hands and eyes. Android only lets an accessibility service read other apps'
 * screens and inject taps, so every phone action goes through here.
 */
class JarvisAccessibilityService : AccessibilityService() {

    @Volatile private var snapshot: ScreenSnapshot? = null

    private data class ReviewedClick(val node: AccessibilityNodeInfo, val clicked: CountDownLatch = CountDownLatch(1))
    @Volatile private var review: ReviewedClick? = null

    /** The task island shown at the top of the screen while Jarvis works. */
    val island by lazy { com.jarvis.assistant.ui.TaskIsland(this) }

    /** The floating bubble shown over other apps (tap to talk). */
    val bubble by lazy { com.jarvis.assistant.ui.FloatingBubble(this) }

    private val bubbleSetting = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "bubble") bubble.refresh()
    }

    /** Hides the bubble when the screen goes off and brings it back after unlocking. */
    private val lockWatcher = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: Intent) {
            // The keyguard may lock a few seconds after the screen goes off, so the bubble waits for an unlock.
            bubble.awaitingUnlock = intent.action == Intent.ACTION_SCREEN_OFF
            bubble.refresh()
        }
    }

    override fun onCreate() {
        super.onCreate()
        getSharedPreferences("jarvis", MODE_PRIVATE).registerOnSharedPreferenceChangeListener(bubbleSetting)
        androidx.core.content.ContextCompat.registerReceiver(
            this, lockWatcher,
            android.content.IntentFilter().apply { addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_USER_PRESENT) },
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onServiceConnected() {
        instance = this
        // An enabled accessibility service is a good moment to make sure the listener is running.
        if (Settings(this).wakeWordEnabled) runCatching { JarvisService.startIfSwitchedOn(this) }
        bubble.foreground = foregroundApp()
        bubble.refresh()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // A new screen or app: the bubble hides inside Jarvis and shows elsewhere.
        if ((event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || event?.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) &&
            Settings(this).showBubble) {
            val app = foregroundApp()
            if (app != null && app != bubble.foreground) { bubble.foreground = app; bubble.refresh() }
        }
        val pending = review ?: return
        if (event?.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED &&
            event.windowId == pending.node.windowId && event.source == pending.node) pending.clicked.countDown()
    }
    override fun onInterrupt() = Unit

    override fun onDestroy() {
        runCatching { island.hide() }
        runCatching { bubble.hide() }
        runCatching { getSharedPreferences("jarvis", MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(bubbleSetting) }
        runCatching { unregisterReceiver(lockWatcher) }
        if (instance === this) instance = null
        super.onDestroy()
    }

    /** The package of the app window that has focus (not the keyboard, the shade or an overlay). */
    private fun foregroundApp(): String? = runCatching {
        windows.firstOrNull { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused }
            ?.root?.packageName?.toString()
    }.getOrNull()

    // ---- Observation ----

    private fun requireUnlocked() {
        check(instance === this && com.jarvis.assistant.ui.Setup.isAccessibilityEnabled(this)) { "Access revoked." }
        val keyguard = getSystemService(KeyguardManager::class.java)
        check(!keyguard.isKeyguardLocked && !keyguard.isDeviceLocked) { "Unlock the device to continue." }
    }

    fun readScreen(maxElements: Int = 300): ScreenSnapshot {
        requireUnlocked()
        return ScreenReader.capture(this, maxElements).also { snapshot = it }
    }

    private fun element(id: Int): AccessibilityNodeInfo {
        requireUnlocked()
        val seen = snapshot ?: error("Read the screen again.")
        val node = seen.elements[id] ?: error("Element unavailable.")
        val root = ScreenReader.activeRoot(this) ?: error("Private or unavailable window.")
        check(root.windowId == seen.windowId && root.packageName?.toString() == seen.foregroundPackage &&
            node.windowId == root.windowId && node.refresh() && node.isVisibleToUser && node.isEnabled) { "The screen changed. Use the new screen list." }
        return node
    }

    /** Screenshot as JPEG, scaled so its width is at most [maxWidth]. Returns bytes and the scale used. */
    @RequiresApi(34)
    fun screenshot(maxWidth: Int = 720): Pair<ByteArray, Float> {
        requireUnlocked()
        check(Settings(this).allowScreenshots) { "Screenshots are turned off in Settings." }
        val latch = CountDownLatch(1)
        var result: Pair<ByteArray, Float>? = null
        var error: String? = null
        val window = ScreenReader.activeRoot(this)?.windowId ?: error("Private or unavailable window.")
        takeScreenshotOfWindow(window, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(shot: ScreenshotResult) {
                val hw = Bitmap.wrapHardwareBuffer(shot.hardwareBuffer, shot.colorSpace)
                val full = hw?.copy(Bitmap.Config.ARGB_8888, false)
                shot.hardwareBuffer.close()
                if (full == null) { error = "could not decode screenshot"; latch.countDown(); return }
                val scale = (maxWidth.toFloat() / full.width).coerceAtMost(1f)
                val scaled = Bitmap.createScaledBitmap(full, (full.width * scale).toInt(), (full.height * scale).toInt(), true)
                val bytes = ByteArrayOutputStream().also { scaled.compress(Bitmap.CompressFormat.JPEG, 70, it) }.toByteArray()
                result = bytes to scale
                latch.countDown()
            }

            override fun onFailure(errorCode: Int) {
                error = "screenshot failed (code $errorCode)"
                latch.countDown()
            }
        })
        latch.await(5, TimeUnit.SECONDS)
        requireUnlocked()
        check(Settings(this).allowScreenshots && ScreenReader.activeRoot(this)?.windowId == window)
        return result ?: throw IllegalStateException(error ?: "screenshot timed out")
    }

    // ---- Actions ----

    /** Spoken replies to a model never authorize a click. Only automate known navigation controls. */
    fun tap(id: Int, canAct: () -> Boolean): String {
        val node = element(id)
        if (!canAct()) return "Task stopped."
        val labels = listOfNotNull(node.text, node.contentDescription).map { it.toString() }.filter { it.isNotBlank() }
        if (node.isEditable && labels.all { SensitiveActions.canNavigate(it, true) }) {
            return if (node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) "Tapped text field." else "Could not focus field."
        }
        if (!node.isClickable || node.isCheckable || labels.isEmpty() || labels.any { !SensitiveActions.canNavigate(it, false) })
            return waitForUserTap(node, canAct)
        return if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) "Tapped [$id]." else "Tap failed."
    }

    /** A coordinate is only a way to identify a listed node, never permission to inject a gesture. */
    fun tapPoint(x: Int, y: Int, canAct: () -> Boolean): String {
        val bounds = Rect()
        val hit = snapshot?.elements?.entries?.filter { it.value.getBoundsInScreen(bounds); bounds.contains(x, y) }
            ?.minByOrNull { it.value.getBoundsInScreen(bounds); bounds.width().toLong() * bounds.height() }
            ?: return SensitiveActions.MANUAL
        return tap(hit.key, canAct)
    }

    private fun waitForUserTap(node: AccessibilityNodeInfo, canAct: () -> Boolean): String {
        var target = node
        while (!target.isClickable) target = target.parent ?: return SensitiveActions.MANUAL
        val pending = ReviewedClick(target)
        review = pending
        try {
            android.os.Handler(mainLooper).post {
                if (canAct() && review === pending) android.widget.Toast.makeText(this,
                    "Проверьте действие на экране. Для подтверждения нажмите кнопку самостоятельно.", android.widget.Toast.LENGTH_LONG).show()
            }
            val end = SystemClock.elapsedRealtime() + 30_000
            while (canAct() && SystemClock.elapsedRealtime() < end) {
                requireUnlocked()
                if (pending.clicked.await(150, TimeUnit.MILLISECONDS)) return "Tapped by you."
                if (rootInActiveWindow?.windowId != node.windowId) break
            }
            return SensitiveActions.MANUAL
        } finally {
            review = null
        }
    }

    fun tapVideoResult(id: Int, title: String): String {
        val node = element(id)
        val item = ScreenItem(id, (node.contentDescription ?: node.text)?.toString().orEmpty(), node.isClickable)
        check(node.packageName == YouTubeAction.packageName && YouTubeAction.pickResult(listOf(item)) == item &&
            YouTubeAction.titleOf(item) == title) { "Video result changed." }
        return if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) "Tapped video." else "Tap failed."
    }

    /**
     * Types [text] into element [id] (or the focused field). [submit] presses Enter, which is done for search boxes only:
     * in a chat, Enter can send the message, which needs the person's confirmation like the Send button.
     */
    fun typeText(id: Int?, text: String, submit: Boolean): String {
        val target = id ?: readScreen().elements.entries.firstOrNull { it.value.isFocused && it.value.isEditable }?.key
            ?: findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { focused -> snapshot?.elements?.entries?.firstOrNull { it.value == focused }?.key }
            ?: error("No text field is focused. Tap the field first, or pass its element_id.")
        val node = element(target)
        check(node.isEditable) { "Element [$target] is not a text field." }
        val search = SensitiveActions.isSearchField(node)
        if (!node.isShowingHintText && !node.text.isNullOrBlank() && !search) return SensitiveActions.MANUAL
        if (!node.isFocused && !node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) return "Could not focus field."
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return "Could not type into that element (is it a text field?)."
        if (!submit) return "Typed text."
        if (!search || !SensitiveActions.isSearchField(element(target))) {
            return "Typed text. Enter was not pressed because this may send it; tap the search or send button instead."
        }
        val entered = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        return if (entered) "Typed text and pressed enter." else "Typed text, but could not press enter; tap the search button instead."
    }

    fun scroll(id: Int?, direction: String): String {
        val targetId = id ?: readScreen().elements.entries.firstOrNull { it.value.isScrollable }?.key
            ?: return "Scroll unavailable."
        var target = element(targetId)
        while (!target.isScrollable) target = target.parent ?: return "Scroll unavailable."
        val action = when (direction) {
            "down", "right" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            "up", "left" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            else -> return "Scroll unavailable."
        }
        return if (target.performAction(action)) "Scrolled $direction." else "Scroll unavailable."
    }

    fun pressKey(key: String): String {
        requireUnlocked()
        val action = when (key) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "screenshot" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) GLOBAL_ACTION_TAKE_SCREENSHOT else return "Screenshots by voice need Android 9 or newer."
            "lock" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) GLOBAL_ACTION_LOCK_SCREEN else return "Locking by voice needs Android 9 or newer."
            else -> return "Unknown key '$key'."
        }
        return if (performGlobalAction(action)) "Pressed $key." else "Could not press $key."
    }

    /** Launches the best-matching installed app by its visible name (or package name). */
    fun openApp(name: String): String {
        requireUnlocked()
        val pm = packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcher, PackageManager.MATCH_ALL)
            .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
            .distinctBy { it.second }
        val q = name.trim().lowercase()
        if (q.isBlank()) return "Specify the app."
        val match = apps.firstOrNull { it.first.lowercase() == q || it.second.lowercase() == q }
            ?: apps.firstOrNull { it.first.lowercase().startsWith(q) }
            ?: apps.firstOrNull { it.first.lowercase().contains(q) || q.contains(it.first.lowercase()) }
            ?: return "No matching app found."
        if (!openPackage(match.second) || !waitForForeground(match.second, 2500)) return "App launch could not be verified."
        return "Opened ${match.first} (${match.second})."
    }

    /** Starts [intent] from the background (accessibility services are allowed to). False if nothing can handle it. */
    fun launch(intent: Intent): Boolean = try {
        requireUnlocked()
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    } catch (_: RuntimeException) {
        false
    }

    /**
     * Launches an app. Uses its launcher activity when that is known (works for apps without a default launch intent,
     * cloned apps and some manufacturer apps), otherwise the package's default launch intent.
     * True if Android accepted the launch (see [waitForForeground] to confirm).
     */
    fun openPackage(packageName: String, activity: String? = null): Boolean {
        if (activity != null) {
            val direct = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setClassName(packageName, activity).addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            if (launch(direct)) return true
        }
        val intent = packageManager.getLaunchIntentForPackage(packageName) ?: return false
        return launch(intent.addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
    }

    /** Waits until [packageName] is the app in front, up to [timeoutMs]. Must not be called on the main thread. */
    fun waitForForeground(packageName: String, timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            requireUnlocked()
            if (rootInActiveWindow?.packageName?.toString() == packageName) return true
            Thread.sleep(150)
        }
        return false
    }

    /** Taps the visible element whose text or description is [text]. */
    fun tapByText(text: String, canAct: () -> Boolean): String {
        val seen = readScreen()
        val matches = seen.elements.filterValues { (it.text ?: it.contentDescription)?.toString().equals(text, ignoreCase = true) }
        val id = matches.keys.singleOrNull() ?: return "Выберите элемент на телефоне."
        return tap(id, canAct)
    }

    companion object {
        @Volatile var instance: JarvisAccessibilityService? = null
            private set
    }
}
