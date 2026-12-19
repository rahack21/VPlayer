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
import android.text.format.DateFormat
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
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
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import java.io.File
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

data class VideoItem(
    val name: String,
    val src: String,          // readable file path, otherwise a content:// uri
    val contentUri: Uri,
    val duration: Long,
    val size: Long,
    val date: Long,
    val folder: String,
    val width: Int,
    val height: Int
)

data class FolderItem(val key: String, val name: String, val count: Int, val size: Long)

data class ContinueItem(
    val src: String,
    val title: String,
    val pos: Long,
    val len: Long,
    val time: Long,
    val thumb: Any?,
    val video: VideoItem?
)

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

    fun ext(name: String): String = name.substringAfterLast('.', "").uppercase(Locale.US)
}

class MainActivity : AppCompatActivity() {

    companion object {
        private const val ALL = "\u0000all"
    }

    private lateinit var toolbar: MaterialToolbar
    private lateinit var swipe: SwipeRefreshLayout
    private lateinit var recycler: RecyclerView
    private lateinit var empty: View
    private lateinit var emptyText: TextView
    private lateinit var emptyBtn: MaterialButton
    private lateinit var mainLoading: ProgressBar
    private lateinit var prefs: SharedPreferences
    private var searchItem: MenuItem? = null

    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var allVideos: List<VideoItem> = emptyList()
    private var currentFolder: String? = null
    private var query = ""
    private var loadedOnce = false
    private var themeStamp = 0L
    private var isTv = false
    private var lastScreen = ""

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

    // =====================================================================
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Ui.applyTheme(this)
        setContentView(R.layout.activity_main)
        prefs = Ui.prefs(this)
        themeStamp = Ui.themeStamp(this)
        isTv = Ui.isTv(this)

        toolbar = findViewById(R.id.toolbar)
        swipe = findViewById(R.id.swipe)
        recycler = findViewById(R.id.recycler)
        empty = findViewById(R.id.empty)
        emptyText = findViewById(R.id.empty_text)
        emptyBtn = findViewById(R.id.empty_btn)
        mainLoading = findViewById(R.id.main_loading)

        recycler.layoutManager = LinearLayoutManager(this)
        toolbar.inflateMenu(R.menu.main)
        toolbar.setOnMenuItemClickListener { onMenu(it) }
        toolbar.setNavigationOnClickListener { goHome() }

