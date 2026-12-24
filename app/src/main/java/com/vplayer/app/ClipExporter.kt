package com.vplayer.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import java.io.File

/**
 * Cuts a part of a video into a new MP4 (Android's Media3 Transformer, runs on the device)
 * and saves it to Movies/VPlayer Clips so it shows up in the gallery.
 */
@OptIn(UnstableApi::class)
class ClipExporter(private val context: Context) {

    interface Callback {
        fun onProgress(percent: Int)
        /** [where] is a readable location such as "Movies/VPlayer Clips/name.mp4" */
        fun onDone(uri: Uri?, where: String, withoutSound: Boolean)
        fun onError(message: String)
    }

    companion object {
        const val FOLDER = "VPlayer Clips"
    }

    private val handler = Handler(Looper.getMainLooper())
    private val holder = ProgressHolder()
    private var transformer: Transformer? = null
    private var callback: Callback? = null
    private var cancelled = false

    private val poll: Runnable = object : Runnable {
        override fun run() {
            val t = transformer ?: return
            try {
                if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                    callback?.onProgress(holder.progress)
                }
            } catch (_: Exception) {
            }
            handler.postDelayed(this, 300)
        }
    }

    fun start(src: String, title: String, startMs: Long, endMs: Long, cb: Callback) {
        callback = cb
        cancelled = false
        run(src, title, startMs, endMs, removeAudio = false)
    }

    private fun run(src: String, title: String, startMs: Long, endMs: Long, removeAudio: Boolean) {
        val uri = if (src.startsWith("/")) Uri.fromFile(File(src)) else Uri.parse(src)
        val item = MediaItem.Builder()
            .setUri(uri)
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(startMs)
                    .setEndPositionMs(endMs)
                    .build()
            )
            .build()
        val dir = File(context.cacheDir, "clips").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val out = File(dir, "clip.mp4")
        val name = fileName(title, startMs, endMs)

        val t = Transformer.Builder(context)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    handler.removeCallbacks(poll)
                    transformer = null
                    callback?.onProgress(100)
                    Thread {
                        val saved = try { publish(out, name) } catch (e: Exception) { null }
                        out.delete()
                        handler.post {
                            if (cancelled) return@post
                            if (saved != null) callback?.onDone(saved.first, saved.second, removeAudio)
                            else callback?.onError("Could not save the clip to Movies")
                        }
                    }.start()
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    handler.removeCallbacks(poll)
                    transformer = null
                    if (cancelled) return
                    if (!removeAudio && isAudioProblem(exportException)) {
                        // e.g. AC3/DTS sound this device can't convert: keep the picture, drop the sound
                        run(src, title, startMs, endMs, removeAudio = true)
                    } else {
                        callback?.onError(exportException.message ?: "Clip could not be made")
                    }
                }
            })
            .build()
        transformer = t
        val edited = EditedMediaItem.Builder(item).setRemoveAudio(removeAudio).build()
        try {
            t.start(edited, out.absolutePath)
            handler.removeCallbacks(poll)
            handler.post(poll)
        } catch (e: Exception) {
            transformer = null
            callback?.onError(e.message ?: "Clip could not be made")
        }
    }

    private fun isAudioProblem(e: ExportException): Boolean {
        val msg = (e.message ?: "") + " " + (e.cause?.message ?: "")
        return msg.contains("audio", true) || e.errorCode == ExportException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
                e.errorCode == ExportException.ERROR_CODE_ENCODING_FORMAT_UNSUPPORTED ||
                e.errorCode == ExportException.ERROR_CODE_DECODER_INIT_FAILED
    }

    fun cancel() {
        cancelled = true
        handler.removeCallbacks(poll)
        try { transformer?.cancel() } catch (_: Exception) {}
        transformer = null
        callback = null
    }

    val isRunning: Boolean get() = transformer != null

    private fun fileName(title: String, startMs: Long, endMs: Long): String {
        val base = title.substringBeforeLast('.')
            .replace(Regex("[^\\p{L}\\p{N} ._-]"), " ")
            .replace(Regex("\\s+"), " ").trim().take(60).ifEmpty { "Video" }
        fun t(ms: Long): String {
            val s = ms / 1000
            return if (s >= 3600) String.format("%d-%02d-%02d", s / 3600, (s % 3600) / 60, s % 60)
            else String.format("%02d-%02d", s / 60, s % 60)
        }
        var name = "$base clip ${t(startMs)} to ${t(endMs)}.mp4"
        // don't overwrite an older clip with the same name
        if (Build.VERSION.SDK_INT < 29) {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), FOLDER)
            var n = 2
            while (File(dir, name).exists()) name = "$base clip ${t(startMs)} to ${t(endMs)} ${n++}.mp4"
        }
        return name
    }

    /** Copies the finished clip into the shared Movies folder. Returns (content uri, readable location). */
    private fun publish(file: File, name: String): Pair<Uri?, String>? {
        if (!file.exists() || file.length() == 0L) return null
        val resolver = context.contentResolver
        val where = Environment.DIRECTORY_MOVIES + "/" + FOLDER + "/" + name
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/" + FOLDER)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            resolver.openOutputStream(uri)?.use { o -> file.inputStream().use { it.copyTo(o) } } ?: return null
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return uri to where
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), FOLDER)
            dir.mkdirs()
            val dest = File(dir, name)
            file.inputStream().use { i -> dest.outputStream().use { i.copyTo(it) } }
            val values = ContentValues().apply {
                @Suppress("DEPRECATION")
                put(MediaStore.Video.Media.DATA, dest.absolutePath)
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.SIZE, dest.length())
                put(MediaStore.Video.Media.DATE_ADDED, System.currentTimeMillis() / 1000)
            }
            val uri = try { resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) } catch (_: Exception) { null }
            return uri to where
        }
    }
}
