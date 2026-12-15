package com.vplayer.app

import android.Manifest
import android.content.ContentUris
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.InputType
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SearchView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.request.RequestOptions
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

data class VideoItem(
    val name: String,
    val src: String,          // file path (agar readable) warna content:// uri
    val contentUri: Uri,
    val duration: Long,
    val size: Long,
    val date: Long,
    val folder: String
)

data class FolderItem(val key: String, val name: String, val count: Int)

object Fmt {
    fun time(ms: Long): String {
        val s = ms.coerceAtLeast(0) / 1000
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, sec)
        else String.format(Locale.US, "%02d:%02d", m, sec)
    }

    fun size(b: Long): String {
        if (b <= 0) return ""
        val kb = b / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1 -> String.format(Locale.US, "%.2f GB", gb)
            mb >= 1 -> String.format(Locale.US, "%.1f MB", mb)
            else -> String.format(Locale.US, "%.0f KB", kb)
        }
    }
}

class MainActivity : AppCompatActivity() {

    companion object {
        private const val ALL = "\u0000all"
    }

    private lateinit var toolbar: MaterialToolbar
    private lateinit var recycler: RecyclerView
    private lateinit var empty: View
    private lateinit var emptyText: TextView
    private lateinit var emptyBtn: MaterialButton
    private lateinit var mainLoading: ProgressBar
    private lateinit var prefs: SharedPreferences

    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var allVideos: List<VideoItem> = emptyList()
    private var currentFolder: String? = null
    private var query = ""

