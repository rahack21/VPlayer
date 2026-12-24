package com.vplayer.app

import android.content.ContentResolver
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.File
import java.util.Locale

data class TrackInfo(val id: Int, val name: String?)

interface EngineListener {
    fun onPlaying()
    fun onPaused()
    fun onBuffering(buffering: Boolean)
    fun onLength(ms: Long)
    fun onTime(ms: Long)
    fun onEnded()
    fun onError()
    fun onVout(count: Int)
    /** The file opened, but this engine cannot decode its audio or video. */
    fun onUnsupported()
}

/** One playback engine (VLC or ExoPlayer) behind the same player screen. */
interface Engine {
    val kind: String
    var listener: EngineListener?
    val view: View

    /** e.g. "1920×1080 · 50 fps · H.264" once known */
    fun videoInfo(): String? = null
    /** frames per second of the playing video, 0 if unknown */
    val videoFps: Float get() = 0f

    fun attach()
    fun detach()

    /** Starts playing [src]. [decoderLevel] is only used by VLC. Returns false if the file can't be opened. */
    fun load(src: String, startMs: Long, decoderLevel: Int): Boolean
    fun play()
    fun pause()
    fun stop()
    val isPlaying: Boolean
    val time: Long
    fun setTime(ms: Long)
    fun setRate(rate: Float)

    /** 0–100 normally, up to [maxVolume] (VLC allows a boost to 200). */
    val volume: Int
    fun setVolume(v: Int)
    val maxVolume: Int

    /** Modes: 0 best fit, 1 crop, 2 stretch, 3 16:9, 4 4:3, 5 original */
    fun setVideoScale(mode: Int)
    val scaleModes: IntArray

    val audioTracks: Array<TrackInfo>?
    val audioTrack: Int
    fun setAudioTrack(id: Int)
    val spuTracks: Array<TrackInfo>?
    val spuTrack: Int
    fun setSpuTrack(id: Int)
    fun addSubtitle(file: File)

    val supportsDelay: Boolean
    val audioDelay: Long
    fun setAudioDelay(us: Long)
    val spuDelay: Long
    fun setSpuDelay(us: Long)

    val videoTracksCount: Int
    fun release()
}

// ===========================================================================
// VLC
// ===========================================================================

