package com.vplayer.app

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.util.AttributeSet
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.appcompat.app.AppCompatDelegate
import com.bumptech.glide.Glide
import com.bumptech.glide.request.RequestOptions

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Ui.applyNightMode(Ui.prefs(this))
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

    /** Accent colour + AMOLED overlay. setContentView se pehle call karein. */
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

/** 16:9 box – thumbnails ke liye */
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
