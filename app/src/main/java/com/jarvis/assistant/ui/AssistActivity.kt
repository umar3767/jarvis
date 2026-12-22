package com.jarvis.assistant.ui

import android.app.Activity
import android.app.KeyguardManager
import android.app.role.RoleManager
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import com.jarvis.assistant.service.JarvisService

/** SystemUI launches ACTION_ASSIST. Never accept a command, screenshot or assist context via extras. */
class AssistActivity : Activity() {
    private var handled = false

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true
        if (intent.action == Intent.ACTION_ASSIST && !getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
            val selected = if (Build.VERSION.SDK_INT >= 29)
                getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_ASSISTANT)
            else Settings.Secure.getString(contentResolver, "assistant")?.substringBefore('/') == packageName
            if (selected && (!com.jarvis.assistant.Settings(this).onboarded ||
                    !JarvisService.start(this, JarvisService.ACTION_LISTEN))) {
                startActivity(Intent(this, MainActivity::class.java))
            }
        }
        finish()
    }

    companion object {
        fun requestRole(activity: Activity) {
            val settings = Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)
            val request = if (Build.VERSION.SDK_INT >= 29) {
                val roles = activity.getSystemService(RoleManager::class.java)
                if (roles.isRoleAvailable(RoleManager.ROLE_ASSISTANT) && !roles.isRoleHeld(RoleManager.ROLE_ASSISTANT))
                    roles.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT) else settings
            } else settings
            if (runCatching { activity.startActivity(request) }.isFailure &&
                runCatching { activity.startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }.isFailure) {
                Toast.makeText(activity, "Выбор ассистента недоступен в этой системе.", Toast.LENGTH_LONG).show()
            }
        }
    }
}