class VlcEngine(
    private val libVLC: LibVLC,
    private val layout: VLCVideoLayout,
    private val subLayer: Boolean,
    private val useTextureView: Boolean,
    private val resolver: ContentResolver
) : Engine {

    override val kind = "VLC"
    override var listener: EngineListener? = null
    override val view: View get() = layout

    private val mp = MediaPlayer(libVLC)
    private var attached = false
    private var pfd: ParcelFileDescriptor? = null

    init {
        mp.setEventListener { e ->
            val l = listener ?: return@setEventListener
            when (e.type) {
                MediaPlayer.Event.Playing -> l.onPlaying()
                MediaPlayer.Event.Paused, MediaPlayer.Event.Stopped -> l.onPaused()
                MediaPlayer.Event.Buffering -> l.onBuffering(e.buffering < 100f)
                MediaPlayer.Event.LengthChanged -> l.onLength(e.lengthChanged)
                MediaPlayer.Event.TimeChanged -> l.onTime(e.timeChanged)
                MediaPlayer.Event.Vout -> l.onVout(e.voutCount)
                MediaPlayer.Event.EndReached -> l.onEnded()
                MediaPlayer.Event.EncounteredError -> l.onError()
            }
        }
    }

    override fun attach() {
        if (attached) return
        layout.visibility = View.VISIBLE
        mp.attachViews(layout, null, subLayer, useTextureView)
        attached = true
    }

    override fun detach() {
        if (!attached) return
        mp.detachViews()
        attached = false
    }

    private fun buildMedia(src: String): Media {
        if (src.startsWith("/")) return Media(libVLC, src)
        val uri = Uri.parse(src)
        if (uri.scheme == "content") {
            val p = resolver.openFileDescriptor(uri, "r") ?: throw IllegalStateException("Cannot open $src")
            pfd = p
            return Media(libVLC, p.fileDescriptor)
        }
        return Media(libVLC, uri)
    }

    override fun load(src: String, startMs: Long, decoderLevel: Int): Boolean {
        val oldPfd = pfd
        pfd = null
        val media = try {
            buildMedia(src)
        } catch (e: Exception) {
            try { oldPfd?.close() } catch (_: Exception) {}
            return false
        }
        when (decoderLevel) {
            0 -> media.setHWDecoderEnabled(true, false)
            1 -> {
                // VLC's "Decoding" acceleration: MediaCodec decodes, OpenGL draws.
                media.setHWDecoderEnabled(true, true)
                media.addOption(":no-mediacodec-dr")
                media.addOption(":no-omxil-dr")
            }
            else -> media.setHWDecoderEnabled(false, false)
        }
        media.addOption(":network-caching=1500")
        media.addOption(":file-caching=1500")
        media.addOption(":input-fast-seek")   // jump to the nearest keyframe instead of decoding up to the exact frame
        if (startMs > 0) media.addOption(":start-time=" + (startMs / 1000.0))
        mp.setMedia(media)
        media.release()
        try { oldPfd?.close() } catch (_: Exception) {}
        mp.play()
        return true
    }

    override fun play() = mp.play()
    override fun pause() = mp.pause()
    override fun stop() {
        try { mp.stop() } catch (_: Exception) {}
    }
    override val isPlaying: Boolean get() = mp.isPlaying
    override val time: Long get() = mp.time
    override fun setTime(ms: Long) { mp.setTime(ms) }
    override fun setRate(rate: Float) = mp.setRate(rate)

    override val volume: Int get() = mp.volume
    override fun setVolume(v: Int) { mp.setVolume(v) }
    override val maxVolume = 200

    private val scaleTypes = arrayOf(
        MediaPlayer.ScaleType.SURFACE_BEST_FIT,
        MediaPlayer.ScaleType.SURFACE_FIT_SCREEN,
        MediaPlayer.ScaleType.SURFACE_FILL,
        MediaPlayer.ScaleType.SURFACE_16_9,
        MediaPlayer.ScaleType.SURFACE_4_3,
        MediaPlayer.ScaleType.SURFACE_ORIGINAL
    )
    override fun setVideoScale(mode: Int) = mp.setVideoScale(scaleTypes[mode.coerceIn(0, 5)])
    override val scaleModes = intArrayOf(0, 1, 2, 3, 4, 5)

    override val audioTracks: Array<TrackInfo>?
        get() = mp.audioTracks?.map { TrackInfo(it.id, it.name) }?.toTypedArray()
    override val audioTrack: Int get() = mp.audioTrack
    override fun setAudioTrack(id: Int) { mp.setAudioTrack(id) }
    override val spuTracks: Array<TrackInfo>?
        get() = mp.spuTracks?.map { TrackInfo(it.id, it.name) }?.toTypedArray()
    override val spuTrack: Int get() = mp.spuTrack
    override fun setSpuTrack(id: Int) { mp.setSpuTrack(id) }
    override fun addSubtitle(file: File) {
        mp.addSlave(0 /* IMedia.Slave.Type.Subtitle */, Uri.fromFile(file), true)
    }

    override val supportsDelay = true
    override val audioDelay: Long get() = mp.audioDelay
    override fun setAudioDelay(us: Long) { mp.setAudioDelay(us) }
    override val spuDelay: Long get() = mp.spuDelay
    override fun setSpuDelay(us: Long) { mp.setSpuDelay(us) }

    override val videoTracksCount: Int
        get() = try { mp.videoTracksCount } catch (_: Exception) { 0 }

    override fun release() {
        mp.setEventListener(null)
        stop()
        detach()
        mp.release()
        libVLC.release()
        try { pfd?.close() } catch (_: Exception) {}
    }
}

// ===========================================================================
// ExoPlayer (Android's own media engine – same decoders the TV's gallery uses)
// ===========================================================================

