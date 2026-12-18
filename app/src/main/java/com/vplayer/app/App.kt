package com.vplayer.app

import android.app.Activity
import android.app.Application
import android.app.UiModeManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.SharedPreferences
import android.content.res.Configuration
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.appcompat.app.AppCompatDelegate
import com.bumptech.glide.Glide
import com.bumptech.glide.request.RequestOptions
import com.google.android.material.card.MaterialCardView

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        val p = Ui.prefs(this)
        if (Ui.isTv(this) && !p.getBoolean("tv_defaults_set", false)) {
            // Better defaults for a TV: big grid, no picture-in-picture on Home
            val e = p.edit().putBoolean("tv_defaults_set", true)
            if (!p.contains("library_layout")) e.putString("library_layout", "grid")
            if (!p.contains("auto_pip")) e.putBoolean("auto_pip", false)
            e.apply()
        }
        if (!p.contains("hw_mode") && p.contains("hw")) {
            p.edit().putString("hw_mode", if (p.getBoolean("hw", true)) "auto" else "off").apply()
        }
        Ui.applyNightMode(p)
        // Bring the home-screen icon in line with the saved accent (e.g. after an update)
        if (p.getString("icon_applied", "orange") != Ui.wantedIcon(p)) Ui.applyLauncherIcon(this)
    }
}

object Ui {
    const val PREFS = "vplayer"

    fun prefs(c: Context): SharedPreferences = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun applyNightMode(p: SharedPreferences) {
        val mode = when (p.getString("theme", "dark")) {
            "light" -> AppCompatDelegate.MODE_NIGHT_NO
            "system" -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            else -> AppCompatDelegate.MODE_NIGHT_YES
        }
        AppCompatDelegate.setDefaultNightMode(mode)
    }

    /** Accent colour + AMOLED overlay. Call before setContentView. */
    fun applyTheme(a: Activity) {
        val p = prefs(a)
        val accent = when (p.getString("accent", "orange")) {
            "blue" -> R.style.Accent_Blue
            "green" -> R.style.Accent_Green
            "pink" -> R.style.Accent_Pink
            "purple" -> R.style.Accent_Purple
            "red" -> R.style.Accent_Red
            "teal" -> R.style.Accent_Teal
            else -> R.style.Accent_Orange
        }
        a.theme.applyStyle(accent, true)
        val night = (a.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        if (night && p.getBoolean("amoled", false)) a.theme.applyStyle(R.style.Amoled, true)
    }

    private var tvCache: Boolean? = null

    /** Android TV / Google TV / Fire TV */
    fun isTv(c: Context): Boolean {
        tvCache?.let { return it }
        val um = c.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        val tv = um?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
                c.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
                !c.packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
        tvCache = tv
        return tv
    }

    fun colorPrimary(c: Context): Int {
        val tv = TypedValue()
        c.theme.resolveAttribute(androidx.appcompat.R.attr.colorPrimary, tv, true)
        return tv.data
    }

    /** Remote / keyboard focus: accent border + slight zoom so you can see what is selected. */
    fun focusEffect(v: View, scale: Float = 1.06f) {
        val density = v.resources.displayMetrics.density
        v.isFocusable = true
        v.setOnFocusChangeListener { view, has ->
            if (view is MaterialCardView) {
                view.strokeColor = colorPrimary(view.context)
                view.strokeWidth = if (has) (3 * density).toInt() else 0
            }
            view.animate().scaleX(if (has) scale else 1f).scaleY(if (has) scale else 1f)
                .translationZ(if (has) 8 * density else 0f).setDuration(150).start()
        }
    }

    private val iconColours = listOf("orange", "blue", "green", "pink", "purple", "red", "teal")

    /**
     * Switches the home-screen icon to the accent colour by enabling that colour's
     * launcher alias and disabling the rest. The launcher may take a few seconds to refresh.
     */
    fun applyLauncherIcon(c: Context) {
        val p = prefs(c)
        val target = wantedIcon(p)
        val pm = c.packageManager
        fun comp(name: String) = ComponentName(c.packageName, "com.vplayer.app.Launcher" +
                name.replaceFirstChar { it.uppercase() })
        try {
            // Turn the new one on first so there is never a moment with no app icon
            pm.setComponentEnabledSetting(comp(target),
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
            for (n in iconColours) {
                if (n == target) continue
                pm.setComponentEnabledSetting(comp(n),
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
            }
            p.edit().putString("icon_applied", target).apply()
        } catch (_: Exception) {
        }
    }

    fun wantedIcon(p: SharedPreferences): String {
        val wanted = if (p.getBoolean("icon_match", true)) p.getString("accent", "orange") ?: "orange" else "orange"
        return if (wanted in iconColours) wanted else "orange"
    }

    fun themeStamp(c: Context): Long = prefs(c).getLong("theme_stamp", 0)

    fun clearHistory(c: Context) {
        val p = prefs(c)
        val e = p.edit()
        p.all.keys.filter { it.startsWith("pos_") || it.startsWith("time_") || it.startsWith("title_") }
            .forEach { e.remove(it) }
        e.remove("last_uri").remove("last_title").apply()
    }

    fun quality(w: Int, h: Int): String {
        val s = minOf(w, h)
        return when {
            s >= 2000 -> "4K"
            s >= 1400 -> "1440p"
            s >= 1000 -> "1080p"
            s >= 700 -> "720p"
            else -> ""
        }
    }

    fun loadThumb(iv: ImageView, model: Any?, show: Boolean) {
        if (!show || model == null) {
            Glide.with(iv).clear(iv)
            iv.setImageDrawable(null)
            return
        }
        Glide.with(iv)
            .load(model)
            .apply(RequestOptions.frameOf(2_000_000L).centerCrop())
            .placeholder(R.drawable.thumb_placeholder)
            .into(iv)
    }
}

/** 16:9 box for thumbnails */
class AspectFrame @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = w * 9 / 16
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)
        )
    }
}
