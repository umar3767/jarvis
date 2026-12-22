package com.jarvis.assistant.router

import com.jarvis.assistant.isLite
import com.jarvis.assistant.service.JarvisNotifications
import java.util.concurrent.atomic.AtomicReference
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.MediaStore
import android.util.Log
import android.view.KeyEvent
import com.jarvis.assistant.R
import com.jarvis.assistant.Settings
import com.jarvis.assistant.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.agent.SensitiveActions
import com.jarvis.assistant.ai.AiMode
import com.jarvis.assistant.apps.AppAction
import com.jarvis.assistant.apps.ScreenItem
import com.jarvis.assistant.apps.YouTubeAction
import com.jarvis.assistant.contacts.ContactEntry
import com.jarvis.assistant.contacts.ContactMatcher
import com.jarvis.assistant.contacts.ContactResolver
import com.jarvis.assistant.contacts.PermissionActivity
import com.jarvis.assistant.contacts.PhoneNumber
import com.jarvis.assistant.memory.MemoryStore
import com.jarvis.assistant.memory.SensitiveFilter
import com.jarvis.assistant.runtime.EmbeddedRuntime
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import android.provider.Settings as AndroidSettings

/**
 * Runs [FastCommand]s with direct Android APIs: intents, AudioManager, the camera flash, media keys and the
 * accessibility service. No language model is involved. Each action reports what actually happened, and checks the
 * result where Android lets it (app in front, volume level, torch state, music playing) before saying it worked.
 *
 * Call [execute] from a worker thread: some actions wait briefly to verify the outcome.
 */