@OptIn(UnstableApi::class)
class ExoEngine(
    context: Context,
    private val container: FrameLayout,
    useTextureView: Boolean,
    prefs: SharedPreferences,
    tunneling: Boolean
) : Engine {

    override val kind = "ExoPlayer"
    override var listener: EngineListener? = null
    override val view: View get() = container

    private val handler = Handler(Looper.getMainLooper())
    private val exo: ExoPlayer
    private val playerView: PlayerView
    private var currentUri: Uri? = null
    private val extraSubs = ArrayList<MediaItem.SubtitleConfiguration>()
    private var unsupportedReported = false

    init {
        val layoutId = if (useTextureView) R.layout.exo_texture else R.layout.exo_surface
        playerView = LayoutInflater.from(context).inflate(layoutId, container, false) as PlayerView
        container.removeAllViews()
        container.addView(playerView)

        val renderers = DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
        // Tunneling hands the video straight to the TV's hardware video pipeline (like the TV's own player).
        val selector = DefaultTrackSelector(context)
        if (tunneling) selector.setParameters(selector.buildUponParameters().setTunnelingEnabled(true))
        exo = ExoPlayer.Builder(context, renderers).setTrackSelector(selector).build()

        playerView.useController = false
        playerView.setShutterBackgroundColor(Color.BLACK)
        playerView.setKeepContentOnPlayerReset(true)
        playerView.player = exo
        applySubtitleStyle(prefs)

        exo.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    listener?.onPlaying()
                    handler.removeCallbacks(poller)
                    handler.post(poller)
                } else if (exo.playbackState != Player.STATE_ENDED) {
                    listener?.onPaused()
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> listener?.onBuffering(true)
                    Player.STATE_READY -> {
                        listener?.onBuffering(false)
                        val d = exo.duration
                        if (d > 0) listener?.onLength(d)
                        listener?.onTime(exo.currentPosition)
                    }
                    Player.STATE_ENDED -> listener?.onEnded()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                listener?.onError()
            }

            override fun onRenderedFirstFrame() {
                listener?.onVout(1)
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (unsupportedReported || tracks.groups.isEmpty()) return
                val video = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
                val audio = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                val badVideo = video.isNotEmpty() && video.none { it.isSupported }
                val badAudio = audio.isNotEmpty() && audio.none { it.isSupported }
                if (badVideo || badAudio) {
                    unsupportedReported = true
                    listener?.onUnsupported()
                }
            }
        })
    }

    private val poller: Runnable = object : Runnable {
        override fun run() {
            listener?.onTime(exo.currentPosition)
            if (exo.isPlaying) handler.postDelayed(this, 500)
        }
    }

    private fun applySubtitleStyle(p: SharedPreferences) {
        val fraction = when (p.getString("sub_size", "16")) {
            "22" -> 0.042f
            "19" -> 0.048f
            "13" -> 0.066f
            "10" -> 0.082f
            else -> 0.0533f
        }
        val rgb = p.getString("sub_color", "16777215")?.toIntOrNull() ?: 0xFFFFFF
        val bg = if (p.getBoolean("sub_bg", false)) 0xA0000000.toInt() else Color.TRANSPARENT
        val face = if (p.getBoolean("sub_bold", false)) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        playerView.subtitleView?.apply {
            setStyle(
                CaptionStyleCompat(
                    0xFF000000.toInt() or rgb, bg, Color.TRANSPARENT,
                    CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, face
                )
            )
            setFractionalTextSize(fraction)
        }
    }

    override fun attach() {
        container.visibility = View.VISIBLE
    }

    override fun detach() {}

    private fun buildItem(uri: Uri): MediaItem =
        MediaItem.Builder().setUri(uri).setSubtitleConfigurations(ArrayList(extraSubs)).build()

    override fun load(src: String, startMs: Long, decoderLevel: Int): Boolean {
        val uri = if (src.startsWith("/")) Uri.fromFile(File(src)) else Uri.parse(src)
        if (uri != currentUri) extraSubs.clear()
        currentUri = uri
        unsupportedReported = false
        return try {
            exo.setMediaItem(buildItem(uri), startMs.coerceAtLeast(0))
            exo.prepare()
            exo.playWhenReady = true
            true
        } catch (e: Exception) {
            false
        }
    }

    override fun play() {
        if (exo.playbackState == Player.STATE_IDLE) exo.prepare()
        exo.play()
    }
    override fun pause() = exo.pause()
    override fun stop() {
        handler.removeCallbacks(poller)
        exo.stop()
    }
    override val isPlaying: Boolean get() = exo.isPlaying
    override val time: Long get() = exo.currentPosition
    override fun setTime(ms: Long) {
        // Land on a keyframe (instant) in the direction of the jump, instead of decoding
        // from the previous keyframe up to the exact frame (that took 1–2 s on TVs).
        exo.setSeekParameters(if (ms >= exo.currentPosition) SeekParameters.NEXT_SYNC else SeekParameters.PREVIOUS_SYNC)
        exo.seekTo(ms)
        listener?.onTime(ms)
    }
    override fun setRate(rate: Float) {
        exo.playbackParameters = PlaybackParameters(rate)
    }

    override val volume: Int get() = (exo.volume * 100).toInt()
    override fun setVolume(v: Int) {
        exo.volume = v.coerceIn(0, 100) / 100f
    }
    override val maxVolume = 100

    override fun setVideoScale(mode: Int) {
        playerView.resizeMode = when (mode) {
            1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
    }
    override val scaleModes = intArrayOf(0, 1, 2)

    // ---------- tracks ----------
    private class Ref(val group: Tracks.Group, val index: Int)

    private fun refs(type: Int): List<Ref> {
        val out = ArrayList<Ref>()
        for (g in exo.currentTracks.groups) {
            if (g.type != type) continue
            for (i in 0 until g.length) if (g.isTrackSupported(i)) out.add(Ref(g, i))
        }
        return out
    }

    private fun label(r: Ref, n: Int): String {
        val f = r.group.getTrackFormat(r.index)
        val parts = ArrayList<String>()
        f.label?.let { parts.add(it) }
        f.language?.let { if (it != "und") parts.add(Locale(it).displayLanguage) }
        if (f.channelCount > 0) parts.add("${f.channelCount}ch")
        return if (parts.isEmpty()) "Track $n" else parts.joinToString(" · ")
    }

    override val audioTracks: Array<TrackInfo>?
        get() = refs(C.TRACK_TYPE_AUDIO).mapIndexed { i, r -> TrackInfo(i, label(r, i + 1)) }.toTypedArray()

    override val audioTrack: Int
        get() = refs(C.TRACK_TYPE_AUDIO).indexOfFirst { it.group.isTrackSelected(it.index) }

    override fun setAudioTrack(id: Int) {
        val r = refs(C.TRACK_TYPE_AUDIO).getOrNull(id) ?: return
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(r.group.mediaTrackGroup, r.index))
            .build()
    }

    override val spuTracks: Array<TrackInfo>?
        get() {
            val list = ArrayList<TrackInfo>()
            list.add(TrackInfo(-1, "Disable"))
            refs(C.TRACK_TYPE_TEXT).forEachIndexed { i, r -> list.add(TrackInfo(i, label(r, i + 1))) }
            return list.toTypedArray()
        }

    override val spuTrack: Int
        get() {
            if (exo.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)) return -1
            return refs(C.TRACK_TYPE_TEXT).indexOfFirst { it.group.isTrackSelected(it.index) }
        }

    override fun setSpuTrack(id: Int) {
        val b = exo.trackSelectionParameters.buildUpon()
        if (id < 0) {
            b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        } else {
            val r = refs(C.TRACK_TYPE_TEXT).getOrNull(id) ?: return
            b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .setOverrideForType(TrackSelectionOverride(r.group.mediaTrackGroup, r.index))
        }
        exo.trackSelectionParameters = b.build()
    }

    override fun addSubtitle(file: File) {
        val uri = currentUri ?: return
        val mime = when (file.extension.lowercase(Locale.US)) {
            "vtt" -> MimeTypes.TEXT_VTT
            "ass", "ssa" -> MimeTypes.TEXT_SSA
            "ttml", "xml", "dfxp" -> MimeTypes.APPLICATION_TTML
            else -> MimeTypes.APPLICATION_SUBRIP
        }
        extraSubs.add(
            MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(file))
                .setMimeType(mime)
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
        )
        val pos = exo.currentPosition
        val wasPlaying = exo.playWhenReady
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
        exo.setMediaItem(buildItem(uri), pos)
        exo.prepare()
        exo.playWhenReady = wasPlaying
    }

    override val supportsDelay = false
    override val audioDelay: Long get() = 0
    override fun setAudioDelay(us: Long) {}
    override val spuDelay: Long get() = 0
    override fun setSpuDelay(us: Long) {}

    private fun videoFormat(): androidx.media3.common.Format? {
        for (g in exo.currentTracks.groups) {
            if (g.type != C.TRACK_TYPE_VIDEO) continue
            for (i in 0 until g.length) if (g.isTrackSelected(i)) return g.getTrackFormat(i)
        }
        return exo.videoFormat
    }

    override val videoFps: Float get() = videoFormat()?.frameRate?.takeIf { it > 0 } ?: 0f

    override fun videoInfo(): String? {
        val f = videoFormat() ?: return null
        val parts = ArrayList<String>()
        if (f.width > 0) parts.add("${f.width}×${f.height}")
        if (f.frameRate > 0) parts.add(String.format(Locale.US, "%.0f fps", f.frameRate))
        codecName(f.sampleMimeType)?.let { parts.add(it) }
        return parts.joinToString(" · ").ifEmpty { null }
    }

    override val videoTracksCount: Int
        get() = exo.currentTracks.groups.count { it.type == C.TRACK_TYPE_VIDEO }

    override fun release() {
        handler.removeCallbacksAndMessages(null)
        playerView.player = null
        exo.release()
    }
}

