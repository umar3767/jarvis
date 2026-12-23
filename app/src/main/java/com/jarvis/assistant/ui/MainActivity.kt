package com.jarvis.assistant.ui

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.OnBackPressedCallback
import androidx.compose.runtime.mutableIntStateOf
import com.jarvis.assistant.R
import com.jarvis.assistant.Settings
import com.jarvis.assistant.databinding.ActivityMainBinding


class MainActivity : AppCompatActivity() {

    private lateinit var ui: ActivityMainBinding

    private val current = mutableIntStateOf(R.id.nav_home)
    private val back = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = goTo(R.id.nav_home)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val settings = Settings(this)
        if (!settings.onboarded) {
            startActivity(Intent(this, OnboardingActivity::class.java))
            finish()
            return
        }
        ui = ActivityMainBinding.inflate(layoutInflater)
        setContentView(ui.root)
        ui.root.padForSystemBars()
        current.intValue = validTab(savedInstanceState?.getInt(EXTRA_TAB) ?: intent.getIntExtra(EXTRA_TAB, R.id.nav_home))
        back.isEnabled = current.intValue != R.id.nav_home
        onBackPressedDispatcher.addCallback(this, back)
        ui.nav.setContent {
            val home = current.intValue == R.id.nav_home
            Masthead(home, {
                if (home) (supportFragmentManager.findFragmentById(R.id.pages) as? HomeFragment)?.openMenu()
                else onBackPressedDispatcher.onBackPressed()
            }, { goTo(R.id.nav_settings) })
        }
        if (savedInstanceState == null) {
            goTo(current.intValue)
            // Ask for anything Android lets an app request directly, every time it's missing.
            if (!settings.textOnly && !Setup.isDone(this, Setup.Item.MICROPHONE)) requestPermissions(Setup.PERMISSIONS, 1)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.hasExtra(EXTRA_TAB)) goTo(intent.getIntExtra(EXTRA_TAB, R.id.nav_home))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(EXTRA_TAB, current.intValue)
        super.onSaveInstanceState(outState)
    }

    private fun validTab(id: Int) = if (id == R.id.nav_settings || id == R.id.nav_models) id else R.id.nav_home

    fun goTo(requested: Int) {
        val tabId = validTab(requested)
        current.intValue = tabId
        back.isEnabled = tabId != R.id.nav_home
        val fragment = when (tabId) {
            R.id.nav_models -> ModelsFragment()
            R.id.nav_settings -> SettingsFragment()
            else -> HomeFragment()
        }
        supportFragmentManager.beginTransaction().replace(R.id.pages, fragment).commit()
    }

    companion object {
        const val EXTRA_TAB = "tab"
    }
}