class FastActionExecutor(
    context: Context,
    private val settings: Settings,
    private val memory: () -> MemoryStore?,
) {
    /**
     * [handled] distinguishes a handled failure from an unsupported request.
     * [app] and [how] tell which app was opened and how it was matched.
     */
    data class Result(
        val handled: Boolean,
        val success: Boolean,
        val message: String,
        val app: AppEntry? = null,
        val how: String = "",
        /** True when the action cannot be taken back (a call was placed). */
        val irreversible: Boolean = false,
    )

    private val app = context.applicationContext
    private val a11y get() = JarvisAccessibilityService.instance

    @Volatile private var appCache: Pair<Long, List<AppEntry>>? = null

    private val resolver by lazy { ContactResolver(app) }

    /**
     * [asker] speaks a question and returns what the user answers (null if nothing). It is used for "which one?" and
     * "call her?" questions. Without it, actions that need an answer do nothing risky.
     */
    fun execute(cmd: FastCommand, asker: ((String) -> String?)? = null): Result = execute(cmd, {}, { true }, asker)

    fun execute(cmd: FastCommand, recordStep: (String) -> Unit, canAct: () -> Boolean = { true }, asker: ((String) -> String?)?): Result = try {
        if (!canAct() || (cmd !is FastCommand.Ask && app.getSystemService(android.app.KeyguardManager::class.java)
                .let { it.isDeviceLocked || it.isKeyguardLocked })) Result(true, false, "Действие остановлено.")
        else run(cmd, recordStep, canAct, asker)
    } catch (e: SecurityException) {
        Log.w(TAG, "${cmd.javaClass.simpleName} not permitted")
        Result(true, false, "Android не разрешил это действие.")
    } catch (e: Exception) {
        Log.w(TAG, "${cmd.javaClass.simpleName} failed")
        Result(true, false, "Не удалось выполнить команду.")
    }

    private fun run(cmd: FastCommand, recordStep: (String) -> Unit, canAct: () -> Boolean, asker: ((String) -> String?)?): Result = when (cmd) {
        is FastCommand.Chain -> if (a11y == null && cmd.steps.any { it is FastCommand.OpenApp }) {
            Result(true, false, "Без доступа к управлению телефоном нельзя проверить запуск приложения.")
        } else runChain(cmd.steps, canAct) { step ->
            execute(step, recordStep, canAct, asker).also { recordStep(it.message) }
        }
        is FastCommand.Notifications -> notifications(cmd, canAct, asker)
        FastCommand.NotificationAccess -> {
            val ok = !isLite && startIntent(Intent(AndroidSettings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            Result(true, ok, if (ok) "Выберите JARVIS и подтвердите доступ в Android." else "Доступ к уведомлениям недоступен.")
        }
        is FastCommand.OpenApp -> openApp(cmd.query, canAct, asker)
        is FastCommand.OpenInstalledApp -> {
            val entry = installedApps().firstOrNull { it.packageName == cmd.packageName }
            if (entry == null) Result(true, false, app.getString(R.string.routine_app_missing))
            else launchApp(entry, "package", canAct)
        }
        is FastCommand.Press -> press(cmd.key)
        is FastCommand.Scroll -> withPhoneControl { svc ->
            val msg = svc.scroll(null, cmd.direction)
            Result(true, msg.startsWith("Scrolled"), if (msg.startsWith("Scrolled")) "Готово." else "Прокрутка недоступна.")
        }
        is FastCommand.Volume -> volume(cmd)
        is FastCommand.Flashlight -> flashlight(cmd, canAct)
        is FastCommand.Media -> media(cmd.action)
        is FastCommand.WebSearch -> webSearch(cmd)
        is FastCommand.Guide -> {
            if (cmd.topic == null) Result(true, true, app.getString(R.string.guide_topics))
            else withPhoneControl { svc ->
                val target = if (cmd.topic != GuideTopic.NOTIFICATIONS) null else {
                    val apps = installedApps()
                    if (cmd.appName == "this app") {
                        val foreground = svc.rootInActiveWindow?.packageName?.toString()
                        val home = app.packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                            PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
                        apps.singleOrNull { it.packageName == foreground && it.packageName != home }
                    }
                    else apps.singleOrNull { Lexicon.normalize(it.label) == cmd.appName }
                }
                if (cmd.topic == GuideTopic.NOTIFICATIONS && target == null) Result(true, false, app.getString(R.string.guide_name_app))
                else {
                    val outcome = com.jarvis.assistant.accessibility.SettingsGuide(svc).run(cmd.topic, target?.packageName, canAct)
                    Result(true, outcome == R.string.guide_changed, app.getString(outcome))
                }
            }
        }
        is FastCommand.OpenSettings -> openSettings(cmd)
        FastCommand.OpenCamera -> {
            val ok = startIntent(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA))
            Result(true, ok, if (ok) "Открываю камеру." else "Не удалось открыть камеру.")
        }
        is FastCommand.SetAlarm -> setAlarm(cmd)
        is FastCommand.SetTimer -> setTimer(cmd)
        is FastCommand.Dial -> {
            val ok = startIntent(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(cmd.number))))
            Result(true, ok, if (ok) "The dialer is open with that number. Tap call to place it." else "I couldn't open the dialer.")
        }
        is FastCommand.CallContact -> callContact(cmd.name, canAct, asker)
        is FastCommand.PlayYouTube -> if (settings.aiMode == AiMode.OFFLINE) Result(true, false, "YouTube search requires an online mode.") else playYouTube(cmd.query, recordStep, canAct)
        is FastCommand.TapText -> withPhoneControl { svc ->
            val msg = svc.tapByText(cmd.text, canAct)
            Result(true, msg.startsWith("Tapped"), if (msg.startsWith("Tapped")) "Готово." else msg, irreversible = msg == "Tapped by you.")
        }
        is FastCommand.TypeText -> withPhoneControl { svc ->
            val msg = try { svc.typeText(null, cmd.text, false) } catch (e: IllegalStateException) { e.message ?: "No text field is focused." }
            Result(true, msg.startsWith("Typed"), if (msg.startsWith("Typed")) "Текст введён." else msg)
        }
        FastCommand.Screenshot -> withPhoneControl { svc ->
            val msg = svc.pressKey("screenshot")
            Result(true, msg.startsWith("Pressed"), if (msg.startsWith("Pressed")) "Taking a screenshot." else "I couldn't take a screenshot.")
        }
        FastCommand.LockScreen -> withPhoneControl { svc ->
            val msg = svc.pressKey("lock")
            Result(true, msg.startsWith("Pressed"), if (msg.startsWith("Pressed")) "Locking the screen." else "I couldn't lock the screen.")
        }
        is FastCommand.Ask -> ask(cmd.kind)
        is FastCommand.SetMode -> setMode(cmd.mode)
        is FastCommand.SetLanguage -> setLanguage(cmd.lang)
        is FastCommand.RuntimeControl -> runtimeControl(cmd.action)
    }

    // ---- Apps ----

    /** Launchable apps, cached for a short time so repeated commands are instant. */
    fun installedApps(): List<AppEntry> {
        val now = SystemClock.elapsedRealtime()
        appCache?.let { if (now - it.first < APP_CACHE_MS) return it.second }
        val pm = app.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val list = pm.queryIntentActivities(launcher, PackageManager.MATCH_ALL)
            .map { AppEntry(it.loadLabel(pm).toString(), it.activityInfo.packageName, it.activityInfo.name) }
            .distinctBy { it.packageName }
        appCache = now to list
        return list
    }

    private fun notifications(cmd: FastCommand.Notifications, canAct: () -> Boolean, ask: ((String) -> String?)?): Result {
        if (isLite) return Result(true, false, "Уведомления доступны только в Full.")
        val listener = JarvisNotifications.connected
            ?: return Result(true, false, "Для настройки скажите «Открой доступ к уведомлениям».")
        val source = cmd.source?.let {
            val match = AppMatcher.match(it, installedApps())
            if (match.how !in setOf("exact", "builtin") || match.app == null)
                return Result(true, false, "Уточните название приложения.")
            match.app
        }
        return listener.query(source, cmd.dismiss, canAct, ask)
    }

    private fun openApp(query: String, canAct: () -> Boolean, asker: ((String) -> String?)?): Result {
        val m = AppMatcher.match(query, installedApps()) { phrase -> runCatching { memory()?.appAlias(phrase) }.getOrNull() }
        val entry = m.app
        if (entry == null) {
            if (m.ambiguous.isNotEmpty()) {
                return Result(true, false, "Уточните приложение — ${m.ambiguous.joinToString(" или ") { it.label }}?")
            }
            m.notInstalled?.let { return Result(true, false, "${it.replaceFirstChar { c -> c.uppercase() }} не установлено на телефоне.") }
            return Result(true, false, "Приложение не найдено.")
        }
        // A match that only "sounds like" the name is confirmed first. A yes teaches Jarvis the name for next time.
        if (m.how in setOf("sound", "fuzzy")) {
            val answer = asker?.invoke("Открыть ${entry.label}?")
            if (!SensitiveActions.isYes(answer)) return Result(true, false, "Отменено.")
            if (!canAct()) return Result(true, false, "Task stopped.")
            learnAlias(query, entry)
        }
        return launchApp(entry, m.how, canAct)
    }

    private fun launchApp(entry: AppEntry, how: String, canAct: () -> Boolean): Result {
        val svc = a11y
        if (!canAct()) return Result(true, false, "Task stopped.")
        val started = if (svc != null) svc.openPackage(entry.packageName, entry.activity) else startLaunchIntent(entry.packageName)
        if (!started) return Result(true, false, "Не удалось открыть ${entry.label}.", entry, how)
        if (svc == null) {
            if (isLite) return Result(true, false, "Запрос на запуск ${entry.label} передан Android. Проверка в Lite недоступна.", entry, how)
            return Result(true, false, "Запрос на запуск ${entry.label} передан Android. Для проверки нужен доступ к управлению телефоном.", entry, how)
        }
        val shown = svc.waitForForeground(entry.packageName, FOREGROUND_WAIT_MS)
        val msg = if (shown) "Открыто приложение ${entry.label}." else "Не удалось подтвердить запуск ${entry.label}."
        return Result(true, shown, msg, entry, how)
    }

    private fun startLaunchIntent(pkg: String): Boolean {
        val intent = app.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        return startIntent(intent)
    }

    // ---- Navigation and screen ----

    private fun press(key: String): Result = withPhoneControl { svc ->
        val msg = svc.pressKey(key)
        val ok = msg.startsWith("Pressed")
        val say = when (key) {
            "back" -> "Назад."
            "home" -> "Главный экран."
            "recents" -> "Недавние приложения."
            "notifications" -> "Уведомления."
            "quick_settings" -> "Быстрые настройки."
            else -> "Done."
        }
        Result(true, ok, if (ok) say else "I couldn't do that.")
    }

    private inline fun withPhoneControl(block: (JarvisAccessibilityService) -> Result): Result {
        val svc = a11y ?: return Result(true, false, if (isLite) "Управление интерфейсом недоступно в Lite." else "Включите управление телефоном в настройках JARVIS.")
        return block(svc)
    }

    // ---- Sound, flashlight, media ----

    private fun volume(cmd: FastCommand.Volume): Result {
        val am = app.getSystemService(AudioManager::class.java)
        val stream = AudioManager.STREAM_MUSIC
        val max = am.getStreamMaxVolume(stream).coerceAtLeast(1)
        val before = am.getStreamVolume(stream)
        when (cmd.change) {
            VolumeChange.UP -> am.adjustStreamVolume(stream, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            VolumeChange.DOWN -> am.adjustStreamVolume(stream, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            VolumeChange.MUTE -> am.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
            VolumeChange.UNMUTE -> am.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
            VolumeChange.SET -> {
                val level = ((cmd.percent ?: 50) * max / 100f).roundToInt().coerceIn(0, max)
                am.setStreamVolume(stream, level, AudioManager.FLAG_SHOW_UI)
                if (am.getStreamVolume(stream) != level) return Result(true, false, app.getString(R.string.routine_volume_failed))
            }
        }
        val after = am.getStreamVolume(stream)
        val muted = am.isStreamMute(stream)
        val verified = when (cmd.change) {
            VolumeChange.UP -> after > before || after == max
            VolumeChange.DOWN -> after < before || after == 0
            VolumeChange.MUTE -> muted
            VolumeChange.UNMUTE -> !muted
            VolumeChange.SET -> true // checked against the requested level above
        }
        if (!verified) return Result(true, false, app.getString(R.string.routine_volume_failed))
        val percent = (after * 100f / max).roundToInt()
        return Result(true, true, if (muted) "Звук выключен." else "Громкость — $percent%.")
    }

    private fun flashlight(cmd: FastCommand.Flashlight, canAct: () -> Boolean): Result {
        val cm = app.getSystemService(CameraManager::class.java)
        val cameraId = cm.cameraIdList.firstOrNull { id ->
            val c = cm.getCameraCharacteristics(id)
            c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: return Result(true, false, "Фонарик недоступен.")
        val state = AtomicReference<Boolean?>()
        val callback = object : CameraManager.TorchCallback() {
            override fun onTorchModeChanged(id: String, enabled: Boolean) {
                if (id == cameraId) state.set(enabled)
            }
            override fun onTorchModeUnavailable(id: String) {
                if (id == cameraId) state.set(null)
            }
        }
        cm.registerTorchCallback(callback, Handler(Looper.getMainLooper()))
        try {
            val failed = Result(true, false, "Не удалось проверить состояние фонарика.")
            if (!waitUntil(800) { state.get() != null } || !canAct()) return failed
            val want = cmd.on ?: !(state.get() ?: return failed)
            cm.setTorchMode(cameraId, want)
            if (!waitUntil(800) { state.get() == want }) return failed
            return Result(true, true, if (want) "Фонарик включён." else "Фонарик выключен.")
        } finally {
            cm.unregisterTorchCallback(callback)
        }
    }

    private fun media(action: MediaAction): Result {
        val am = app.getSystemService(AudioManager::class.java)
        val playing = am.isMusicActive
        if (!playing && action != MediaAction.PLAY) {
            return Result(true, action == MediaAction.PAUSE, "Сейчас ничего не воспроизводится.")
        }
        val code = when (action) {
            MediaAction.PLAY -> KeyEvent.KEYCODE_MEDIA_PLAY
            MediaAction.PAUSE -> KeyEvent.KEYCODE_MEDIA_PAUSE
            MediaAction.NEXT -> KeyEvent.KEYCODE_MEDIA_NEXT
            MediaAction.PREVIOUS -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
        }
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        return when (action) {
            MediaAction.PAUSE ->
                if (waitUntil(900) { !am.isMusicActive }) Result(true, true, "Пауза.")
                else Result(true, false, "Музыка всё ещё играет.")
            MediaAction.PLAY ->
                if (waitUntil(1500) { am.isMusicActive }) Result(true, true, "Воспроизведение включено.")
                else Result(true, false, "Не удалось начать воспроизведение. Откройте плеер.")
            MediaAction.NEXT -> Result(true, true, "Команда переключения на следующий трек отправлена.")
            MediaAction.PREVIOUS -> Result(true, true, "Команда переключения на предыдущий трек отправлена.")
        }
    }

    private fun waitUntil(ms: Long, condition: () -> Boolean): Boolean {
        val end = SystemClock.elapsedRealtime() + ms
        while (true) {
            if (condition()) return true
            if (SystemClock.elapsedRealtime() >= end) return false
            Thread.sleep(60)
        }
    }

    // ---- Search, settings, clock ----

    private fun webSearch(cmd: FastCommand.WebSearch): Result {
        if (settings.aiMode == AiMode.OFFLINE) return Result(true, false, "Web search requires an online mode.")
        val q = URLEncoder.encode(cmd.query, "UTF-8")
        val youtube = cmd.site == "youtube"
        val url = if (youtube) "https://www.youtube.com/results?search_query=$q" else "https://www.google.com/search?q=$q"
        val ok = startIntent(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        val where = if (youtube) "YouTube" else "Google"
        return Result(true, ok, if (ok) "Searching $where for ${cmd.query}." else "I couldn't start the search.")
    }

    private fun openSettings(cmd: FastCommand.OpenSettings): Result {
        val action = when (cmd.page) {
            "wifi" -> AndroidSettings.ACTION_WIFI_SETTINGS
            "bluetooth" -> AndroidSettings.ACTION_BLUETOOTH_SETTINGS
            "battery" -> AndroidSettings.ACTION_BATTERY_SAVER_SETTINGS
            "display" -> AndroidSettings.ACTION_DISPLAY_SETTINGS
            "sound" -> AndroidSettings.ACTION_SOUND_SETTINGS
            "location" -> AndroidSettings.ACTION_LOCATION_SOURCE_SETTINGS
            "airplane" -> AndroidSettings.ACTION_AIRPLANE_MODE_SETTINGS
            "hotspot", "data" -> AndroidSettings.ACTION_WIRELESS_SETTINGS
            "apps" -> AndroidSettings.ACTION_APPLICATION_SETTINGS
            "storage" -> AndroidSettings.ACTION_INTERNAL_STORAGE_SETTINGS
            "accessibility" -> AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS
            "developer" -> AndroidSettings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
            "date" -> AndroidSettings.ACTION_DATE_SETTINGS
            "language" -> AndroidSettings.ACTION_LOCALE_SETTINGS
            "notification" -> "android.settings.ALL_APPS_NOTIFICATION_SETTINGS"
            else -> AndroidSettings.ACTION_SETTINGS
        }
        val ok = startIntent(Intent(action)) || startIntent(Intent(AndroidSettings.ACTION_SETTINGS))
        val name = cmd.page.replaceFirstChar { it.uppercase() }
        return when {
            !ok -> Result(true, false, "I couldn't open settings.")
            cmd.page == "settings" -> Result(true, true, "Открываю настройки.")
            cmd.toggleRequested -> Result(true, true, "Android doesn't let apps switch $name directly, so I opened its settings.")
            else -> Result(true, true, "Opening $name settings.")
        }
    }

    private fun setAlarm(cmd: FastCommand.SetAlarm): Result {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, cmd.hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, cmd.minute)
            .putExtra(AlarmClock.EXTRA_MESSAGE, "Jarvis")
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        val ok = startIntent(intent)
        val label = "%02d:%02d".format(Locale.US, cmd.hour, cmd.minute)
        return Result(true, ok, if (ok) "Запрос на будильник в $label передан часам." else "Не удалось открыть часы.")
    }

    private fun setTimer(cmd: FastCommand.SetTimer): Result {
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, cmd.seconds)
            .putExtra(AlarmClock.EXTRA_MESSAGE, "Jarvis")
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        val ok = startIntent(intent)
        return Result(true, ok, if (ok) "Запрос на таймер передан часам." else "Не удалось открыть часы.")
    }

    // ---- Actions inside other apps ----

    /**
     * Searches YouTube in the YouTube app, taps the first real video result and checks whether sound starts. It reports
     * what it could confirm: a result picked, and audio playing. YouTube may show an ad first, ask to sign in, or change
     * its screens; in those cases the answer says so instead of claiming playback.
     */
    private fun playYouTube(rawQuery: String, recordStep: (String) -> Unit, canAct: () -> Boolean): Result {
        val query = YouTubeAction.cleanQuery(rawQuery)
        val svc = a11y ?: return Result(true, false, if (isLite) "Управление интерфейсом недоступно в Lite." else "Включите управление телефоном в настройках JARVIS.")
        val installed = installedApps().any { it.packageName == YouTubeAction.packageName }
        if (!installed) {
            val url = "https://www.youtube.com/results?search_query=" + URLEncoder.encode(query, "UTF-8")
            val ok = startIntent(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            return Result(true, ok, if (ok) "YouTube isn't installed, so I searched for $query in the browser. I can't start playback there." else "I couldn't open YouTube.")
        }
        val search = Intent(Intent.ACTION_SEARCH).setPackage(YouTubeAction.packageName).putExtra(android.app.SearchManager.QUERY, query)
        if (!svc.launch(search)) return Result(true, false, "I couldn't open YouTube's search.")
        recordStep("Requested a search in YouTube.")
        if (!svc.waitForForeground(YouTubeAction.packageName, 6_000)) {
            return Result(true, false, "I asked YouTube to search for $query, but I couldn't confirm that it opened.")
        }
        recordStep("Opened YouTube.")
        val pick = waitForResult(svc, YouTubeAction, 8_000)
            ?: return Result(true, false, "YouTube is showing results for $query, but I couldn't pick a video myself. It's on the screen.")
        recordStep("Found a video in the search results.")
        if (!canAct()) return Result(true, false, "Task stopped.")
        val tapped = svc.tapVideoResult(pick.first, pick.second)
        if (!tapped.startsWith("Tapped")) return Result(true, false, "I found a video but couldn't tap it.")
        val am = app.getSystemService(AudioManager::class.java)
        recordStep("Tapped the video.")
        val title = pick.second
        return if (waitUntil(9_000) { am.isMusicActive }) Result(true, true, "Playing $title.")
        else Result(true, false, "I opened $title, but I can't confirm that it's playing. It may be loading or showing an ad.")
    }

    /** Reads the screen every half second until [action] finds a result to tap. Returns the element id and a title. */
    private fun waitForResult(svc: JarvisAccessibilityService, action: AppAction, timeoutMs: Long): Pair<Int, String>? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            val shot = svc.readScreen(150)
            if (shot.foregroundPackage == action.packageName) {
                val items = shot.elements.map { (id, node) ->
                    ScreenItem(id, (node.contentDescription ?: node.text)?.toString().orEmpty(), node.isClickable)
                }
                action.pickResult(items)?.let { return it.id to action.titleOf(it) }
            }
            Thread.sleep(500)
        }
        return null
    }

    // ---- Calling ----

    private fun askForPermissions() {
        startIntent(PermissionActivity.intent(app))
    }

    private fun callContact(name: String, canAct: () -> Boolean, asker: ((String) -> String?)?): Result {
        if (isLite) return Result(true, false, "Contact calls are unavailable in Jarvis Lite.")
        if (!resolver.hasContactsPermission()) {
            askForPermissions()
            return Result(true, false, "I need permission to read your contacts before I can call $name. I've opened the permission screen.")
        }
        val match = ContactMatcher.find(name, resolver.contacts())
        val contact: ContactEntry = when {
            match.matches.isEmpty() -> return Result(true, false, "I couldn't find anyone called $name in your contacts.")
            match.ambiguous -> {
                val options = match.matches.joinToString(" or ") { it.name }
                if (asker == null) return Result(true, false, "$name matches $options. Please say the full name.")
                val answer = asker("Which one: $options?")
                ContactMatcher.pick(answer.orEmpty(), match.matches)
                    ?: return Result(true, false, "I'm not sure which one you meant, so I haven't called anyone.")
            }
            else -> match.matches.single()
        }
        val number = ContactMatcher.bestNumber(contact) ?: return Result(true, false, "${contact.name} has no phone number saved.")

        if (asker == null) return dialInstead(contact, number)
        val answer = asker("Позвонить ${ContactMatcher.describe(contact, number)} по номеру ${number.number}?")
        if (!SensitiveActions.isYes(answer)) return Result(true, false, "Вызов отменён.")
        if (!canAct()) return Result(true, false, "Task stopped.")
        return placeCall(contact, number)
    }

    private fun uriFor(n: PhoneNumber) = Uri.parse("tel:" + Uri.encode(n.number.filter { it.isDigit() || it == '+' }))

    private fun dialInstead(contact: ContactEntry, number: PhoneNumber): Result {
        val ok = startIntent(Intent(Intent.ACTION_DIAL, uriFor(number)))
        return Result(true, ok, if (ok) "I opened the dialer with ${contact.name}'s number. Tap call to place it." else "I couldn't open the dialer.")
    }

    // CALL_PHONE is checked through ContactResolver.hasCallPermission() just below; lint cannot see through that.
    @SuppressLint("MissingPermission")
    private fun placeCall(contact: ContactEntry, number: PhoneNumber): Result {
        if (!resolver.hasCallPermission()) {
            askForPermissions()
            val r = dialInstead(contact, number)
            return r.copy(message = if (r.success) "I'm not allowed to place calls yet, so I opened the dialer with ${contact.name}'s number. Tap call." else r.message)
        }
        if (!startIntent(Intent(Intent.ACTION_CALL, uriFor(number)))) return Result(true, false, "I couldn't start the call to ${contact.name}.")
        if (!resolver.hasPhoneStatePermission()) {
            return Result(true, true, "I've asked Android to call ${contact.name}. I can't confirm that it connected.", irreversible = true)
        }
        return if (waitUntil(7_000) { resolver.inCall() }) Result(true, true, "Calling ${contact.name}.", irreversible = true)
        else Result(true, false, "I asked Android to call ${contact.name}, but the call didn't start.", irreversible = true)
    }

    // ---- Things Jarvis can answer itself ----

    private fun ask(kind: QueryKind): Result = when (kind) {
        QueryKind.TIME -> Result(true, true, "Сейчас ${SimpleDateFormat("HH:mm", Locale.ROOT).format(Date())}.")
        QueryKind.DATE -> Result(true, true, "Сегодня ${SimpleDateFormat("EEEE, d MMMM", Locale.forLanguageTag("ru")).format(Date())}.")
        QueryKind.BATTERY -> {
            val bm = app.getSystemService(BatteryManager::class.java)
            val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            if (level !in 0..100) Result(true, false, "Не удалось определить заряд.")
            else Result(true, true, "Заряд $level %.${if (bm.isCharging) " Идёт зарядка." else ""}")
        }
    }

    private fun setMode(mode: AiMode): Result {
        settings.aiMode = mode
        val msg = when (mode) {
            AiMode.AUTO -> "Automatic mode. I'll pick the local or cloud model for each request."
            AiMode.ONLINE -> "Online mode. I'll prefer your cloud models."
            AiMode.OFFLINE -> "Offline mode. Only the local model will answer."
        }
        return Result(true, true, msg)
    }

    private fun runtimeControl(action: RuntimeAction): Result {
        val rt = EmbeddedRuntime.get(app)
        if (!rt.isSupported()) return Result(true, false, "This build doesn't include the on-device model runtime.")
        val s = rt.status
        return when (action) {
            RuntimeAction.DOWNLOAD -> when {
                rt.hasModel() -> Result(true, true, "The on-device model is already installed.")
                s.phase == EmbeddedRuntime.Phase.DOWNLOADING -> Result(true, true, "It's already downloading${if (s.percent >= 0) ", ${s.percent} percent done" else ""}.")
                else -> {
                    rt.startDownloadIfNeeded(allowMobileData = true) // the user asked for it explicitly
                    Result(true, true, "Starting the download of the on-device model, about 1 gigabyte. I'll tell you when it's ready.")
                }
            }
            RuntimeAction.STATUS -> Result(true, true, when (s.phase) {
                EmbeddedRuntime.Phase.RUNNING -> "The on-device model is running."
                EmbeddedRuntime.Phase.STARTING -> "The on-device model is starting."
                EmbeddedRuntime.Phase.DOWNLOADING -> "The on-device model is downloading${if (s.percent >= 0) ", ${s.percent} percent" else ""}."
                EmbeddedRuntime.Phase.NO_MODEL -> "The on-device model isn't downloaded yet. Say download the offline model."
                EmbeddedRuntime.Phase.FAILED -> "The on-device model has a problem. ${s.detail}"
                EmbeddedRuntime.Phase.STOPPED -> "The on-device model is installed and will start when needed."
                EmbeddedRuntime.Phase.NO_BINARY -> "This build doesn't include the on-device model runtime."
            })
        }
    }

    private fun setLanguage(lang: String): Result {
        settings.speechLanguage = lang
        return if (lang == "hi") {
            Result(true, true, "Okay. I'll listen for Hindi and Hinglish with Google speech recognition, and answer in English.")
        } else {
            Result(true, true, "Okay. English with offline recognition.")
        }
    }

    // ---- Memory ----

    /** Carries out a memory request. Only called for sentences the user spoke. */
    private fun reminder(reminder: MemoryIntent.Reminder, canAct: () -> Boolean, ask: (String) -> String?): Result {
        val title = reminder.title.trim()
        if (SensitiveFilter.isSensitive(title)) return Result(true, false, SensitiveFilter.REFUSAL)
        val (clock, whenText) = when (val time = reminder.time) {
            is FastCommand.SetTimer -> Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, time.seconds) to "через ${time.seconds / 60} мин."
            is FastCommand.SetAlarm -> Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, time.hour).putExtra(AlarmClock.EXTRA_MINUTES, time.minute) to
                "в %02d:%02d".format(Locale.ROOT, time.hour, time.minute)
            else -> return Result(true, false, "Скажите «Напомни в 18:30 купить хлеб» или «Напомни через десять минут сделать перерыв».")
        }
        if (title.length !in 1..120 || !canAct() || !SensitiveActions.isYes(ask("Передать напоминание «$title» $whenText в приложение часов?")) || !canAct())
            return Result(true, false, "Напоминание отменено.")
        clock.putExtra(AlarmClock.EXTRA_MESSAGE, title).putExtra(AlarmClock.EXTRA_SKIP_UI, false)
        return if (startIntent(clock)) Result(true, true, "Проверьте напоминание и подтвердите его в часах.")
        else Result(true, false, "Часы недоступны. Установите напоминание вручную.")
    }

    fun handleMemory(intent: MemoryIntent, canAct: () -> Boolean, ask: (String) -> String?): Result {
        if (!canAct()) return Result(true, false, "Действие остановлено.")
        val store = memory() ?: return Result(true, false, "My memory isn't available right now.")
        return when (intent) {
            is MemoryIntent.Reminder -> reminder(intent, canAct, ask)
            is MemoryIntent.Recall -> {
                val facts = store.search(intent.query, 3).filterNot { SensitiveFilter.isSensitive(it.text) }
                Result(true, true, facts.joinToString(". ") { it.text }.ifEmpty { "Подходящих записей нет." })
            }
            is MemoryIntent.TeachApp -> teach(store, intent)
            is MemoryIntent.TeachPhrase -> {
                if (SensitiveFilter.isSensitive(intent.phrase) || SensitiveFilter.isSensitive(intent.meaning)) Result(true, false, SensitiveFilter.REFUSAL)
                else {
                    store.addPhraseCorrection(intent.phrase, intent.meaning)
                    Result(true, true, "Got it. When I hear \"${intent.phrase}\", I'll understand \"${intent.meaning}\".")
                }
            }
            is MemoryIntent.Remember -> {
                if (SensitiveFilter.isSensitive(intent.text)) return Result(true, false, SensitiveFilter.REFUSAL)
                val id = store.addFact(intent.text, intent.style)
                if (id >= 0) Result(true, true, "Запомнил.") else Result(true, false, "Не удалось сохранить запись.")
            }
            is MemoryIntent.Forget -> {
                if (!canAct() || !SensitiveActions.isYes(ask("Удалить из памяти все записи по вашему запросу?")) || !canAct())
                    return Result(true, false, "Удаление отменено.")
                val n = store.forget(intent.what)
                Result(true, true, if (n > 0) "Удалено записей — $n." else "Таких записей нет.")
            }
            MemoryIntent.ListAll -> {
                val count = store.all().count { it.kind != MemoryStore.Kind.TASK }
                Result(true, true, "Сохранено записей — $count. Откройте раздел «Память» для просмотра.")
            }
        }
    }

    private fun teach(store: MemoryStore, t: MemoryIntent.TeachApp): Result {
        val apps = installedApps()
        val target = AppMatcher.match(t.target, apps)
        val entry = target.app
        if (entry == null) {
            return if (target.ambiguous.isNotEmpty()) {
                Result(true, false, "${t.target} matches ${target.ambiguous.joinToString(" and ") { it.label }}. Please say the full app name.")
            } else {
                Result(true, false, "I couldn't find an app called ${t.target}, so I didn't save that.")
            }
        }
        val already = AppMatcher.match(t.phrase, apps) { runCatching { store.appAlias(it) }.getOrNull() }.app
        if (already?.packageName == entry.packageName) {
            return Result(true, true, "I already understand \"${t.phrase}\" as ${entry.label}.")
        }
        store.addAlias(t.phrase, entry.packageName, entry.label)
        return Result(true, true, "Got it. When you say \"${t.phrase}\", I'll open ${entry.label}.")
    }

    /** Saves "[phrase] -> [entry]" after the user repeated a failed command with the right name. */
    fun learnAlias(phrase: String, entry: AppEntry) {
        if (!settings.automaticMemory || SensitiveFilter.isSensitive(phrase)) return
        runCatching { memory()?.addAlias(phrase, entry.packageName, entry.label) }
    }

    // ---- helpers ----

    private fun startIntent(intent: Intent): Boolean {
        a11y?.let { return it.launch(intent) }
        return try {
            app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    companion object {
        private const val TAG = "FastAction"
        private const val APP_CACHE_MS = 30_000L
        private const val FOREGROUND_WAIT_MS = 3_000L
    }
}