fun codecName(mime: String?): String? = when (mime) {
    null -> null
    "video/avc" -> "H.264"
    "video/hevc" -> "H.265"
    "video/x-vnd.on2.vp9" -> "VP9"
    "video/x-vnd.on2.vp8" -> "VP8"
    "video/av01" -> "AV1"
    "video/mpeg2" -> "MPEG-2"
    "video/mp4v-es" -> "MPEG-4"
    "video/3gpp" -> "H.263"
    else -> mime.substringAfter('/').uppercase(Locale.US)
}

// ===========================================================================
// System player – the TV/phone maker's own media player (what built-in gallery apps use)
// ===========================================================================

class SystemEngine(
    private val context: Context,
    private val container: FrameLayout
) : Engine, android.view.SurfaceHolder.Callback {

    override val kind = "System player"
    override var listener: EngineListener? = null
    override val view: View get() = container

    private val handler = Handler(Looper.getMainLooper())
    private val surface = android.view.SurfaceView(context)
    private val subText = android.widget.TextView(context)
    private var holderReady = false
    private var mp: android.media.MediaPlayer? = null
    private var prepared = false
    private var vol = 100
    private var rate = 1f
    private var scaleMode = 0
    private var vw = 0
    private var vh = 0

    private val poller: Runnable = object : Runnable {
        override fun run() {
            val p = mp ?: return
            try {
                listener?.onTime(p.currentPosition.toLong())
                if (p.isPlaying) handler.postDelayed(this, 500)
            } catch (_: Exception) {
            }
        }
    }

    init {
        container.removeAllViews()
        container.addView(surface, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
            android.view.Gravity.CENTER))
        subText.setTextColor(Color.WHITE)
        subText.textSize = 22f
        subText.gravity = android.view.Gravity.CENTER
        subText.setShadowLayer(4f, 0f, 0f, Color.BLACK)
        val lp = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT, android.view.Gravity.BOTTOM)
        lp.bottomMargin = (48 * context.resources.displayMetrics.density).toInt()
        container.addView(subText, lp)
        surface.holder.addCallback(this)
        container.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> relayout() }
    }

    override fun surfaceCreated(holder: android.view.SurfaceHolder) {
        holderReady = true
        try { mp?.setDisplay(holder) } catch (_: Exception) {}
    }
    override fun surfaceChanged(holder: android.view.SurfaceHolder, format: Int, width: Int, height: Int) {}
    override fun surfaceDestroyed(holder: android.view.SurfaceHolder) {
        holderReady = false
        try { mp?.setDisplay(null) } catch (_: Exception) {}
    }

    /** Size the SurfaceView to the video's shape (fit / crop / stretch). */
    private fun relayout() {
        val cw = container.width
        val ch = container.height
        if (cw == 0 || ch == 0) return
        var w = cw
        var h = ch
        if (vw > 0 && vh > 0 && scaleMode != 2) {
            val videoRatio = vw.toFloat() / vh
            val boxRatio = cw.toFloat() / ch
            val fitWidth = if (scaleMode == 1) videoRatio < boxRatio else videoRatio > boxRatio
            if (fitWidth) { w = cw; h = (cw / videoRatio).toInt() } else { h = ch; w = (ch * videoRatio).toInt() }
        }
        val lp = surface.layoutParams as FrameLayout.LayoutParams
        if (lp.width != w || lp.height != h) {
            lp.width = w
            lp.height = h
            lp.gravity = android.view.Gravity.CENTER
            surface.layoutParams = lp
        }
    }

    private fun resolveUri(src: String): Uri {
        if (!src.startsWith("/")) return Uri.parse(src)
        // Prefer the media-library address, same as the built-in gallery
        try {
            val col = android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            context.contentResolver.query(col, arrayOf(android.provider.MediaStore.Video.Media._ID),
                android.provider.MediaStore.Video.Media.DATA + "=?", arrayOf(src), null)?.use { c ->
                if (c.moveToFirst()) return android.content.ContentUris.withAppendedId(col, c.getLong(0))
            }
        } catch (_: Exception) {
        }
        return Uri.fromFile(File(src))
    }

    override fun attach() {
        container.visibility = View.VISIBLE
    }
    override fun detach() {}

    override fun load(src: String, startMs: Long, decoderLevel: Int): Boolean {
        releasePlayer()
        subText.text = ""
        vw = 0; vh = 0
        val p = android.media.MediaPlayer()
        mp = p
        prepared = false
        return try {
            p.setDataSource(context, resolveUri(src))
            if (holderReady) p.setDisplay(surface.holder)
            p.setScreenOnWhilePlaying(true)
            p.setOnPreparedListener {
                prepared = true
                if (startMs > 0) seekInternal(startMs)
                applyVolume()
                applyRate()
                listener?.onLength(it.duration.toLong())
                it.start()
                listener?.onPlaying()
                handler.removeCallbacks(poller)
                handler.post(poller)
            }
            p.setOnVideoSizeChangedListener { _, w, h ->
                vw = w; vh = h
                relayout()
            }
            p.setOnInfoListener { _, what, _ ->
                when (what) {
                    android.media.MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START -> listener?.onVout(1)
                    android.media.MediaPlayer.MEDIA_INFO_BUFFERING_START -> listener?.onBuffering(true)
                    android.media.MediaPlayer.MEDIA_INFO_BUFFERING_END -> listener?.onBuffering(false)
                }
                false
            }
            p.setOnCompletionListener { listener?.onEnded() }
            p.setOnErrorListener { _, _, _ ->
                listener?.onError()
                true
            }
            p.setOnTimedTextListener { _, text -> subText.text = text?.text ?: "" }
            p.prepareAsync()
            true
        } catch (e: Exception) {
            releasePlayer()
            false
        }
    }

    private fun seekInternal(ms: Long) {
        val p = mp ?: return
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26) p.seekTo(ms, android.media.MediaPlayer.SEEK_CLOSEST_SYNC)
            else p.seekTo(ms.toInt())
        } catch (_: Exception) {
        }
    }

    private fun applyVolume() {
        try { mp?.setVolume(vol / 100f, vol / 100f) } catch (_: Exception) {}
    }

    private fun applyRate() {
        val p = mp ?: return
        if (!prepared || android.os.Build.VERSION.SDK_INT < 23 || rate == 1f && !p.isPlaying) return
        try {
            val wasPlaying = p.isPlaying
            p.playbackParams = p.playbackParams.setSpeed(rate)
            if (!wasPlaying) p.pause()
        } catch (_: Exception) {
        }
    }

    override fun play() {
        val p = mp ?: return
        try {
            if (prepared && !p.isPlaying) {
                p.start()
                listener?.onPlaying()
                handler.removeCallbacks(poller)
                handler.post(poller)
            }
        } catch (_: Exception) {
        }
    }

    override fun pause() {
        try {
            if (mp?.isPlaying == true) {
                mp?.pause()
                listener?.onPaused()
            }
        } catch (_: Exception) {
        }
    }

    override fun stop() {
        handler.removeCallbacks(poller)
        try { if (prepared) mp?.pause() } catch (_: Exception) {}
    }

    override val isPlaying: Boolean
        get() = try { mp?.isPlaying == true } catch (_: Exception) { false }
    override val time: Long
        get() = try { if (prepared) mp?.currentPosition?.toLong() ?: 0L else 0L } catch (_: Exception) { 0L }
    override fun setTime(ms: Long) {
        seekInternal(ms)
        listener?.onTime(ms)
    }
    override fun setRate(rate: Float) {
        this.rate = rate
        applyRate()
    }

    override val volume: Int get() = vol
    override fun setVolume(v: Int) {
        vol = v.coerceIn(0, 100)
        applyVolume()
    }
    override val maxVolume = 100

    override fun setVideoScale(mode: Int) {
        scaleMode = mode.coerceIn(0, 2)
        relayout()
    }
    override val scaleModes = intArrayOf(0, 1, 2)

    private fun tracks(type: Int): List<Int> {
        val info = try { mp?.trackInfo } catch (_: Exception) { null } ?: return emptyList()
        return info.indices.filter { info[it].trackType == type }
    }

    private fun trackName(i: Int, n: Int): String {
        val lang = try { mp?.trackInfo?.get(i)?.language } catch (_: Exception) { null }
        return if (lang.isNullOrEmpty() || lang == "und") "Track $n" else Locale(lang).displayLanguage
    }

    override val audioTracks: Array<TrackInfo>?
        get() = tracks(android.media.MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO)
            .mapIndexed { n, i -> TrackInfo(i, trackName(i, n + 1)) }.toTypedArray()
    override val audioTrack: Int
        get() = try {
            mp?.getSelectedTrack(android.media.MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO) ?: -1
        } catch (_: Exception) { -1 }
    override fun setAudioTrack(id: Int) {
        try { mp?.selectTrack(id) } catch (_: Exception) {}
    }

    override val spuTracks: Array<TrackInfo>?
        get() {
            val list = ArrayList<TrackInfo>()
            list.add(TrackInfo(-1, "Disable"))
            tracks(android.media.MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT)
                .forEachIndexed { n, i -> list.add(TrackInfo(i, trackName(i, n + 1))) }
            return list.toTypedArray()
        }
    override val spuTrack: Int
        get() = try {
            mp?.getSelectedTrack(android.media.MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT) ?: -1
        } catch (_: Exception) { -1 }
    override fun setSpuTrack(id: Int) {
        try {
            if (id < 0) {
                val cur = spuTrack
                if (cur >= 0) mp?.deselectTrack(cur)
                subText.text = ""
            } else mp?.selectTrack(id)
        } catch (_: Exception) {
        }
    }
    override fun addSubtitle(file: File) {
        val p = mp ?: return
        try {
            p.addTimedTextSource(file.absolutePath, android.media.MediaPlayer.MEDIA_MIMETYPE_TEXT_SUBRIP)
            tracks(android.media.MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT).lastOrNull()?.let { p.selectTrack(it) }
        } catch (_: Exception) {
        }
    }

    override val supportsDelay = false
    override val audioDelay: Long get() = 0
    override fun setAudioDelay(us: Long) {}
    override val spuDelay: Long get() = 0
    override fun setSpuDelay(us: Long) {}

    override val videoTracksCount: Int
        get() = tracks(android.media.MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_VIDEO).size

    override fun videoInfo(): String? = if (vw > 0) "${vw}×${vh}" else null

    private fun releasePlayer() {
        handler.removeCallbacks(poller)
        val p = mp ?: return
        mp = null
        prepared = false
        try { p.reset() } catch (_: Exception) {}
        try { p.release() } catch (_: Exception) {}
    }

    override fun release() {
        releasePlayer()
        handler.removeCallbacksAndMessages(null)
        surface.holder.removeCallback(this)
    }
}
