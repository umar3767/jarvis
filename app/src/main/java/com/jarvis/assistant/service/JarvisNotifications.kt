package com.jarvis.assistant.service

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.os.Build
import android.os.Process
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import com.jarvis.assistant.agent.SensitiveActions
import com.jarvis.assistant.isLite
import com.jarvis.assistant.router.AppEntry
import com.jarvis.assistant.router.FastActionExecutor.Result

/** Full only. Query on request. Never read extras, execute pending intents or retain messages. */
class JarvisNotifications : NotificationListenerService() {
    companion object {
        @Volatile var connected: JarvisNotifications? = null
            private set
    }

    override fun onListenerConnected() { if (!isLite) connected = this }
    override fun onListenerDisconnected() { if (connected === this) connected = null }
    override fun onDestroy() {
        if (connected === this) connected = null
        super.onDestroy()
    }

    private fun allowed(): Boolean = connected === this && !getSystemService(KeyguardManager::class.java).isDeviceLocked &&
        if (Build.VERSION.SDK_INT >= 27) {
            getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(ComponentName(this, javaClass))
        } else packageName in NotificationManagerCompat.getEnabledListenerPackages(this)

    fun query(source: AppEntry?, dismiss: Boolean, canAct: () -> Boolean, ask: ((String) -> String?)?): Result {
        val stopped = Result(true, false, "Действие остановлено. Проверьте доступ к уведомлениям.")
        fun current(): List<StatusBarNotification>? {
            if (!canAct() || !allowed()) return null
            return activeNotifications?.filter {
                it.user == Process.myUserHandle() && it.packageName != packageName &&
                    (source == null || it.packageName == source.packageName) &&
                    it.notification.visibility != Notification.VISIBILITY_SECRET &&
                    it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0
            }
        }
        val items = current() ?: return stopped
        if (!dismiss) return if (canAct() && allowed()) Result(true, true, "Доступных уведомлений — ${items.size}.") else stopped
        if (source == null) return Result(true, false, "Укажите одно приложение.")
        val targets = items.filter { it.isClearable }
        if (targets.isEmpty()) return Result(true, false, "Нет уведомлений, которые можно смахнуть.")
        val ids = targets.associate { it.key to it.postTime }
        val answer = ask?.invoke("Смахнуть уведомления приложения ${source.label} в количестве ${ids.size}?")
        if (!SensitiveActions.isYes(answer)) return Result(true, false, "Отменено.")
        val fresh = current()?.filter { it.isClearable } ?: return stopped
        if (ids != fresh.associate { it.key to it.postTime } || !canAct() || !allowed()) return stopped
        cancelNotifications(ids.keys.toTypedArray())
        repeat(8) {
            Thread.sleep(100)
            val remaining = current() ?: return stopped
            if (remaining.none { it.key in ids }) return Result(true, true, "Уведомления смахнуты.", irreversible = true)
        }
        return Result(true, false, "Не удалось проверить удаление уведомлений.", irreversible = true)
    }
}