    private val permission: String
        get() = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO
        else Manifest.permission.READ_EXTERNAL_STORAGE

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) loadVideos() else showEmpty(getString(R.string.need_permission), true)
        }

    private val openDoc =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) {
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) {
                }
                PlayerActivity.start(this, arrayListOf(uri.toString()), arrayListOf(displayName(uri)), 0)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("vplayer", MODE_PRIVATE)

        toolbar = findViewById(R.id.toolbar)
        recycler = findViewById(R.id.recycler)
        empty = findViewById(R.id.empty)
        emptyText = findViewById(R.id.empty_text)
        emptyBtn = findViewById(R.id.empty_btn)
        mainLoading = findViewById(R.id.main_loading)

        recycler.layoutManager = LinearLayoutManager(this)
        toolbar.inflateMenu(R.menu.main)
        toolbar.setOnMenuItemClickListener { onMenu(it) }
        toolbar.setNavigationOnClickListener { currentFolder = null; render() }

        val searchView = toolbar.menu.findItem(R.id.action_search).actionView as SearchView
        searchView.queryHint = getString(R.string.search_hint)
        searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(q: String?): Boolean = true
            override fun onQueryTextChange(q: String?): Boolean {
                query = q ?: ""
                render()
                return true
            }
        })

        emptyBtn.setOnClickListener { askPermission() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (currentFolder != null) {
                    currentFolder = null
                    render()
                } else {
                    finish()
                }
            }
        })

        if (hasPermission()) loadVideos() else askPermission()
    }

    override fun onResume() {
        super.onResume()
        // Watch-progress bars refresh
        recycler.adapter?.notifyDataSetChanged()
    }

    private fun hasPermission() =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun askPermission() = permLauncher.launch(permission)

    private fun onMenu(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_open -> openDoc.launch(arrayOf("video/*", "application/octet-stream", "application/x-matroska"))
            R.id.action_stream -> showStreamDialog()
            R.id.action_resume -> resumeLast()
            R.id.action_sort -> showSortDialog()
            R.id.action_refresh -> if (hasPermission()) loadVideos() else askPermission()
            else -> return false
        }
        return true
    }

    private fun loadVideos() {
        mainLoading.visibility = View.VISIBLE
        empty.visibility = View.GONE
        executor.execute {
            val out = ArrayList<VideoItem>()
            val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            val proj = arrayOf(
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.DATA,
                MediaStore.Video.Media.DURATION,
                MediaStore.Video.Media.SIZE,
                MediaStore.Video.Media.DATE_ADDED,
                MediaStore.Video.Media.BUCKET_DISPLAY_NAME
            )
            try {
                contentResolver.query(collection, proj, null, null, null)?.use { c ->
                    val iId = c.getColumnIndexOrThrow(proj[0])
                    val iName = c.getColumnIndexOrThrow(proj[1])
                    val iData = c.getColumnIndexOrThrow(proj[2])
                    val iDur = c.getColumnIndexOrThrow(proj[3])
                    val iSize = c.getColumnIndexOrThrow(proj[4])
                    val iDate = c.getColumnIndexOrThrow(proj[5])
                    val iBucket = c.getColumnIndexOrThrow(proj[6])
                    while (c.moveToNext()) {
                        val id = c.getLong(iId)
                        val uri = ContentUris.withAppendedId(collection, id)
                        val data: String? = c.getString(iData)
                        val src = if (data != null && File(data).canRead()) data else uri.toString()
                        val name = c.getString(iName) ?: data?.substringAfterLast('/') ?: "Video"
                        val folder = c.getString(iBucket)
                            ?: data?.let { File(it).parentFile?.name }
                            ?: "Other"
                        out.add(
                            VideoItem(
                                name, src, uri,
                                c.getLong(iDur), c.getLong(iSize), c.getLong(iDate), folder
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
            main.post {
                allVideos = out
                render()
            }
        }
    }

    private fun render() {
        mainLoading.visibility = View.GONE
        if (!hasPermission() && allVideos.isEmpty()) {
            showEmpty(getString(R.string.need_permission), true)
            return
        }
        if (allVideos.isEmpty()) {
            showEmpty(getString(R.string.no_videos), false)
            return
        }
        empty.visibility = View.GONE
        recycler.visibility = View.VISIBLE

        val q = query.trim()
        if (q.isNotEmpty()) {
            showVideos(getString(R.string.search), allVideos.filter { it.name.contains(q, ignoreCase = true) }, false)
            return
        }

        val f = currentFolder
        if (f == null) {
            toolbar.title = getString(R.string.app_name)
            toolbar.navigationIcon = null
            val folders = ArrayList<FolderItem>()
            folders.add(FolderItem(ALL, getString(R.string.all_videos), allVideos.size))
            allVideos.groupBy { it.folder }
                .toSortedMap(String.CASE_INSENSITIVE_ORDER)
                .forEach { (k, v) -> folders.add(FolderItem(k, k, v.size)) }
            recycler.adapter = FolderAdapter(folders) {
                currentFolder = it.key
                render()
            }
        } else {
            val list = if (f == ALL) allVideos else allVideos.filter { it.folder == f }
            showVideos(if (f == ALL) getString(R.string.all_videos) else f, list, true)
        }
    }

    private fun showVideos(title: String, list: List<VideoItem>, back: Boolean) {
        toolbar.title = title
        if (back) toolbar.setNavigationIcon(R.drawable.ic_back) else toolbar.navigationIcon = null
        val sorted = sortList(list)
        recycler.adapter = VideoAdapter(sorted, prefs) { pos -> play(sorted, pos) }
    }

    private fun sortList(list: List<VideoItem>): List<VideoItem> =
        when (prefs.getInt("sort", 0)) {
            1 -> list.sortedByDescending { it.date }
            2 -> list.sortedByDescending { it.size }
            3 -> list.sortedByDescending { it.duration }
            else -> list.sortedBy { it.name.lowercase(Locale.getDefault()) }
        }

    private fun showEmpty(msg: String, showButton: Boolean) {
        mainLoading.visibility = View.GONE
        recycler.visibility = View.GONE
        empty.visibility = View.VISIBLE
        emptyText.text = msg
        emptyBtn.visibility = if (showButton) View.VISIBLE else View.GONE
    }

    private fun play(list: List<VideoItem>, pos: Int) {
        if (pos < 0 || pos >= list.size) return
        PlayerActivity.start(
            this,
            ArrayList(list.map { it.src }),
            ArrayList(list.map { it.name }),
            pos
        )
    }

    private fun showSortDialog() {
        val items = arrayOf("Name (A–Z)", "Date (newest)", "Size (largest)", "Length (longest)")
        AlertDialog.Builder(this)
            .setTitle(R.string.sort)
            .setSingleChoiceItems(items, prefs.getInt("sort", 0)) { d, which ->
                prefs.edit().putInt("sort", which).apply()
                d.dismiss()
                render()
            }
            .show()
    }

    private fun showStreamDialog() {
        val et = EditText(this).apply {
            hint = "https://…/video.m3u8  •  .mp4  •  rtsp://"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(et)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.network_stream)
            .setView(box)
            .setPositiveButton(R.string.play) { _, _ ->
                val u = et.text.toString().trim()
                if (u.isNotEmpty()) {
                    PlayerActivity.start(this, arrayListOf(u), arrayListOf(u.substringAfterLast('/')), 0)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun resumeLast() {
        val u = prefs.getString("last_uri", null)
        if (u == null) {
            Toast.makeText(this, R.string.nothing_played, Toast.LENGTH_SHORT).show()
            return
        }
        val t = prefs.getString("last_title", null) ?: u.substringAfterLast('/')
        PlayerActivity.start(this, arrayListOf(u), arrayListOf(t), 0)
    }

    private fun displayName(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val n = c.getString(0)
                    if (!n.isNullOrEmpty()) return n
                }
            }
        } catch (_: Exception) {
        }
        return uri.lastPathSegment ?: "Video"
    }
}

class FolderAdapter(
    private val items: List<FolderItem>,
    private val onClick: (FolderItem) -> Unit
) : RecyclerView.Adapter<FolderAdapter.VH>() {

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val name: TextView = v.findViewById(R.id.name)
        val count: TextView = v.findViewById(R.id.count)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_folder, parent, false))

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(h: VH, position: Int) {
        val f = items[position]
        h.name.text = f.name
        h.count.text = h.itemView.resources.getQuantityString(R.plurals.videos, f.count, f.count)
        h.itemView.setOnClickListener { onClick(f) }
    }
}

class VideoAdapter(
    private val items: List<VideoItem>,
    private val prefs: SharedPreferences,
    private val onClick: (Int) -> Unit
) : RecyclerView.Adapter<VideoAdapter.VH>() {

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val thumb: ImageView = v.findViewById(R.id.thumb)
        val dur: TextView = v.findViewById(R.id.dur)
        val title: TextView = v.findViewById(R.id.title)
        val info: TextView = v.findViewById(R.id.info)
        val progress: ProgressBar = v.findViewById(R.id.progress)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_video, parent, false))

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(h: VH, position: Int) {
        val v = items[position]
        h.title.text = v.name
        val len = if (v.duration > 0) v.duration else prefs.getLong("len_" + v.src, 0)
        if (len > 0) {
            h.dur.visibility = View.VISIBLE
            h.dur.text = Fmt.time(len)
        } else {
            h.dur.visibility = View.GONE
        }
        val ext = v.name.substringAfterLast('.', "").uppercase(Locale.US)
        h.info.text = listOf(ext, Fmt.size(v.size), v.folder).filter { it.isNotEmpty() }.joinToString("  ·  ")

        val pos = prefs.getLong("pos_" + v.src, 0)
        if (pos > 0 && len > 0) {
            h.progress.visibility = View.VISIBLE
            h.progress.max = 1000
            h.progress.progress = (pos * 1000 / len).toInt().coerceIn(0, 1000)
        } else {
            h.progress.visibility = View.GONE
        }

        Glide.with(h.thumb)
            .load(v.contentUri)
            .apply(RequestOptions.frameOf(2_000_000L).centerCrop())
            .placeholder(R.drawable.thumb_placeholder)
            .into(h.thumb)

        h.itemView.setOnClickListener {
            val p = h.bindingAdapterPosition
            if (p != RecyclerView.NO_POSITION) onClick(p)
        }
    }
}
