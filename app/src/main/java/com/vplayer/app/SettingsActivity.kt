package com.vplayer.app

import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.bumptech.glide.Glide
import com.google.android.material.appbar.MaterialToolbar

class SettingsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Ui.applyTheme(this)
        setContentView(R.layout.activity_settings)
        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.settings_container, SettingsFragment())
                .commit()
        }
    }
}

class SettingsFragment : PreferenceFragmentCompat(),
    SharedPreferences.OnSharedPreferenceChangeListener {

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.sharedPreferencesName = Ui.PREFS
        setPreferencesFromResource(R.xml.preferences, rootKey)

        val ctx = requireContext()
        val version = try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
        } catch (_: Exception) {
            ""
        }
        findPreference<Preference>("about")?.summary = "Version $version  ·  LibVLC engine (VLC)"

        findPreference<Preference>("clear_history")?.setOnPreferenceClickListener {
            Ui.clearHistory(ctx)
            Toast.makeText(ctx, R.string.history_cleared, Toast.LENGTH_SHORT).show()
            true
        }
        findPreference<Preference>("clear_cache")?.setOnPreferenceClickListener {
            val app = ctx.applicationContext
            Glide.get(app).clearMemory()
            Thread { Glide.get(app).clearDiskCache() }.start()
            Toast.makeText(ctx, R.string.cache_cleared, Toast.LENGTH_SHORT).show()
            true
        }
        findPreference<Preference>("source")?.setOnPreferenceClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/rahack21/VPlayer")))
            } catch (_: Exception) {
            }
            true
        }
    }

    override fun onResume() {
        super.onResume()
        preferenceManager.sharedPreferences?.registerOnSharedPreferenceChangeListener(this)
    }

    override fun onPause() {
        preferenceManager.sharedPreferences?.unregisterOnSharedPreferenceChangeListener(this)
        super.onPause()
    }

    override fun onSharedPreferenceChanged(prefs: SharedPreferences?, key: String?) {
        if (prefs == null) return
        when (key) {
            "theme" -> {
                prefs.edit().putLong("theme_stamp", System.currentTimeMillis()).apply()
                Ui.applyNightMode(prefs)
            }
            "accent", "amoled" -> {
                prefs.edit().putLong("theme_stamp", System.currentTimeMillis()).apply()
                if (key == "accent") context?.let { Ui.applyLauncherIcon(it.applicationContext) }
                activity?.recreate()
            }
            "icon_match" -> context?.let { Ui.applyLauncherIcon(it.applicationContext) }
        }
    }
}