        searchItem = toolbar.menu.findItem(R.id.action_search)
        val searchView = searchItem?.actionView as? SearchView
        searchView?.queryHint = getString(R.string.search_hint)
        searchView?.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(q: String?): Boolean = true
            override fun onQueryTextChange(q: String?): Boolean {
                query = q ?: ""
                render()
                return true
            }
        })

        swipe.setColorSchemeColors(themeColor(androidx.appcompat.R.attr.colorPrimary))
        swipe.setOnChildScrollUpCallback { _, _ -> recycler.canScrollVertically(-1) }
        swipe.isEnabled = !isTv   // no pull-to-refresh with a remote (use Menu → Refresh)
        swipe.setOnRefreshListener {
            if (hasPermission()) loadVideos() else {
                swipe.isRefreshing = false
                askPermission()
            }
        }

        emptyBtn.setOnClickListener { askPermission() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val s = searchItem
                when {
                    s != null && s.isActionViewExpanded -> s.collapseActionView()
                    currentFolder != null -> goHome()
                    else -> finish()
                }
            }
        })

        if (hasPermission()) loadVideos() else askPermission()
    }

    override fun onResume() {
        super.onResume()
        if (Ui.themeStamp(this) != themeStamp) {
            recreate()
            return
        }
        updateLayoutMenu()
        if (!loadedOnce) return
        // Refresh Continue watching and progress bars
        if (currentFolder == null && query.isBlank()) render()
        else recycler.adapter?.notifyDataSetChanged()
    }

    private fun themeColor(attr: Int): Int {
        val tv = android.util.TypedValue()
        theme.resolveAttribute(attr, tv, true)
        return tv.data
    }

    private fun hasPermission() =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun askPermission() = permLauncher.launch(permission)

    private fun isGrid() = prefs.getString("library_layout", "list") == "grid"
    private fun showThumbs() = prefs.getBoolean("show_thumbs", true)

    private fun updateLayoutMenu() {
        toolbar.menu.findItem(R.id.action_layout)?.title =
            getString(if (isGrid()) R.string.list_view else R.string.grid_view)
    }

    private fun onMenu(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_open -> try {
                openDoc.launch(arrayOf("video/*", "application/octet-stream", "application/x-matroska"))
            } catch (e: Exception) {
                // Many TVs have no system file picker
                Toast.makeText(this, R.string.no_picker, Toast.LENGTH_LONG).show()
            }
            R.id.action_settings -> startActivity(Intent(this, SettingsActivity::class.java))
            R.id.action_layout -> {
                prefs.edit().putString("library_layout", if (isGrid()) "list" else "grid").apply()
                updateLayoutMenu()
                render()
            }
            R.id.action_stream -> showStreamDialog()
            R.id.action_resume -> resumeLast()
            R.id.action_sort -> showSortDialog()
            R.id.action_refresh -> if (hasPermission()) loadVideos() else askPermission()
            else -> return false
        }
        return true
    }

    private fun goHome() {
        currentFolder = null
        render()
    }

    // =====================================================================
    // Data
    private fun loadVideos() {
        if (!swipe.isRefreshing && allVideos.isEmpty()) mainLoading.visibility = View.VISIBLE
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
                MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
                MediaStore.Video.Media.WIDTH,
                MediaStore.Video.Media.HEIGHT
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
                    val iW = c.getColumnIndexOrThrow(proj[7])
                    val iH = c.getColumnIndexOrThrow(proj[8])
                    while (c.moveToNext()) {
                        val id = c.getLong(iId)
                        val uri = ContentUris.withAppendedId(collection, id)
                        val data: String? = c.getString(iData)
                        val src = if (data != null && File(data).canRead()) data else uri.toString()
                        val name = c.getString(iName) ?: data?.substringAfterLast('/') ?: "Video"
                        val folder = folderLabel(c.getString(iBucket), data)
                        out.add(
                            VideoItem(
                                name, src, uri,
                                c.getLong(iDur), c.getLong(iSize), c.getLong(iDate), folder,
                                c.getInt(iW), c.getInt(iH)
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
            // Some TVs don't add every file to the media list (new copies, AVI/VOB/TS…).
            // Walk the folders ourselves so no video is missing.
            try {
                scanFolders(out)
            } catch (e: Exception) {
                e.printStackTrace()
            }
            main.post {
                allVideos = out
                loadedOnce = true
                swipe.isRefreshing = false
                render()
            }
        }
    }

    private val videoExt = setOf(
        "mp4", "m4v", "mkv", "avi", "mov", "wmv", "asf", "flv", "f4v", "webm", "3gp", "3g2",
        "ts", "m2ts", "mts", "mpg", "mpeg", "m2v", "vob", "ogv", "rm", "rmvb", "divx", "mxf"
    )

    /** Storage roots: internal storage, SD cards and USB drives. */
    private fun storageRoots(): List<File> {
        val roots = LinkedHashSet<File>()
        try {
            for (d in getExternalFilesDirs(null)) {
                val p = d?.absolutePath ?: continue
                val i = p.indexOf("/Android/data")
                if (i > 0) roots.add(File(p.substring(0, i)))
            }
        } catch (_: Exception) {
        }
        try {
            File("/storage").listFiles()?.forEach { f ->
                if (f.isDirectory && f.canRead() && f.name != "self" && f.name != "emulated") roots.add(f)
            }
        } catch (_: Exception) {
        }
        for (p in listOf("/mnt/usb", "/mnt/usbdisk", "/mnt/sdcard/usb", "/mnt/udisk")) {
            val f = File(p)
            if (f.isDirectory && f.canRead()) roots.add(f)
        }
        return roots.toList()
    }

    private fun scanFolders(out: ArrayList<VideoItem>) {
        val known = HashSet<String>()
        out.forEach { known.add(if (it.src.startsWith("/")) it.src else it.name + "|" + it.size) }
        // MediaStore entries that came back as content:// still count as known by name+size
        val found = ArrayList<String>()
        var visited = 0
        fun walk(dir: File, depth: Int) {
            if (depth > 8 || visited > 30000) return
            val list = try { dir.listFiles() } catch (_: Exception) { null } ?: return
            if (list.any { it.name == ".nomedia" } && depth > 0) return
            for (f in list) {
                visited++
                val name = f.name
                if (name.startsWith(".")) continue
                if (f.isDirectory) {
                    if (depth == 0 && name == "Android") continue
                    walk(f, depth + 1)
                } else {
                    val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
                    if (ext !in videoExt) continue
                    val path = f.absolutePath
                    if (path in known || (name + "|" + f.length()) in known) continue
                    if (!f.canRead()) continue
                    known.add(path)
                    found.add(path)
                    val parent = f.parentFile
                    out.add(
                        VideoItem(
                            name, path, Uri.fromFile(f), 0L, f.length(), f.lastModified() / 1000,
                            folderLabel(parent?.name, path), 0, 0
                        )
                    )
                }
            }
        }
        for (root in storageRoots()) walk(root, 0)
        // Ask Android to index them, so next time they get length and resolution too
        if (found.isNotEmpty()) {
            try {
                android.media.MediaScannerConnection.scanFile(applicationContext, found.toTypedArray(), null, null)
            } catch (_: Exception) {
            }
        }
    }

    private fun continueItems(): List<ContinueItem> {
        val bySrc = allVideos.associateBy { it.src }
        val out = ArrayList<ContinueItem>()
        for ((k, v) in prefs.all) {
            if (!k.startsWith("pos_")) continue
            val pos = v as? Long ?: continue
            val src = k.removePrefix("pos_")
            val len = prefs.getLong("len_$src", 0)
            if (len <= 0 || pos <= 0) continue
            if (src.startsWith("/") && !File(src).exists()) continue
            val video = bySrc[src]
            val title = prefs.getString("title_$src", null) ?: video?.name ?: src.substringAfterLast('/')
            val thumb: Any? = when {
                video != null -> video.contentUri
                src.startsWith("/") -> File(src)
                src.startsWith("content://") -> Uri.parse(src)
                else -> null
            }
            out.add(ContinueItem(src, title, pos, len, prefs.getLong("time_$src", 0), thumb, video))
        }
        return out.sortedByDescending { it.time }.take(15)
    }

    // =====================================================================
    // Screens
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
            val found = allVideos.filter { it.name.contains(q, ignoreCase = true) }
            showVideos(getString(R.string.search), found, false)
            if (found.isEmpty()) showEmpty(getString(R.string.no_results), false)
            return
        }

        val f = currentFolder
        if (f == null) showHome()
        else {
            val list = if (f == ALL) allVideos else allVideos.filter { it.folder == f }
            showVideos(if (f == ALL) getString(R.string.all_videos) else f, list, true)
        }
    }

    private fun showHome() {
        toolbar.title = getString(R.string.app_name)
        toolbar.subtitle = null
        toolbar.navigationIcon = null

        val folders = ArrayList<FolderItem>()
        folders.add(FolderItem(ALL, getString(R.string.all_videos), allVideos.size, allVideos.sumOf { it.size }))
        allVideos.groupBy { it.folder }
            .toSortedMap(String.CASE_INSENSITIVE_ORDER)
            .forEach { (k, v) -> folders.add(FolderItem(k, k, v.size, v.sumOf { it.size })) }

        val stats = resources.getQuantityString(R.plurals.videos, allVideos.size, allVideos.size) +
                "  ·  " + Fmt.size(allVideos.sumOf { it.size }) +
                "  ·  " + (folders.size - 1) + " folders"
        val cont = if (prefs.getBoolean("show_continue", true)) continueItems() else emptyList()

        val header = HomeHeaderAdapter(stats, cont, showThumbs(),
            onPlay = { playContinue(it) },
            onMore = { showContinueSheet(it) })
        val folderAdapter = FolderAdapter(folders) {
            currentFolder = it.key
            render()
        }
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.setPadding(if (isTv) dp(24) else 0, 0, if (isTv) dp(24) else 0, dp(24))
        recycler.adapter = ConcatAdapter(header, folderAdapter)
        focusFirst("home")
    }

    private fun showVideos(title: String, list: List<VideoItem>, back: Boolean) {
        toolbar.title = title
        toolbar.subtitle = resources.getQuantityString(R.plurals.videos, list.size, list.size)
        if (back) {
            toolbar.setNavigationIcon(R.drawable.ic_back)
        } else toolbar.navigationIcon = null

        val sorted = sortList(list)
        val grid = isGrid()
        recycler.layoutManager = if (grid) {
            val wDp = resources.configuration.screenWidthDp
            GridLayoutManager(this, (wDp / 180).coerceAtLeast(2))
        } else LinearLayoutManager(this)
        val side = if (isTv) dp(28) else if (grid) dp(6) else 0
        recycler.setPadding(side, if (grid) dp(4) else 0, side, dp(24))

        recycler.adapter = VideoAdapter(sorted, prefs, grid, showThumbs(),
            onClick = { pos -> play(sorted, pos) },
            onMore = { showVideoSheet(it, sorted) })
        focusFirst("videos:" + title + ":" + grid)
    }

    /** On TV, put the remote's focus on the first item whenever a new screen opens. */
    private fun focusFirst(screen: String) {
        if (!isTv || screen == lastScreen) return
        lastScreen = screen
        recycler.scrollToPosition(0)
        recycler.post { recycler.requestFocus() }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun sortList(list: List<VideoItem>): List<VideoItem> =
        when (prefs.getInt("sort", 0)) {
            1 -> list.sortedByDescending { it.date }
            2 -> list.sortedByDescending { it.size }
            3 -> list.sortedByDescending { it.duration }
            else -> list.sortedBy { it.name.lowercase(Locale.getDefault()) }
        }

    private fun showEmpty(msg: String, showButton: Boolean) {
        mainLoading.visibility = View.GONE
        swipe.isRefreshing = false
        empty.visibility = View.VISIBLE
        emptyText.text = msg
        emptyBtn.visibility = if (showButton) View.VISIBLE else View.GONE
        if (showButton || allVideos.isEmpty()) recycler.visibility = View.GONE
    }

    // =====================================================================
    // Play
    private fun play(list: List<VideoItem>, pos: Int) {
        if (pos < 0 || pos >= list.size) return
        PlayerActivity.start(
            this,
            ArrayList(list.map { it.src }),
            ArrayList(list.map { it.name }),
            pos
        )
    }

    private fun playContinue(c: ContinueItem) {
        val v = c.video
        if (v != null) {
            val list = sortList(allVideos.filter { it.folder == v.folder })
            val idx = list.indexOfFirst { it.src == v.src }
            if (idx >= 0) {
                play(list, idx)
                return
            }
        }
        PlayerActivity.start(this, arrayListOf(c.src), arrayListOf(c.title), 0)
    }

    // =====================================================================
    // Bottom sheet (long-press / ⋮)
    private fun showVideoSheet(v: VideoItem, list: List<VideoItem>) {
        val q = Ui.quality(v.width, v.height)
        val details = buildString {
            append("Format: ").append(Fmt.ext(v.name))
            if (v.width > 0) append("  ·  ").append(if (q.isNotEmpty()) "$q " else "")
                .append("(").append(v.width).append("×").append(v.height).append(")")
            append("\nSize: ").append(Fmt.size(v.size))
            if (v.duration > 0) append("   Length: ").append(Fmt.time(v.duration))
            if (v.date > 0) append("\nAdded: ").append(DateFormat.getMediumDateFormat(this@MainActivity).format(Date(v.date * 1000)))
            append("\n").append(if (v.src.startsWith("/")) v.src else v.folder)
        }
        showSheet(v.name, details, v.src, v.contentUri) { fromStart ->
            if (fromStart) prefs.edit().remove("pos_${v.src}").apply()
            play(list, list.indexOf(v))
        }
    }

    private fun showContinueSheet(c: ContinueItem) {
        val details = "Stopped at: " + Fmt.time(c.pos) + " / " + Fmt.time(c.len) +
                "\n" + (if (c.src.startsWith("/")) c.src else c.video?.folder ?: c.src)
        val shareUri = c.video?.contentUri ?: if (c.src.startsWith("content://")) Uri.parse(c.src) else null
        showSheet(c.title, details, c.src, shareUri) { fromStart ->
            if (fromStart) prefs.edit().remove("pos_${c.src}").apply()
            playContinue(c)
        }
    }

    private fun showSheet(title: String, details: String, src: String, shareUri: Uri?, onPlay: (Boolean) -> Unit) {
        val d = BottomSheetDialog(this)
        val v = LayoutInflater.from(this).inflate(R.layout.sheet_video, null, false)
        v.findViewById<TextView>(R.id.sheet_title).text = title
        v.findViewById<TextView>(R.id.sheet_details).text = details
        v.findViewById<View>(R.id.row_play).setOnClickListener { d.dismiss(); onPlay(false) }

        val hasPos = prefs.contains("pos_$src")
        val restart = v.findViewById<View>(R.id.row_restart)
        restart.visibility = if (hasPos) View.VISIBLE else View.GONE
        restart.setOnClickListener { d.dismiss(); onPlay(true) }

        val share = v.findViewById<View>(R.id.row_share)
        val canShare = shareUri != null && shareUri.scheme == "content"
        share.visibility = if (canShare) View.VISIBLE else View.GONE
        share.setOnClickListener {
            d.dismiss()
            if (shareUri != null) {
                val i = Intent(Intent.ACTION_SEND)
                    .setType("video/*")
                    .putExtra(Intent.EXTRA_STREAM, shareUri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                try {
                    startActivity(Intent.createChooser(i, getString(R.string.share)))
                } catch (_: Exception) {
                }
            }
        }

        val forget = v.findViewById<View>(R.id.row_forget)
        forget.visibility = if (hasPos) View.VISIBLE else View.GONE
        forget.setOnClickListener {
            d.dismiss()
            prefs.edit().remove("pos_$src").remove("time_$src").apply()
            if (currentFolder == null && query.isBlank()) render() else recycler.adapter?.notifyDataSetChanged()
        }

        d.setContentView(v)
        d.setOnShowListener {
            // Open fully (TV / landscape screens are short, the options were hidden below the edge)
            d.behavior.skipCollapsed = true
            d.behavior.state = BottomSheetBehavior.STATE_EXPANDED
            if (isTv) v.findViewById<View>(R.id.row_play).requestFocus()
        }
        d.show()
    }

    /** USB drives and SD cards show up as a volume ID like "F804A0C604A08968" – give them a readable name. */
    private fun folderLabel(bucket: String?, path: String?): String {
        val volumeId = Regex("^[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}$|^[0-9A-Fa-f]{12,16}$")
        val name = bucket ?: path?.let { File(it).parentFile?.name } ?: return "Other"
        if (!volumeId.matches(name)) return name
        val label = if (path != null && path.contains("/usb", true)) "USB drive" else "USB / SD card"
        return label + " (" + name.take(4).uppercase(Locale.US) + ")"
    }

    // =====================================================================
    // Dialogs
    private fun showSortDialog() {
        val items = arrayOf("Name (A–Z)", "Date (newest first)", "Size (largest first)", "Length (longest first)")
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

// =========================================================================
// Adapters

class HomeHeaderAdapter(
    private val stats: String,
    private val items: List<ContinueItem>,
    private val showThumbs: Boolean,
    private val onPlay: (ContinueItem) -> Unit,
    private val onMore: (ContinueItem) -> Unit
) : RecyclerView.Adapter<HomeHeaderAdapter.VH>() {

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val stats: TextView = v.findViewById(R.id.stats)
        val box: View = v.findViewById(R.id.continue_box)
        val list: RecyclerView = v.findViewById(R.id.continue_list)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val vh = VH(LayoutInflater.from(parent.context).inflate(R.layout.header_home, parent, false))
        vh.list.layoutManager = LinearLayoutManager(parent.context, LinearLayoutManager.HORIZONTAL, false)
        return vh
    }

    override fun getItemCount(): Int = 1

    override fun onBindViewHolder(h: VH, position: Int) {
        h.stats.text = stats
        h.box.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        h.list.adapter = ContinueAdapter(items, showThumbs, onPlay, onMore)
    }
}

class ContinueAdapter(
    private val items: List<ContinueItem>,
    private val showThumbs: Boolean,
    private val onPlay: (ContinueItem) -> Unit,
    private val onMore: (ContinueItem) -> Unit
) : RecyclerView.Adapter<ContinueAdapter.VH>() {

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val thumb: ImageView = v.findViewById(R.id.thumb)
        val dur: TextView = v.findViewById(R.id.dur)
        val title: TextView = v.findViewById(R.id.title)
        val info: TextView = v.findViewById(R.id.info)
        val progress: ProgressBar = v.findViewById(R.id.progress)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_continue, parent, false))
            .also { Ui.focusEffect(it.itemView) }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(h: VH, position: Int) {
        val c = items[position]
        h.title.text = c.title
        h.dur.text = Fmt.time(c.len)
        h.info.text = Fmt.time(c.len - c.pos) + " left"
        h.progress.visibility = View.VISIBLE
        h.progress.max = 1000
        h.progress.progress = (c.pos * 1000 / c.len).toInt().coerceIn(0, 1000)
        Ui.loadThumb(h.thumb, c.thumb, showThumbs)
        h.itemView.setOnClickListener { onPlay(c) }
        h.itemView.setOnLongClickListener { onMore(c); true }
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
            .also { Ui.focusEffect(it.itemView, 1.02f) }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(h: VH, position: Int) {
        val f = items[position]
        h.name.text = f.name
        val cnt = h.itemView.resources.getQuantityString(R.plurals.videos, f.count, f.count)
        h.count.text = if (f.size > 0) cnt + "  ·  " + Fmt.size(f.size) else cnt
        h.itemView.setOnClickListener { onClick(f) }
    }
}

class VideoAdapter(
    private val items: List<VideoItem>,
    private val prefs: SharedPreferences,
    private val grid: Boolean,
    private val showThumbs: Boolean,
    private val onClick: (Int) -> Unit,
    private val onMore: (VideoItem) -> Unit
) : RecyclerView.Adapter<VideoAdapter.VH>() {

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val thumb: ImageView = v.findViewById(R.id.thumb)
        val dur: TextView = v.findViewById(R.id.dur)
        val badge: TextView = v.findViewById(R.id.badge)
        val title: TextView = v.findViewById(R.id.title)
        val info: TextView = v.findViewById(R.id.info)
        val progress: ProgressBar = v.findViewById(R.id.progress)
        val more: ImageButton = v.findViewById(R.id.btn_more)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val layout = if (grid) R.layout.item_video_grid else R.layout.item_video
        val vh = VH(LayoutInflater.from(parent.context).inflate(layout, parent, false))
        if (grid) Ui.focusEffect(vh.itemView)
        return vh
    }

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

        val q = Ui.quality(v.width, v.height)
        h.badge.visibility = if (q.isNotEmpty()) View.VISIBLE else View.GONE
        h.badge.text = q

        h.info.text = if (grid) listOf(Fmt.ext(v.name), Fmt.size(v.size)).filter { it.isNotEmpty() }.joinToString("  ·  ")
        else listOf(Fmt.ext(v.name), Fmt.size(v.size), v.folder).filter { it.isNotEmpty() }.joinToString("  ·  ")

        val pos = prefs.getLong("pos_" + v.src, 0)
        if (pos > 0 && len > 0) {
            h.progress.visibility = View.VISIBLE
            h.progress.max = 1000
            h.progress.progress = (pos * 1000 / len).toInt().coerceIn(0, 1000)
        } else {
            h.progress.visibility = View.GONE
        }

        Ui.loadThumb(h.thumb, v.contentUri, showThumbs)

        h.itemView.setOnClickListener {
            val p = h.bindingAdapterPosition
            if (p != RecyclerView.NO_POSITION) onClick(p)
        }
        h.itemView.setOnLongClickListener { onMore(v); true }
        h.more.setOnClickListener { onMore(v) }
    }
}
