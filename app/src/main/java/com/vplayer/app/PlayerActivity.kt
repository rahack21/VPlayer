package com.vplayer.app

import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.format.DateFormat
import android.util.Rational
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.ScaleGestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.File
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class PlayerActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_URIS = "uris"
        private const val EXTRA_TITLES = "titles"
        private const val EXTRA_INDEX = "index"

        fun start(ctx: Context, uris: ArrayList<String>, titles: ArrayList<String>, index: Int) {
            val i = Intent(ctx, PlayerActivity::class.java)
                .putStringArrayListExtra(EXTRA_URIS, uris)
                .putStringArrayListExtra(EXTRA_TITLES, titles)
                .putExtra(EXTRA_INDEX, index)
            ctx.startActivity(i)
        }
    }

    // ---------- engine ----------
    private lateinit var player: Engine            // the engine playing right now
    private var vlcEngine: VlcEngine? = null
    private var exoEngine: ExoEngine? = null
    private var sysEngine: SystemEngine? = null
    private val engineOverride = HashMap<Int, String>()   // per-video engine after a fallback / manual switch
    private var lastTime = 0L
    private lateinit var prefs: SharedPreferences
    private lateinit var audio: AudioManager
    private val handler = Handler(Looper.getMainLooper())

    // ---------- playlist ----------
    private var uris = ArrayList<String>()
    private var titles = ArrayList<String>()
    private var index = 0
    private var started = false

    // ---------- state ----------
    private var length = 0L
    private var dragging = false
    private var locked = false
    private var loop = false
    private var hwDecode = true          // false only when the mode is "off"
    private var hwMode = "auto"          // auto | full | decode | off
    private var subLayer = true          // separate subtitle surface on top of the video
    private var forceResume = false
    private val levelOverride = HashMap<Int, Int>()   // per-video decoder level after an automatic fallback
    private var useTextureView = false
    private var voutCount = 0
    private var swFallbackTried = false
    private val checkVideoRunnable = Runnable { checkVideoOutput() }
    private var speed = 1f
    private var scaleIdx = 0
    private var sleepRunnable: Runnable? = null
    private var ended = false
    private var muted = false
    private var showRemaining = false

    // ---------- settings ----------
    private var seekStep = 10_000L
    private var resumeEnabled = true
    private var autoNext = true
    private var gBright = true
    private var gVolume = true
    private var gSeek = true
    private var gDoubleTap = true
    private var gZoom = true
    private var isTv = false
    private var keySeeking = false
    private var keySeekTarget = 0L
    private val keySeekRunnable = Runnable {
        keySeeking = false
        seekTo(keySeekTarget)
        hideInfoLater()
    }
    private var volumeBoost = false
    private var rememberBright = false

    private val speeds = floatArrayOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f, 4f)
    private val scaleNames = arrayOf("Best fit", "Fit screen (crop)", "Stretch", "16:9", "4:3", "Original size")

    // ---------- views ----------
    private lateinit var videoLayout: VLCVideoLayout
    private lateinit var exoContainer: FrameLayout
    private lateinit var sysContainer: FrameLayout
    private lateinit var gestureView: View
    private lateinit var controls: View
    private lateinit var loading: ProgressBar
    private lateinit var txtInfo: TextView
    private lateinit var txtTitle: TextView
    private lateinit var txtPos: TextView
    private lateinit var txtDur: TextView
    private lateinit var seek: SeekBar
    private lateinit var clipPanel: View
    private lateinit var clipLabel: TextView
    private lateinit var clipRange: View

    // ---------- clip maker ----------
    private var clipMode = false
    private var clipStart = 0L
    private var clipEnd = 0L
    private var exporter: ClipExporter? = null
    private val clipPreviewRunnable: Runnable = object : Runnable {
        override fun run() {
            if (!clipMode) return
            if (player.time >= clipEnd) {
                player.pause()
                updatePlayIcon(false)
            } else handler.postDelayed(this, 150)
        }
    }
    private val storagePerm =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
            if (ok) exportClip() else toast(getString(R.string.clip_need_storage))
        }
    private lateinit var btnPlay: ImageButton
    private lateinit var btnPrev: ImageButton
    private lateinit var btnNext: ImageButton
    private lateinit var btnLoop: ImageButton
    private lateinit var btnUnlock: ImageButton
    private lateinit var btnSpeed: TextView
    private lateinit var btnZoom: TextView
    private lateinit var topBar: View
    private lateinit var bottomBar: View
    private lateinit var btnMute: ImageButton
    private lateinit var txtMeta: TextView
    private lateinit var levelBox: LinearLayout
    private lateinit var levelIcon: ImageView
    private lateinit var levelBar: ProgressBar
    private lateinit var levelText: TextView
    private lateinit var dtLeft: TextView
    private lateinit var dtRight: TextView

    private val hideControlsRunnable = Runnable { hideControls() }
    private val hideInfoRunnable = Runnable { txtInfo.visibility = View.GONE }
    private val hideUnlockRunnable = Runnable { btnUnlock.visibility = View.GONE }
    private val hideLevelRunnable = Runnable { levelBox.visibility = View.GONE }

    private val pickSubtitle =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) loadSubtitle(uri)
        }

    // =====================================================================
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Ui.applyTheme(this)
        setContentView(R.layout.activity_player)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 28) {
            val lp = window.attributes
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = lp
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        hideSystemUi()

        prefs = Ui.prefs(this)
        isTv = Ui.isTv(this)
        audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        // SurfaceView is the reliable choice on TV boxes (TextureView + hardware decoding
        // gives a black picture on many of them). TextureView is needed for pinch-zoom.
        useTextureView = when (prefs.getString("video_output", "auto")) {
            "texture" -> true
            "surface" -> false
            else -> !isTv
        }
        loadSettings()
        val defSpeed = prefs.getString("default_speed", "1.0")?.toFloatOrNull() ?: 1f
        speed = if (prefs.getBoolean("remember_speed", false)) prefs.getFloat("speed", defSpeed) else defSpeed
        requestedOrientation = when (prefs.getString("orientation", "landscape")) {
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            "auto" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR
            else -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        if (rememberBright) {
            val b = prefs.getFloat("bright", -1f)
            if (b > 0f) setBrightness(b)
        }

        if (savedInstanceState != null) forceResume = true
        bindViews()
        setupGestures()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // On TV the first Back closes the on-screen controls, the next one exits
                if (isTv && !locked && controls.visibility == View.VISIBLE) hideControls()
                else finish()
            }
        })
        readIntent(intent)
        savedInstanceState?.let { if (uris.isNotEmpty()) index = it.getInt("index", index).coerceIn(0, uris.size - 1) }
    }

    private fun loadSettings() {
        hwMode = prefs.getString("hw_mode", "auto") ?: "auto"
        hwDecode = hwMode != "off"
        subLayer = prefs.getBoolean("sub_layer", true)
        seekStep = (prefs.getString("seek_step", "10")?.toLongOrNull() ?: 10L) * 1000
        resumeEnabled = prefs.getBoolean("resume", true)
        autoNext = prefs.getBoolean("auto_next", true)
        gBright = prefs.getBoolean("g_brightness", true)
        gVolume = prefs.getBoolean("g_volume", true)
        gSeek = prefs.getBoolean("g_seek", true)
        gDoubleTap = prefs.getBoolean("g_doubletap", true)
        gZoom = prefs.getBoolean("g_zoom", true) && useTextureView
        volumeBoost = prefs.getBoolean("volume_boost", false)
        rememberBright = prefs.getBoolean("remember_brightness", false)
        if (::seek.isInitialized) seek.keyProgressIncrement = seekStep.toInt()
        showRemaining = prefs.getBoolean("show_remaining", false)
    }

    /** Subtitle style settings are LibVLC options. Falls back to defaults if an option is rejected. */
    private fun createLibVlc(): LibVLC {
        val base = arrayListOf("--audio-time-stretch", "--http-reconnect", "-v")
        val opts = ArrayList(base)
        opts.add("--freetype-rel-fontsize=" + (prefs.getString("sub_size", "16") ?: "16"))
        opts.add("--freetype-color=" + (prefs.getString("sub_color", "16777215") ?: "16777215"))
        if (prefs.getBoolean("sub_bold", false)) opts.add("--freetype-bold")
        if (prefs.getBoolean("sub_bg", false)) {
            opts.add("--freetype-background-opacity=160")
            opts.add("--freetype-background-color=0")
        }
        val enc = prefs.getString("sub_encoding", "") ?: ""
        if (enc.isNotEmpty()) opts.add("--subsdec-encoding=$enc")
        return try {
            LibVLC(this, opts)
        } catch (e: Throwable) {
            LibVLC(this, base)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        savePosition()
        readIntent(intent)
        if (uris.isNotEmpty()) playCurrent(savedPosition(uris[index]))
    }

    override fun onStart() {
        super.onStart()
        loadSettings()
        if (::player.isInitialized) player.attach()
        if (uris.isEmpty()) {
            finish()
            return
        }
        if (!started) {
            started = true
            playCurrent(savedPosition(uris[index]))
        } else {
            showControls()
        }
    }

    override fun onStop() {
        super.onStop()
        if (::player.isInitialized) {
            if (player.isPlaying) player.pause()
            savePosition()
            player.detach()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        vlcEngine?.let { it.listener = null; it.release() }
        exoEngine?.let { it.listener = null; it.release() }
        sysEngine?.let { it.listener = null; it.release() }
        exporter?.cancel()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUi()
    }

    // =====================================================================
    private fun bindViews() {
        videoLayout = findViewById(R.id.video_layout)
        exoContainer = findViewById(R.id.exo_container)
        sysContainer = findViewById(R.id.sys_container)
        gestureView = findViewById(R.id.gesture_view)
        controls = findViewById(R.id.controls)
        loading = findViewById(R.id.loading)
        txtInfo = findViewById(R.id.txt_info)
        txtTitle = findViewById(R.id.txt_title)
        txtPos = findViewById(R.id.txt_pos)
        txtDur = findViewById(R.id.txt_dur)
        seek = findViewById(R.id.seek)
        clipPanel = findViewById(R.id.clip_panel)
        clipLabel = findViewById(R.id.clip_label)
        clipRange = findViewById(R.id.clip_range)
        seek.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> if (clipMode) updateClipRange() }
        btnPlay = findViewById(R.id.btn_play)
        btnPrev = findViewById(R.id.btn_prev)
        btnNext = findViewById(R.id.btn_next)
        btnLoop = findViewById(R.id.btn_loop)
        btnUnlock = findViewById(R.id.btn_unlock)
        btnSpeed = findViewById(R.id.btn_speed)
        btnMute = findViewById(R.id.btn_mute)
        txtMeta = findViewById(R.id.txt_meta)
        levelBox = findViewById(R.id.level_box)
        levelIcon = findViewById(R.id.level_icon)
        levelBar = findViewById(R.id.level_bar)
        levelText = findViewById(R.id.level_text)
        dtLeft = findViewById(R.id.dt_left)
        dtRight = findViewById(R.id.dt_right)

        btnZoom = findViewById(R.id.btn_zoom)
        topBar = findViewById(R.id.top_bar)
        bottomBar = findViewById(R.id.bottom_bar)
        btnZoom.setOnClickListener { resetZoom(true) }

        // The dark gradients run edge to edge (under the notch too);
        // only the buttons/text inside them are moved away from the notch and system bars.
        val tp = intArrayOf(topBar.paddingLeft, topBar.paddingTop, topBar.paddingRight, topBar.paddingBottom)
        val bp = intArrayOf(bottomBar.paddingLeft, bottomBar.paddingTop, bottomBar.paddingRight, bottomBar.paddingBottom)
        val unlockMargin = (btnUnlock.layoutParams as FrameLayout.LayoutParams).marginStart
        ViewCompat.setOnApplyWindowInsetsListener(controls) { _, insets ->
            val c = insets.getInsets(WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.systemBars())
            // TVs can cut off the screen edges (overscan): keep controls inside the safe area
            val sx = if (isTv) (32 * resources.displayMetrics.density).toInt() else 0
            val sy = if (isTv) (18 * resources.displayMetrics.density).toInt() else 0
            topBar.setPadding(tp[0] + c.left + sx, tp[1] + c.top + sy, tp[2] + c.right + sx, tp[3])
            bottomBar.setPadding(bp[0] + c.left + sx, bp[1], bp[2] + c.right + sx, bp[3] + c.bottom + sy)
            val lp = btnUnlock.layoutParams as FrameLayout.LayoutParams
            lp.marginStart = unlockMargin + c.left
            btnUnlock.layoutParams = lp
            insets
        }

        click(R.id.btn_back) { finish() }
        click(R.id.btn_play) { togglePlay() }
        click(R.id.btn_rew) { seekBy(-seekStep) }
        click(R.id.btn_fwd) { seekBy(seekStep) }
        click(R.id.btn_mute) { toggleMute() }
        click(R.id.btn_clip) { if (clipMode) exitClipMode() else enterClipMode() }
        click(R.id.clip_start) { setClipStart() }
        click(R.id.clip_end) { setClipEnd() }
        click(R.id.clip_preview) { previewClip() }
        click(R.id.clip_save) { saveClip() }
        click(R.id.clip_cancel) { exitClipMode() }
        click(R.id.txt_dur) {
            showRemaining = !showRemaining
            prefs.edit().putBoolean("show_remaining", showRemaining).apply()
            updateTimes(player.time)
        }
        click(R.id.btn_prev) { prev() }
        click(R.id.btn_next) { next() }
        click(R.id.btn_audio) { chooseAudioTrack() }
        click(R.id.btn_sub) { chooseSubtitle() }
        click(R.id.btn_more) { showMoreMenu() }
        click(R.id.btn_lock) { lock() }
        click(R.id.btn_aspect) { cycleAspect() }
        click(R.id.btn_rotate) { rotate() }
        click(R.id.btn_speed) { chooseSpeed() }
        click(R.id.btn_loop) { toggleLoop() }
        click(R.id.btn_pip) { enterPip() }
        btnUnlock.setOnClickListener { unlock() }

        btnSpeed.text = speedLabel(speed)
        seek.keyProgressIncrement = 10_000

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    txtPos.text = Fmt.time(progress.toLong())
                    info(Fmt.time(progress.toLong()) + " / " + Fmt.time(length))
                    if (!dragging) {
                        // Changed with the remote's left/right keys
                        keySeeking = true
                        keySeekTarget = progress.toLong()
                        handler.removeCallbacks(keySeekRunnable)
                        handler.postDelayed(keySeekRunnable, 400)
                    }
                }
            }

            override fun onStartTrackingTouch(s: SeekBar?) {
                dragging = true
                handler.removeCallbacks(hideControlsRunnable)
            }

            override fun onStopTrackingTouch(s: SeekBar?) {
                dragging = false
                seekTo((s?.progress ?: 0).toLong())
                scheduleHide()
                hideInfoLater()
            }
        })
    }

    private fun click(id: Int, action: () -> Unit) {
        findViewById<View>(id).setOnClickListener {
            action()
            scheduleHide()
        }
    }

    private fun readIntent(i: Intent) {
        val list = i.getStringArrayListExtra(EXTRA_URIS)
        if (!list.isNullOrEmpty()) {
            uris = list
            val t = i.getStringArrayListExtra(EXTRA_TITLES)
            titles = if (t != null && t.size == list.size) t else ArrayList(list.map { nameOf(it) })
            index = i.getIntExtra(EXTRA_INDEX, 0).coerceIn(0, list.size - 1)
        } else {
            val d = i.data
            if (d != null) {
                uris = arrayListOf(d.toString())
                titles = arrayListOf(nameOf(d.toString()))
                index = 0
            }
        }
    }

    private fun nameOf(src: String): String {
        if (src.startsWith("/")) return File(src).name
        val uri = Uri.parse(src)
        if (uri.scheme == "content") {
            try {
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val n = c.getString(0)
                        if (!n.isNullOrEmpty()) return n
                    }
                }
            } catch (_: Exception) {
            }
        }
        return uri.lastPathSegment ?: src
    }

    // =====================================================================
    // Playback
    // ---------- engine choice ----------
    private val exoFormats = setOf(
        "mp4", "m4v", "mov", "3gp", "3g2", "webm", "mkv", "ts", "m2ts", "mts",
        "flv", "ogv", "mpg", "mpeg", "m3u8", "mpd"
    )

    /** Auto: on TV, Android's own engine (ExoPlayer) for common formats – smooth like the TV gallery; VLC for the rest. */
    private fun chooseEngine(src: String): String {
        engineOverride[index]?.let { return it }
        return when (prefs.getString("player_engine", "auto")) {
            "vlc" -> "vlc"
            "exo" -> "exo"
            "system" -> "system"
            else -> {
                val name = if (src.startsWith("content://")) titles.getOrNull(index) ?: "" else src
                val ext = name.substringBefore('?').substringAfterLast('.', "").lowercase(Locale.US)
                val stream = src.startsWith("http://") || src.startsWith("https://")
                if (isTv && (ext in exoFormats || (stream && ext !in setOf("wmv", "asf", "rm", "rmvb", "avi")))) "exo" else "vlc"
            }
        }
    }

    private fun useEngine(kind: String) {
        val want: Engine = if (kind == "exo") {
            exoEngine ?: ExoEngine(this, exoContainer, useTextureView, prefs,
                isTv && !useTextureView && prefs.getBoolean("tunneling", true)).also { exoEngine = it }
        } else if (kind == "system") {
            sysEngine ?: SystemEngine(this, sysContainer).also { sysEngine = it }
        } else {
            vlcEngine ?: VlcEngine(createLibVlc(), videoLayout, subLayer, useTextureView, contentResolver)
                .also { vlcEngine = it }
        }
        if (::player.isInitialized && player === want) return
        if (::player.isInitialized) {
            player.listener = null
            player.stop()
            player.detach()
            player.view.visibility = View.GONE
        }
        // only the active engine's picture is shown
        for (v in listOf<View>(videoLayout, exoContainer, sysContainer)) if (v !== want.view) v.visibility = View.GONE
        resetZoom(false)
        player = want
        player.listener = engineListener
        player.view.visibility = View.VISIBLE
        player.attach()
        scaleIdx = 0
    }

    /** Switch this video to the other engine at the same position (automatic fallback or manual). */
    private fun switchEngineForCurrent(kind: String, notify: Boolean) {
        val pos = if (::player.isInitialized) player.time.coerceAtLeast(lastTime) else lastTime
        engineOverride[index] = kind
        if (notify) toast(getString(if (kind == "vlc") R.string.switch_to_vlc else R.string.switch_to_exo))
        forceResume = true
        playCurrent(pos)
    }

    private fun playCurrent(startMs: Long) {
        if (uris.isEmpty()) return
        ended = false
        val src = uris[index]
        txtTitle.text = titles.getOrNull(index) ?: ""
        length = 0
        lastTime = 0
        seek.progress = 0
        seek.max = 0
        txtPos.text = Fmt.time(0)
        txtDur.text = "--:--"
        loading.visibility = View.VISIBLE

        useEngine(chooseEngine(src))
        val level = levelOverride[index] ?: baseLevel()
        voutCount = 0
        swFallbackTried = player is VlcEngine && level >= 2
        handler.removeCallbacks(checkVideoRunnable)
        val doResume = startMs > 2000 && (resumeEnabled || forceResume)

        if (!player.load(src, if (doResume) startMs else 0L, level)) {
            loading.visibility = View.GONE
            toast(getString(R.string.cant_open))
            return
        }
        player.setVideoScale(player.scaleModes[scaleIdx % player.scaleModes.size])
        player.setRate(speed)
        if (muted) player.setVolume(0)

        prefs.edit()
            .putString("last_uri", src)
            .putString("last_title", txtTitle.text.toString())
            .apply()

        btnPrev.alpha = if (index > 0) 1f else 0.35f
        btnNext.alpha = if (index < uris.size - 1) 1f else 0.35f
        updatePlayIcon(true)
        showControls()
        updateMeta()
        if (isTv) btnPlay.requestFocus()
        if (doResume && !forceResume) info("Resume: " + Fmt.time(startMs))
        forceResume = false
        hideInfoLater(1500)
    }

    private val engineListener = object : EngineListener {
        override fun onPlaying() {
            loading.visibility = View.GONE
            updatePlayIcon(true)
            player.setRate(speed)
            scheduleHide()
            if (!swFallbackTried) {
                handler.removeCallbacks(checkVideoRunnable)
                handler.postDelayed(checkVideoRunnable, 3000)
            }
        }

        override fun onPaused() {
            updatePlayIcon(false)
            handler.removeCallbacks(hideControlsRunnable)
        }

        override fun onBuffering(buffering: Boolean) {
            loading.visibility = if (buffering) View.VISIBLE else View.GONE
        }

        override fun onLength(ms: Long) {
            length = ms
            seek.max = length.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            updateTimes(player.time)
        }

        override fun onTime(ms: Long) {
            lastTime = ms
            if (!dragging && !keySeeking) {
                seek.progress = ms.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                updateTimes(ms)
            }
        }

        override fun onVout(count: Int) {
            voutCount = count
            if (count > 0) handler.postDelayed({ matchRefreshRate(); updateMeta() }, 400)
        }

        override fun onEnded() {
            handler.post { this@PlayerActivity.onEnded() }
        }

        override fun onError() {
            handler.post {
                loading.visibility = View.GONE
                if (player !is VlcEngine) {
                    // This engine can't play it – let VLC try at the same spot
                    switchEngineForCurrent("vlc", true)
                } else {
                    toast(getString(R.string.cant_play))
                    if (index < uris.size - 1) next()
                }
            }
        }

        override fun onUnsupported() {
            handler.post { if (player !is VlcEngine) switchEngineForCurrent("vlc", true) }
        }
    }

    private fun onEnded() {
        clearPosition(uris[index])
        when {
            loop -> playCurrent(0)
            autoNext && index < uris.size - 1 -> {
                index++
                playCurrent(savedPosition(uris[index]))
            }
            autoNext -> finish()
            else -> {
                ended = true
                updatePlayIcon(false)
                locked = false
                showControls()
            }
        }
    }

    private fun togglePlay() {
        if (ended) {
            playCurrent(0)
            return
        }
        if (player.isPlaying) {
            player.pause()
            updatePlayIcon(false)
        } else {
            player.play()
            updatePlayIcon(true)
        }
    }

    private fun updatePlayIcon(playing: Boolean) {
        btnPlay.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
    }

    // Rapid skips (several taps / key presses) are added up and sent as ONE seek,
    // instead of starting a new seek on every press – that is what made the picture freeze.
    private var pendingSeek = -1L
    private var burstStart = 0L
    private val applySeekRunnable = Runnable {
        if (pendingSeek >= 0) {
            player.setTime(pendingSeek)
            pendingSeek = -1
        }
        keySeeking = false
        hideInfoLater()
    }

    private fun seekBy(delta: Long) {
        if (pendingSeek < 0) burstStart = player.time
        var t = ((if (pendingSeek >= 0) pendingSeek else burstStart) + delta).coerceAtLeast(0)
        if (length > 0) t = t.coerceAtMost(length - 500)
        pendingSeek = t
        keySeeking = true          // ignore the old position the engine still reports
        seek.progress = t.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        updateTimes(t)
        val d = t - burstStart
        info((if (d >= 0) "+" else "−") + Fmt.time(abs(d)) + "   " + Fmt.time(t))
        handler.removeCallbacks(applySeekRunnable)
        handler.postDelayed(applySeekRunnable, 280)
    }

    private fun seekTo(ms: Long) {
        var t = ms.coerceAtLeast(0)
        if (length > 0) t = t.coerceAtMost(length - 500)
        player.setTime(t)
        seek.progress = t.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        updateTimes(t)
    }

    private fun next() {
        if (index >= uris.size - 1) return
        savePosition()
        index++
        playCurrent(savedPosition(uris[index]))
    }

    private fun prev() {
        if (ended) ended = false
        if (player.time > 5000 || index == 0) {
            seekTo(0)
            return
        }
        savePosition()
        index--
        playCurrent(savedPosition(uris[index]))
    }

    // ---------- resume position ----------
    private fun savePosition() {
        if (uris.isEmpty() || length <= 0) return
        val key = uris[index]
        val t = player.time
        val ed = prefs.edit().putLong("len_$key", length)
            .putLong("time_$key", System.currentTimeMillis())
            .putString("title_$key", titles.getOrNull(index) ?: "")
        if (t > 3000 && t < length - 5000) ed.putLong("pos_$key", t) else ed.remove("pos_$key")
        ed.apply()
    }

    private fun savedPosition(key: String): Long = prefs.getLong("pos_$key", 0)

    private fun clearPosition(key: String) {
        prefs.edit().remove("pos_$key").apply()
    }

    // =====================================================================
    // Controls visibility / lock
    private fun showControls() {
        if (locked || isInPip()) return
        controls.visibility = View.VISIBLE
        updateMeta()
        scheduleHide()
    }

    private fun updateTimes(t: Long) {
        txtPos.text = Fmt.time(t)
        txtDur.text = if (length <= 0) "--:--"
        else if (showRemaining) "−" + Fmt.time(length - t) else Fmt.time(length)
    }

    private fun updateMeta() {
        val parts = ArrayList<String>()
        if (uris.size > 1) parts.add("${index + 1} / ${uris.size}")
        val ext = Fmt.ext(titles.getOrNull(index) ?: "")
        if (ext.isNotEmpty() && ext.length <= 5) parts.add(ext)
        parts.add(DateFormat.getTimeFormat(this).format(Date()))
        try {
            val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val b = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            if (b in 0..100) parts.add("Battery $b%")
        } catch (_: Exception) {
        }
        if (::player.isInitialized) {
            parts.add(player.kind)
            player.videoInfo()?.let { parts.add(it) }
        }
        if (sleepRunnable != null) parts.add("Sleep timer ON")
        txtMeta.text = parts.joinToString("  ·  ")
    }

    private fun showLevel(icon: Int, percent: Int, max: Int) {
        txtInfo.visibility = View.GONE
        levelIcon.setImageResource(icon)
        levelBar.max = max
        levelBar.progress = percent.coerceIn(0, max)
        levelText.text = "$percent%"
        levelBox.visibility = View.VISIBLE
        handler.removeCallbacks(hideLevelRunnable)
    }

    private fun flashDoubleTap(left: Boolean) {
        val v = if (left) dtLeft else dtRight
        v.text = (if (left) "−" else "+") + (seekStep / 1000) + "s"
        v.animate().cancel()
        v.alpha = 1f
        v.animate().alpha(0f).setStartDelay(450).setDuration(250).start()
    }

    private fun toggleMute() {
        muted = !muted
        player.setVolume(if (muted) 0 else 100)
        btnMute.setImageResource(if (muted) R.drawable.ic_volume_off else R.drawable.ic_volume)
        info(if (muted) "Mute" else "Unmute")
        hideInfoLater()
    }

    private fun hideControls() {
        controls.visibility = View.GONE
        hideSystemUi()
    }

    private fun toggleControls() {
        if (controls.visibility == View.VISIBLE) hideControls() else showControls()
    }

    private fun scheduleHide() {
        handler.removeCallbacks(hideControlsRunnable)
        if (clipMode) return   // keep the clip tools on screen while choosing the scene
        if (player.isPlaying && !dragging) handler.postDelayed(hideControlsRunnable, if (isTv) 5000L else 3500L)
    }

    private fun lock() {
        locked = true
        hideControls()
        info(getString(R.string.locked))
        hideInfoLater()
        flashUnlock()
    }

    private fun unlock() {
        locked = false
        btnUnlock.visibility = View.GONE
        showControls()
    }

    private fun flashUnlock() {
        btnUnlock.visibility = View.VISIBLE
        handler.removeCallbacks(hideUnlockRunnable)
        handler.postDelayed(hideUnlockRunnable, 2500)
    }

    private fun hideSystemUi() {
        val c = WindowInsetsControllerCompat(window, window.decorView)
        c.hide(WindowInsetsCompat.Type.systemBars())
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun info(text: String) {
        txtInfo.text = text
        txtInfo.visibility = View.VISIBLE
        handler.removeCallbacks(hideInfoRunnable)
    }

    private fun hideInfoLater(delay: Long = 800) {
        handler.removeCallbacks(hideInfoRunnable)
        handler.postDelayed(hideInfoRunnable, delay)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    // =====================================================================
    // Gestures: tap, double-tap seek, swipe brightness / volume / seek
    private enum class Mode { NONE, SEEK, BRIGHT, VOLUME }

    private var mode = Mode.NONE
    private var gStartTime = 0L
    private var gSeekTarget = -1L
    private var gStartBright = 0.5f
    private var gStartLevel = 0f

    // ---------- zoom ----------
    private var zoom = 1f
    private var pinching = false
    private var pinchedThisTouch = false
    private val maxZoom = 5f

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (locked) flashUnlock() else toggleControls()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (locked) return true
                val w = gestureView.width
                when {
                    gDoubleTap && e.x < w / 3f -> { seekBy(-seekStep); flashDoubleTap(true) }
                    gDoubleTap && e.x > w * 2 / 3f -> { seekBy(seekStep); flashDoubleTap(false) }
                    else -> togglePlay()
                }
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                if (locked || e1 == null) return false
                if (pinching || pinchedThisTouch || e2.pointerCount > 1) return true
                if (zoom > 1.01f && mode == Mode.NONE) {
                    // Zoomed in: one-finger drag moves the video
                    panBy(-distanceX, -distanceY)
                    return true
                }
                val w = gestureView.width.toFloat()
                val h = gestureView.height.toFloat()
                if (w <= 0f || h <= 0f) return false
                val dx = e2.x - e1.x
                val dy = e1.y - e2.y

                if (mode == Mode.NONE) {
                    // Ignore swipes that start at the status bar / navigation bar edge
                    val edge = 40 * resources.displayMetrics.density
                    if (e1.y < edge || e1.y > h - edge) return false
                    if (abs(dx) < 12 && abs(dy) < 12) return false
                    mode = when {
                        abs(dx) > abs(dy) -> if (gSeek) Mode.SEEK else Mode.NONE
                        e1.x < w / 2 -> if (gBright) Mode.BRIGHT else Mode.NONE
                        else -> if (gVolume) Mode.VOLUME else Mode.NONE
                    }
                    if (mode == Mode.NONE) return false
                    gStartTime = player.time
                    gStartBright = currentBrightness()
                    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    val sys = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                    val vlc = player.volume
                    gStartLevel = if ((volumeBoost && player.maxVolume > 100) && sys >= max && vlc > 100)
                        max + (vlc - 100) * max / 100f else sys.toFloat()
                }

                when (mode) {
                    Mode.SEEK -> {
                        if (length <= 0) return true
                        gSeekTarget = (gStartTime + (dx / w * 120_000).toLong()).coerceIn(0, length)
                        val d = gSeekTarget - gStartTime
                        levelBox.visibility = View.GONE
                        info((if (d >= 0) "+" else "−") + Fmt.time(abs(d)) + "\n" +
                                Fmt.time(gSeekTarget) + " / " + Fmt.time(length))
                    }
                    Mode.BRIGHT -> {
                        val b = (gStartBright + dy / h).coerceIn(0.01f, 1f)
                        setBrightness(b)
                        showLevel(R.drawable.ic_brightness, (b * 100).roundToInt(), 100)
                    }
                    Mode.VOLUME -> {
                        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                        if (max <= 0) return true
                        if (muted) {
                            muted = false
                            btnMute.setImageResource(R.drawable.ic_volume)
                        }
                        val top = if ((volumeBoost && player.maxVolume > 100)) max * 2f else max.toFloat()
                        val level = (gStartLevel + dy / h * max * 1.2f).coerceIn(0f, top)
                        val percent: Int
                        if (level <= max) {
                            val sys = level.roundToInt()
                            audio.setStreamVolume(AudioManager.STREAM_MUSIC, sys, 0)
                            player.setVolume(100)
                            percent = sys * 100 / max
                        } else {
                            audio.setStreamVolume(AudioManager.STREAM_MUSIC, max, 0)
                            val vlc = 100 + ((level - max) / max * 100).roundToInt()
                            player.setVolume(vlc)
                            percent = vlc
                        }
                        showLevel(
                            if (percent == 0) R.drawable.ic_volume_off else R.drawable.ic_volume,
                            percent, if ((volumeBoost && player.maxVolume > 100)) 200 else 100
                        )
                    }
                    Mode.NONE -> {}
                }
                return true
            }
        })

        val scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
                if (locked || !gZoom) return false
                pinching = true
                pinchedThisTouch = true
                mode = Mode.NONE
                levelBox.visibility = View.GONE
                return true
            }

            override fun onScale(d: ScaleGestureDetector): Boolean {
                zoomBy(d.scaleFactor, d.focusX, d.focusY)
                info("Zoom " + (zoom * 100).roundToInt() + "%")
                return true
            }

            override fun onScaleEnd(d: ScaleGestureDetector) {
                pinching = false
                if (zoom < 1.05f) resetZoom(false)
                hideInfoLater()
            }
        })
        scaleDetector.isQuickScaleEnabled = false

        gestureView.setOnTouchListener { _, ev ->
            scaleDetector.onTouchEvent(ev)
            detector.onTouchEvent(ev)
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                pinchedThisTouch = false
                if (mode == Mode.SEEK && gSeekTarget >= 0) seekTo(gSeekTarget)
                if (mode == Mode.BRIGHT && rememberBright) {
                    prefs.edit().putFloat("bright", currentBrightness()).apply()
                }
                if (mode != Mode.NONE) {
                    hideInfoLater()
                    handler.removeCallbacks(hideLevelRunnable)
                    handler.postDelayed(hideLevelRunnable, 700)
                }
                mode = Mode.NONE
                gSeekTarget = -1
            }
            true
        }
    }

    // =====================================================================
    // Zoom (pinch) + pan
    private val zoomView: View
        get() = if (::player.isInitialized) player.view else videoLayout

    private fun zoomBy(factor: Float, focusX: Float, focusY: Float) {
        val newZoom = (zoom * factor).coerceIn(1f, maxZoom)
        val k = newZoom / zoom
        val cx = zoomView.width / 2f
        val cy = zoomView.height / 2f
        // keep the point under the fingers in place
        zoomView.translationX = (focusX - cx) - ((focusX - cx) - zoomView.translationX) * k
        zoomView.translationY = (focusY - cy) - ((focusY - cy) - zoomView.translationY) * k
        zoom = newZoom
        zoomView.scaleX = zoom
        zoomView.scaleY = zoom
        clampPan()
        updateZoomChip()
    }

    private fun panBy(dx: Float, dy: Float) {
        zoomView.translationX += dx
        zoomView.translationY += dy
        clampPan()
    }

    private fun clampPan() {
        val maxX = (zoomView.width * (zoom - 1f)) / 2f
        val maxY = (zoomView.height * (zoom - 1f)) / 2f
        zoomView.translationX = zoomView.translationX.coerceIn(-maxX, maxX)
        zoomView.translationY = zoomView.translationY.coerceIn(-maxY, maxY)
    }

    private fun resetZoom(animate: Boolean) {
        zoom = 1f
        if (animate) {
            zoomView.animate().scaleX(1f).scaleY(1f).translationX(0f).translationY(0f)
                .setDuration(200).start()
        } else {
            zoomView.animate().cancel()
            zoomView.scaleX = 1f
            zoomView.scaleY = 1f
            zoomView.translationX = 0f
            zoomView.translationY = 0f
        }
        updateZoomChip()
    }

    private fun updateZoomChip() {
        if (zoom > 1.01f) {
            btnZoom.text = "" + (zoom * 100).roundToInt() + "%"
            btnZoom.visibility = View.VISIBLE
        } else {
            btnZoom.visibility = View.GONE
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        resetZoom(false)
    }

    private fun currentBrightness(): Float {
        val b = window.attributes.screenBrightness
        if (b >= 0) return b
        return try {
            Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f
        } catch (_: Exception) {
            0.5f
        }
    }

    private fun setBrightness(b: Float) {
        val lp = window.attributes
        lp.screenBrightness = b
        window.attributes = lp
    }

    // =====================================================================
    // Buttons: aspect, rotate, speed, loop, PiP
    private fun cycleAspect() {
        val modes = player.scaleModes
        scaleIdx = (scaleIdx + 1) % modes.size
        resetZoom(false)
        player.setVideoScale(modes[scaleIdx])
        info(scaleNames[modes[scaleIdx]])
        hideInfoLater()
    }

    private fun rotate() {
        requestedOrientation =
            if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    private fun speedLabel(s: Float): String =
        if (s == s.toInt().toFloat()) "${s.toInt()}x" else String.format(Locale.US, "%sx", s.toString())

    private fun chooseSpeed() {
        val names = speeds.map { speedLabel(it) }.toTypedArray()
        val cur = speeds.indexOfFirst { it == speed }
        AlertDialog.Builder(this)
            .setTitle(R.string.speed)
            .setSingleChoiceItems(names, cur) { d, which ->
                speed = speeds[which]
                player.setRate(speed)
                btnSpeed.text = speedLabel(speed)
                prefs.edit().putFloat("speed", speed).apply()
                d.dismiss()
            }
            .show()
    }

    private fun toggleLoop() {
        loop = !loop
        btnLoop.alpha = if (loop) 1f else 0.5f
        info(getString(if (loop) R.string.loop_on else R.string.loop_off))
        hideInfoLater()
    }

    private fun isInPip(): Boolean = Build.VERSION.SDK_INT >= 26 && isInPictureInPictureMode

    private fun enterPip() {
        if (Build.VERSION.SDK_INT < 26 ||
            !packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            toast(getString(R.string.no_pip))
            return
        }
        try {
            val params = PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build()
            enterPictureInPictureMode(params)
        } catch (_: Exception) {
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Keep playing in picture-in-picture when the user presses Home
        if (player.isPlaying && prefs.getBoolean("auto_pip", true)) enterPip()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            resetZoom(false)
            hideControls()
            btnUnlock.visibility = View.GONE
            txtInfo.visibility = View.GONE
        }
    }

    // =====================================================================
    // Tracks, subtitles, delays, decoder, sleep timer
    private fun chooseAudioTrack() {
        val tracks = player.audioTracks
        if (tracks == null || tracks.isEmpty()) {
            toast(getString(R.string.no_audio))
            return
        }
        val names = tracks.map { it.name ?: ("Track " + it.id) }.toTypedArray()
        val current = player.audioTrack
        val cur = tracks.indexOfFirst { it.id == current }
        AlertDialog.Builder(this)
            .setTitle(R.string.audio_track)
            .setSingleChoiceItems(names, cur) { d, which ->
                player.setAudioTrack(tracks[which].id)
                d.dismiss()
            }
            .show()
    }

    private fun chooseSubtitle() {
        val tracks = player.spuTracks ?: emptyArray()
        val names = tracks.map { it.name ?: ("Track " + it.id) }.toMutableList()
        names.add(getString(R.string.load_subtitle))
        val current = player.spuTrack
        val cur = tracks.indexOfFirst { it.id == current }
        AlertDialog.Builder(this)
            .setTitle(R.string.subtitles)
            .setSingleChoiceItems(names.toTypedArray(), cur) { d, which ->
                d.dismiss()
                if (which < tracks.size) {
                    player.setSpuTrack(tracks[which].id)
                } else {
                    try {
                        pickSubtitle.launch(arrayOf("*/*"))
                    } catch (e: Exception) {
                        toast(getString(R.string.no_picker))
                    }
                }
            }
            .show()
    }

    private fun loadSubtitle(uri: Uri) {
        try {
            var name = "subtitle.srt"
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.let { name = it }
            }
            val dir = File(cacheDir, "subs").apply { mkdirs() }
            val out = File(dir, name.replace('/', '_'))
            contentResolver.openInputStream(uri)?.use { input ->
                out.outputStream().use { input.copyTo(it) }
            }
            player.addSubtitle(out)
            toast(getString(R.string.subtitle_loaded))
        } catch (e: Exception) {
            toast(getString(R.string.cant_open))
        }
    }

    private fun showMoreMenu() {
        val items = arrayOf(
            getString(R.string.audio_delay),
            getString(R.string.subtitle_delay),
            getString(R.string.fix_playback),
            getString(R.string.sleep_timer),
            getString(R.string.settings)
        )
        AlertDialog.Builder(this)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> chooseDelay(true)
                    1 -> chooseDelay(false)
                    2 -> showPlaybackFix()
                    3 -> chooseSleepTimer()
                    4 -> startActivity(Intent(this, SettingsActivity::class.java))
                }
            }
            .show()
    }

    private fun chooseDelay(isAudio: Boolean) {
        if (!player.supportsDelay) {
            toast(getString(R.string.delay_vlc_only))
            return
        }
        val values = (-20..20).map { it * 250L } // milliseconds
        val names = values.map { (if (it > 0) "+" else "") + it + " ms" }.toTypedArray()
        val curUs = if (isAudio) player.audioDelay else player.spuDelay
        var cur = values.indexOfFirst { it * 1000 == curUs }
        if (cur < 0) cur = 20
        AlertDialog.Builder(this)
            .setTitle(if (isAudio) R.string.audio_delay else R.string.subtitle_delay)
            .setSingleChoiceItems(names, cur) { d, which ->
                val us = values[which] * 1000
                if (isAudio) player.setAudioDelay(us) else player.setSpuDelay(us)
                d.dismiss()
            }
            .show()
    }

    /**
     * Audio playing but no picture: the device's hardware decoder could not show this video.
     * Restart the same video at the same spot with software decoding.
     */
    private fun checkVideoOutput() {
        if (swFallbackTried || isFinishing) return
        val hasVideo = try { player.videoTracksCount > 0 } catch (_: Exception) { false }
        if (hasVideo && voutCount == 0 && player.isPlaying && player !is VlcEngine) {
            switchEngineForCurrent("vlc", true)
            return
        }
        if (hasVideo && voutCount == 0 && player.isPlaying) {
            val next = (levelOverride[index] ?: baseLevel()) + 1
            levelOverride[index] = next.coerceAtMost(2)
            toast(getString(R.string.sw_fallback))
            playCurrent(player.time)
        }
    }

    /** 0 = full hardware (direct rendering), 1 = hardware decoding + OpenGL display, 2 = software */
    private fun baseLevel(): Int = when (hwMode) {
        "full" -> 0
        "decode" -> 1
        "off" -> 2
        else -> if (isTv) 1 else 0   // auto: TVs are most reliable without direct rendering
    }

    /** Player ⋮ → "Black screen / playback problem?" – switch modes live and keep the one that works. */
    private fun showPlaybackFix() {
        val cur = levelOverride[index] ?: baseLevel()
        val items = arrayOf(
            getString(R.string.mode_full) + (if (cur == 0) "  ✓" else ""),
            getString(R.string.mode_decode) + (if (cur == 1) "  ✓" else ""),
            getString(R.string.mode_software) + (if (cur == 2) "  ✓" else ""),
            getString(if (subLayer) R.string.sub_layer_off else R.string.sub_layer_on),
            getString(if (useTextureView) R.string.output_to_surface else R.string.output_to_texture),
            getString(R.string.change_engine)
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.fix_playback)
            .setItems(items) { _, which ->
                when (which) {
                    0, 1, 2 -> {
                        val mode = arrayOf("full", "decode", "off")[which]
                        prefs.edit().putString("hw_mode", mode).apply()
                        hwMode = mode
                        hwDecode = mode != "off"
                        levelOverride.clear()
                        if (player !is VlcEngine) engineOverride[index] = "vlc"   // decoder modes are VLC settings
                        info(items[which].removeSuffix("  ✓"))
                        hideInfoLater(1500)
                        playCurrent(player.time)
                    }
                    3 -> restartWith { prefs.edit().putBoolean("sub_layer", !subLayer).apply() }
                    4 -> restartWith {
                        prefs.edit().putString("video_output", if (useTextureView) "surface" else "texture").apply()
                    }
                    5 -> chooseEngineDialog()
                }
            }
            .show()
    }

    private fun chooseEngineDialog() {
        val kinds = arrayOf("exo", "system", "vlc")
        val names = arrayOf(getString(R.string.engine_exo), getString(R.string.engine_system), getString(R.string.engine_vlc))
        val cur = when (player) { is ExoEngine -> 0; is SystemEngine -> 1; else -> 2 }
        AlertDialog.Builder(this)
            .setTitle(R.string.change_engine)
            .setSingleChoiceItems(names, cur) { d, which ->
                d.dismiss()
                // Remember the choice for every video, so the one that works on this TV sticks
                prefs.edit().putString("player_engine", kinds[which]).apply()
                engineOverride.clear()
                switchEngineForCurrent(kinds[which], true)
            }
            .show()
    }

    /**
     * TVs: switch the screen to a refresh rate that fits the video (50 fps → 50 Hz, 24 → 24 Hz…),
     * like the TV's own player does. A 50 fps video on a 60 Hz screen looks jerky.
     */
    private fun matchRefreshRate() {
        if (Build.VERSION.SDK_INT < 23 || !::player.isInitialized) return
        if (!prefs.getBoolean("match_refresh", isTv)) return
        val fps = player.videoFps
        if (fps <= 1f) return
        try {
            @Suppress("DEPRECATION")
            val display = windowManager.defaultDisplay
            val cur = display.mode
            fun fits(rate: Float): Boolean {
                val r = rate / fps
                val n = Math.round(r)
                return n >= 1 && abs(r - n) < 0.01f * n
            }
            val best = display.supportedModes
                .filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
                .filter { fits(it.refreshRate) && it.refreshRate >= 23f }
                .minByOrNull { (if (it.refreshRate < 47f) 1000f else 0f) + it.refreshRate } ?: return
            if (best.modeId == cur.modeId || fits(cur.refreshRate) && Math.round(cur.refreshRate / fps) <= 2) return
            val lp = window.attributes
            lp.preferredDisplayModeId = best.modeId
            window.attributes = lp
            info(String.format(Locale.US, "Screen %.0f Hz for %.0f fps video", best.refreshRate, fps))
            hideInfoLater(2000)
        } catch (_: Exception) {
        }
    }

    // =====================================================================
    // Clip maker: pick a start and an end while watching, then save that part as a new video
    private fun enterClipMode() {
        if (length <= 0) {
            toast(getString(R.string.clip_no_stream))
            return
        }
        clipMode = true
        clipStart = player.time.coerceIn(0, length)
        clipEnd = (clipStart + 30_000).coerceAtMost(length)
        clipPanel.visibility = View.VISIBLE
        clipRange.visibility = View.VISIBLE
        updateClipUi()
        showControls()
        info(getString(R.string.clip_hint))
        hideInfoLater(4000)
        if (isTv) findViewById<View>(R.id.clip_start).requestFocus()
    }

    private fun exitClipMode() {
        clipMode = false
        handler.removeCallbacks(clipPreviewRunnable)
        clipPanel.visibility = View.GONE
        clipRange.visibility = View.GONE
        scheduleHide()
    }

    private fun setClipStart() {
        clipStart = player.time.coerceIn(0, length)
        if (clipEnd <= clipStart + 1000) clipEnd = (clipStart + 30_000).coerceAtMost(length)
        updateClipUi()
    }

    private fun setClipEnd() {
        val t = player.time.coerceIn(0, length)
        if (t <= clipStart + 1000) {
            toast(getString(R.string.clip_too_short))
            return
        }
        clipEnd = t
        updateClipUi()
    }

    private fun previewClip() {
        seekTo(clipStart)
        player.play()
        updatePlayIcon(true)
        handler.removeCallbacks(clipPreviewRunnable)
        handler.postDelayed(clipPreviewRunnable, 400)
    }

    private fun updateClipUi() {
        clipLabel.text = Fmt.time(clipStart) + "  →  " + Fmt.time(clipEnd) + "   (" + Fmt.time(clipEnd - clipStart) + ")"
        updateClipRange()
    }

    /** Highlights the chosen part on the seek bar. */
    private fun updateClipRange() {
        if (length <= 0) return
        val track = seek.width - seek.paddingLeft - seek.paddingRight
        if (track <= 0) {
            seek.post { updateClipRange() }
            return
        }
        val left = seek.paddingLeft + (track * (clipStart.toDouble() / length)).toInt()
        val right = seek.paddingLeft + (track * (clipEnd.toDouble() / length)).toInt()
        val lp = clipRange.layoutParams as FrameLayout.LayoutParams
        lp.width = (right - left).coerceAtLeast((4 * resources.displayMetrics.density).toInt())
        lp.marginStart = left
        lp.gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
        clipRange.layoutParams = lp
    }

    private fun saveClip() {
        val src = uris.getOrNull(index) ?: return
        if (src.startsWith("http") || src.startsWith("rtsp") || src.startsWith("rtmp") || src.startsWith("mms")) {
            toast(getString(R.string.clip_no_stream))
            return
        }
        if (clipEnd - clipStart < 1000) {
            toast(getString(R.string.clip_too_short))
            return
        }
        if (Build.VERSION.SDK_INT < 29 &&
            androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            storagePerm.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        exportClip()
    }

    private fun exportClip() {
        val src = uris.getOrNull(index) ?: return
        if (player.isPlaying) player.pause()
        updatePlayIcon(false)
        handler.removeCallbacks(clipPreviewRunnable)

        val d = resources.displayMetrics.density
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        val pct = TextView(this).apply { text = "0%"; setPadding(0, (8 * d).toInt(), 0, 0) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * d).toInt(), (12 * d).toInt(), (24 * d).toInt(), 0)
            addView(bar)
            addView(pct)
        }
        val ex = ClipExporter(applicationContext)
        exporter = ex
        val dlg = AlertDialog.Builder(this)
            .setTitle(getString(R.string.clip_making) + "  " + Fmt.time(clipEnd - clipStart))
            .setView(box)
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { _, _ -> ex.cancel() }
            .show()

        ex.start(src, titles.getOrNull(index) ?: "Video", clipStart, clipEnd, object : ClipExporter.Callback {
            override fun onProgress(percent: Int) {
                bar.progress = percent
                pct.text = "$percent%"
            }

            override fun onDone(uri: Uri?, where: String, withoutSound: Boolean) {
                dlg.dismiss()
                exitClipMode()
                showClipSaved(uri, where, withoutSound)
            }

            override fun onError(message: String) {
                dlg.dismiss()
                AlertDialog.Builder(this@PlayerActivity)
                    .setTitle(R.string.clip_failed)
                    .setMessage(message)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
        })
    }

    private fun showClipSaved(uri: Uri?, where: String, withoutSound: Boolean) {
        val b = AlertDialog.Builder(this)
            .setTitle(R.string.clip_saved)
            .setMessage((if (withoutSound) getString(R.string.clip_saved_mute) + "\n\n" else "") + where)
            .setPositiveButton(android.R.string.ok, null)
        if (uri != null) {
            b.setNeutralButton(R.string.share) { _, _ ->
                val i = Intent(Intent.ACTION_SEND).setType("video/mp4")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                try { startActivity(Intent.createChooser(i, getString(R.string.share))) } catch (_: Exception) {}
            }
        }
        b.show()
    }

    /** Video surface changes need a fresh screen; continue from the same spot. */
    private fun restartWith(change: () -> Unit) {
        change()
        savePosition()
        recreate()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("index", index)
    }

    private fun chooseSleepTimer() {
        val minutes = intArrayOf(0, 15, 30, 45, 60, 90, 120)
        val names = minutes.map { if (it == 0) "Off" else "$it min" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.sleep_timer)
            .setItems(names) { _, which ->
                sleepRunnable?.let { handler.removeCallbacks(it) }
                sleepRunnable = null
                val m = minutes[which]
                if (m > 0) {
                    val r = Runnable {
                        player.pause()
                        savePosition()
                        finish()
                    }
                    sleepRunnable = r
                    handler.postDelayed(r, m * 60_000L)
                    toast("Sleep timer: $m min")
                    updateMeta()
                } else {
                    toast("Sleep timer off")
                }
            }
            .show()
    }

    // =====================================================================
    // TV remote / keyboard / Bluetooth headset
    //
    // Controls hidden:  ◀ ▶ seek (hold = faster), OK = play/pause, ▲ ▼ = show controls
    // Controls shown:   arrows move between buttons, OK presses, Back hides the controls
    private fun showControlsFocused() {
        if (locked) return
        showControls()
        btnPlay.requestFocus()
    }

    private fun holdStep(e: KeyEvent): Long = seekStep * when {
        e.repeatCount > 24 -> 6
        e.repeatCount > 10 -> 3
        else -> 1
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (event.action == KeyEvent.ACTION_DOWN && !isInPip()) {
            val isOk = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER ||
                    code == KeyEvent.KEYCODE_NUMPAD_ENTER
            val isArrow = code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT ||
                    code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN

            if (locked) {
                if (code == KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(event)
                if (isOk && btnUnlock.visibility == View.VISIBLE && btnUnlock.isFocused) {
                    return super.dispatchKeyEvent(event)
                }
                if (isOk || isArrow) {
                    flashUnlock()
                    btnUnlock.requestFocus()
                    return true
                }
            } else if (controls.visibility != View.VISIBLE) {
                when (code) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        seekBy(-holdStep(event)); return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        seekBy(holdStep(event)); return true
                    }
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MENU -> {
                        showControlsFocused(); return true
                    }
                }
                if (isOk || code == KeyEvent.KEYCODE_SPACE) {
                    if (event.repeatCount == 0) {
                        togglePlay()
                        showControlsFocused()
                    }
                    return true
                }
            } else {
                // Any key while the controls are open keeps them open
                scheduleHide()
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_SPACE -> {
                togglePlay(); showControls(); return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                if (ended) playCurrent(0) else player.play()
                updatePlayIcon(true); return true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { player.pause(); updatePlayIcon(false); showControls(); return true }
            KeyEvent.KEYCODE_MEDIA_STOP -> { savePosition(); finish(); return true }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { seekBy(holdStep(event)); return true }
            KeyEvent.KEYCODE_MEDIA_REWIND -> { seekBy(-holdStep(event)); return true }
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_CHANNEL_UP -> { next(); return true }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_CHANNEL_DOWN -> { prev(); return true }
            KeyEvent.KEYCODE_CAPTIONS -> { chooseSubtitle(); return true }
            KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK -> { chooseAudioTrack(); return true }
            KeyEvent.KEYCODE_INFO -> { showControlsFocused(); return true }
        }
        return super.onKeyDown(keyCode, event)
    }
}
