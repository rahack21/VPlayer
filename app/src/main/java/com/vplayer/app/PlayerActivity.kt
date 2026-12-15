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
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Rational
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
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
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class PlayerActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_URIS = "uris"
        private const val EXTRA_TITLES = "titles"
        private const val EXTRA_INDEX = "index"
        private const val SUBTITLE_SLAVE = 0 // IMedia.Slave.Type.Subtitle

        fun start(ctx: Context, uris: ArrayList<String>, titles: ArrayList<String>, index: Int) {
            val i = Intent(ctx, PlayerActivity::class.java)
                .putStringArrayListExtra(EXTRA_URIS, uris)
                .putStringArrayListExtra(EXTRA_TITLES, titles)
                .putExtra(EXTRA_INDEX, index)
            ctx.startActivity(i)
        }
    }

    // ---------- engine ----------
    private lateinit var libVLC: LibVLC
    private lateinit var player: MediaPlayer
    private lateinit var prefs: SharedPreferences
    private lateinit var audio: AudioManager
    private val handler = Handler(Looper.getMainLooper())

    // ---------- playlist ----------
    private var uris = ArrayList<String>()
    private var titles = ArrayList<String>()
    private var index = 0
    private var pfd: ParcelFileDescriptor? = null
    private var started = false

    // ---------- state ----------
    private var length = 0L
    private var dragging = false
    private var locked = false
    private var loop = false
    private var hwDecode = true
    private var speed = 1f
    private var scaleIdx = 0
    private var sleepRunnable: Runnable? = null

    private val speeds = floatArrayOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f, 4f)
    private val scales = listOf(
        MediaPlayer.ScaleType.SURFACE_BEST_FIT to "Best fit",
        MediaPlayer.ScaleType.SURFACE_FIT_SCREEN to "Fit screen (crop)",
        MediaPlayer.ScaleType.SURFACE_FILL to "Stretch",
        MediaPlayer.ScaleType.SURFACE_16_9 to "16:9",
        MediaPlayer.ScaleType.SURFACE_4_3 to "4:3",
        MediaPlayer.ScaleType.SURFACE_ORIGINAL to "Original size"
    )

    // ---------- views ----------
    private lateinit var videoLayout: VLCVideoLayout
    private lateinit var gestureView: View
    private lateinit var controls: View
    private lateinit var loading: ProgressBar
    private lateinit var txtInfo: TextView
    private lateinit var txtTitle: TextView
    private lateinit var txtPos: TextView
    private lateinit var txtDur: TextView
    private lateinit var seek: SeekBar
    private lateinit var btnPlay: ImageButton
    private lateinit var btnPrev: ImageButton
    private lateinit var btnNext: ImageButton
    private lateinit var btnLoop: ImageButton
    private lateinit var btnUnlock: ImageButton
    private lateinit var btnSpeed: TextView

    private val hideControlsRunnable = Runnable { hideControls() }
    private val hideInfoRunnable = Runnable { txtInfo.visibility = View.GONE }
    private val hideUnlockRunnable = Runnable { btnUnlock.visibility = View.GONE }

    private val pickSubtitle =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) loadSubtitle(uri)
        }

    // =====================================================================
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 28) {
            val lp = window.attributes
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = lp
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        hideSystemUi()

        prefs = getSharedPreferences("vplayer", MODE_PRIVATE)
        audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        hwDecode = prefs.getBoolean("hw", true)
        speed = prefs.getFloat("speed", 1f)

        libVLC = LibVLC(this, arrayListOf("--audio-time-stretch", "--http-reconnect", "-v"))
        player = MediaPlayer(libVLC)
        player.setEventListener { e -> onVlcEvent(e) }

        bindViews()
        setupGestures()
        readIntent(intent)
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
        player.attachViews(videoLayout, null, true, false)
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
        if (player.isPlaying) player.pause()
        savePosition()
        player.detachViews()
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        player.setEventListener(null)
        try {
            player.stop()
        } catch (_: Exception) {
        }
        player.release()
        libVLC.release()
        try {
            pfd?.close()
        } catch (_: Exception) {
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUi()
    }

    // =====================================================================
    private fun bindViews() {
        videoLayout = findViewById(R.id.video_layout)
        gestureView = findViewById(R.id.gesture_view)
        controls = findViewById(R.id.controls)
        loading = findViewById(R.id.loading)
        txtInfo = findViewById(R.id.txt_info)
        txtTitle = findViewById(R.id.txt_title)
        txtPos = findViewById(R.id.txt_pos)
        txtDur = findViewById(R.id.txt_dur)
        seek = findViewById(R.id.seek)
        btnPlay = findViewById(R.id.btn_play)
        btnPrev = findViewById(R.id.btn_prev)
        btnNext = findViewById(R.id.btn_next)
        btnLoop = findViewById(R.id.btn_loop)
        btnUnlock = findViewById(R.id.btn_unlock)
        btnSpeed = findViewById(R.id.btn_speed)

        ViewCompat.setOnApplyWindowInsetsListener(controls) { v, insets ->
            val c = insets.getInsets(WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.systemBars())
            v.setPadding(c.left, c.top, c.right, c.bottom)
            insets
        }

        click(R.id.btn_back) { finish() }
        click(R.id.btn_play) { togglePlay() }
        click(R.id.btn_rew) { seekBy(-10_000) }
        click(R.id.btn_fwd) { seekBy(10_000) }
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

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    txtPos.text = Fmt.time(progress.toLong())
                    info(Fmt.time(progress.toLong()) + " / " + Fmt.time(length))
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
    private fun buildMedia(src: String): Media {
        if (src.startsWith("/")) return Media(libVLC, src)
        val uri = Uri.parse(src)
        if (uri.scheme == "content") {
            val p = contentResolver.openFileDescriptor(uri, "r")
                ?: throw IllegalStateException("Cannot open $src")
            pfd = p
            return Media(libVLC, p.fileDescriptor)
        }
        return Media(libVLC, uri)
    }

    private fun playCurrent(startMs: Long) {
        if (uris.isEmpty()) return
        val src = uris[index]
        txtTitle.text = titles.getOrNull(index) ?: ""
        length = 0
        seek.progress = 0
        seek.max = 0
        txtPos.text = Fmt.time(0)
        txtDur.text = "--:--"
        loading.visibility = View.VISIBLE

        val oldPfd = pfd
        pfd = null
        val media = try {
            buildMedia(src)
        } catch (e: Exception) {
            loading.visibility = View.GONE
            toast(getString(R.string.cant_open))
            try { oldPfd?.close() } catch (_: Exception) {}
            return
        }
        media.setHWDecoderEnabled(hwDecode, false)
        media.addOption(":network-caching=1500")
        if (startMs > 2000) media.addOption(":start-time=" + (startMs / 1000.0))

        player.setMedia(media)
        media.release()
        try { oldPfd?.close() } catch (_: Exception) {}

        player.setVideoScale(scales[scaleIdx].first)
        player.play()
        player.setRate(speed)

        prefs.edit()
            .putString("last_uri", src)
            .putString("last_title", txtTitle.text.toString())
            .apply()

        btnPrev.alpha = if (index > 0) 1f else 0.35f
        btnNext.alpha = if (index < uris.size - 1) 1f else 0.35f
        updatePlayIcon(true)
        showControls()
        if (startMs > 2000) info("Resume: " + Fmt.time(startMs))
        hideInfoLater(1500)
    }

    private fun onVlcEvent(e: MediaPlayer.Event) {
        when (e.type) {
            MediaPlayer.Event.Playing -> {
                loading.visibility = View.GONE
                updatePlayIcon(true)
                player.setRate(speed)
                scheduleHide()
            }
            MediaPlayer.Event.Paused, MediaPlayer.Event.Stopped -> {
                updatePlayIcon(false)
                handler.removeCallbacks(hideControlsRunnable)
            }
            MediaPlayer.Event.Buffering -> {
                loading.visibility = if (e.buffering < 100f) View.VISIBLE else View.GONE
            }
            MediaPlayer.Event.LengthChanged -> {
                length = e.lengthChanged
                seek.max = length.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                txtDur.text = Fmt.time(length)
            }
            MediaPlayer.Event.TimeChanged -> {
                if (!dragging) {
                    val t = e.timeChanged
                    seek.progress = t.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    txtPos.text = Fmt.time(t)
                }
            }
            MediaPlayer.Event.EndReached -> handler.post { onEnded() }
            MediaPlayer.Event.EncounteredError -> handler.post {
                loading.visibility = View.GONE
                toast(getString(R.string.cant_play))
                if (index < uris.size - 1) next()
            }
        }
    }

    private fun onEnded() {
        clearPosition(uris[index])
        when {
            loop -> playCurrent(0)
            index < uris.size - 1 -> {
                index++
                playCurrent(savedPosition(uris[index]))
            }
            else -> finish()
        }
    }

    private fun togglePlay() {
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

    private fun seekBy(delta: Long) {
        seekTo(player.time + delta)
        info((if (delta > 0) "+" else "−") + (abs(delta) / 1000) + "s")
        hideInfoLater()
    }

    private fun seekTo(ms: Long) {
        var t = ms.coerceAtLeast(0)
        if (length > 0) t = t.coerceAtMost(length - 500)
        player.setTime(t)
        seek.progress = t.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        txtPos.text = Fmt.time(t)
    }

    private fun next() {
        if (index >= uris.size - 1) return
        savePosition()
        index++
        playCurrent(savedPosition(uris[index]))
    }

    private fun prev() {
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
        scheduleHide()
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
        if (player.isPlaying && !dragging) handler.postDelayed(hideControlsRunnable, 3500)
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
    private var gStartVol = 0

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
                    e.x < w / 3f -> seekBy(-10_000)
                    e.x > w * 2 / 3f -> seekBy(10_000)
                    else -> togglePlay()
                }
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                if (locked || e1 == null) return false
                val w = gestureView.width.toFloat()
                val h = gestureView.height.toFloat()
                if (w <= 0f || h <= 0f) return false
                val dx = e2.x - e1.x
                val dy = e1.y - e2.y

                if (mode == Mode.NONE) {
                    mode = when {
                        abs(dx) > abs(dy) -> Mode.SEEK
                        e1.x < w / 2 -> Mode.BRIGHT
                        else -> Mode.VOLUME
                    }
                    gStartTime = player.time
                    gStartBright = currentBrightness()
                    gStartVol = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                }

                when (mode) {
                    Mode.SEEK -> {
                        if (length <= 0) return true
                        gSeekTarget = (gStartTime + (dx / w * 120_000).toLong()).coerceIn(0, length)
                        val d = gSeekTarget - gStartTime
                        info((if (d >= 0) "+" else "−") + Fmt.time(abs(d)) + "\n" +
                                Fmt.time(gSeekTarget) + " / " + Fmt.time(length))
                    }
                    Mode.BRIGHT -> {
                        val b = (gStartBright + dy / h).coerceIn(0.01f, 1f)
                        setBrightness(b)
                        info("Brightness " + (b * 100).roundToInt() + "%")
                    }
                    Mode.VOLUME -> {
                        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                        val v = (gStartVol + dy / h * max * 1.2f).roundToInt().coerceIn(0, max)
                        audio.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0)
                        info("Volume " + (if (max > 0) v * 100 / max else 0) + "%")
                    }
                    Mode.NONE -> {}
                }
                return true
            }
        })

        gestureView.setOnTouchListener { _, ev ->
            detector.onTouchEvent(ev)
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                if (mode == Mode.SEEK && gSeekTarget >= 0) seekTo(gSeekTarget)
                if (mode != Mode.NONE) hideInfoLater()
                mode = Mode.NONE
                gSeekTarget = -1
            }
            true
        }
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
        scaleIdx = (scaleIdx + 1) % scales.size
        player.setVideoScale(scales[scaleIdx].first)
        info(scales[scaleIdx].second)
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
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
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
        // Home button dabane par video chhoti window (PiP) mein chalti rahe
        if (player.isPlaying && prefs.getBoolean("auto_pip", true)) enterPip()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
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
                    pickSubtitle.launch(arrayOf("*/*"))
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
            player.addSlave(SUBTITLE_SLAVE, Uri.fromFile(out), true)
            toast(getString(R.string.subtitle_loaded))
        } catch (e: Exception) {
            toast(getString(R.string.cant_open))
        }
    }

    private fun showMoreMenu() {
        val items = arrayOf(
            getString(R.string.audio_delay),
            getString(R.string.subtitle_delay),
            getString(if (hwDecode) R.string.decoder_hw else R.string.decoder_sw),
            getString(R.string.sleep_timer)
        )
        AlertDialog.Builder(this)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> chooseDelay(true)
                    1 -> chooseDelay(false)
                    2 -> toggleDecoder()
                    3 -> chooseSleepTimer()
                }
            }
            .show()
    }

    private fun chooseDelay(isAudio: Boolean) {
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

    private fun toggleDecoder() {
        hwDecode = !hwDecode
        prefs.edit().putBoolean("hw", hwDecode).apply()
        info(getString(if (hwDecode) R.string.decoder_hw else R.string.decoder_sw).substringBefore(" ("))
        hideInfoLater(1500)
        playCurrent(player.time)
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
                } else {
                    toast("Sleep timer off")
                }
            }
            .show()
    }

    // =====================================================================
    // Keyboard / TV remote / Bluetooth headset
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_HEADSETHOOK -> {
                togglePlay(); showControls(); return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { player.play(); updatePlayIcon(true); return true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { player.pause(); updatePlayIcon(false); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                seekBy(10_000); return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                seekBy(-10_000); return true
            }
            KeyEvent.KEYCODE_MEDIA_NEXT -> { next(); return true }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { prev(); return true }
        }
        return super.onKeyDown(keyCode, event)
    }
}
