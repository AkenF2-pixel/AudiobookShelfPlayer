package com.example.audiobook

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.LruCache
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

data class Book(val id: String, val title: String, val files: List<Uri>, val durs: List<Long>)

private val AUDIO_EXT = setOf("m4b", "m4a", "mp3", "opus", "ogg", "flac", "aac", "wav")

fun scanLibraryTree(ctx: Context, root: Uri): List<LibraryEntry> {
    val dir = DocumentFile.fromTreeUri(ctx, root) ?: return emptyList()
    val cache = ctx.getSharedPreferences("ab", 0)
    val dontMergeM4b = cache.getBoolean("pref_dont_merge_m4b", false)
    val cacheEdit = cache.edit()
    var cacheChanged = false

    fun dur(u: Uri): Long {
        val k = "dur_$u"
        val cached = cache.getLong(k, -1)
        if (cached >= 0) return cached
        val d = try {
            val m = MediaMetadataRetriever()
            m.setDataSource(ctx, u)
            val v = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L
            m.release()
            v
        } catch (_: Exception) {
            0L
        }
        cacheEdit.putLong(k, d)
        cacheChanged = true
        return d
    }

    fun isAudio(f: DocumentFile) = f.isFile &&
        (f.type?.startsWith("audio") == true || f.name?.substringAfterLast('.', "")?.lowercase() in AUDIO_EXT)

    fun isM4b(f: DocumentFile) = f.isFile &&
        f.name?.substringAfterLast('.', "")?.lowercase() == "m4b"

    fun collectAudio(d: DocumentFile): List<Uri> =
        d.listFiles().sortedBy { it.name?.lowercase() }.flatMap {
            if (it.isDirectory) collectAudio(it) else if (isAudio(it)) listOf(it.uri) else emptyList()
        }

    fun scanDir(d: DocumentFile, depth: Int): List<LibraryEntry> {
        val out = mutableListOf<LibraryEntry>()
        for (f in d.listFiles().sortedBy { it.name?.lowercase() }) {
            if (f.isDirectory) {
                val children = f.listFiles()
                val directAudio = children.filter { isAudio(it) }.sortedBy { it.name?.lowercase() }
                val subDirs = children.filter { it.isDirectory }

                if (dontMergeM4b) {
                    val m4bFiles = directAudio.filter { isM4b(it) }
                    val nonM4bAudio = directAudio.filter { !isM4b(it) }

                    for (m4b in m4bFiles) {
                        out += LibraryEntry.BookEntry(
                            Book(m4b.uri.toString(), (m4b.name ?: "?").substringBeforeLast('.'), listOf(m4b.uri), listOf(dur(m4b.uri)))
                        )
                    }

                    if (nonM4bAudio.isNotEmpty()) {
                        out += LibraryEntry.BookEntry(
                            Book(f.uri.toString(), f.name ?: "?", nonM4bAudio.map { it.uri }, nonM4bAudio.map { dur(it.uri) })
                        )
                    }

                    if (subDirs.isNotEmpty()) {
                        val nested = scanDir(f, depth + 1)
                        if (nested.isNotEmpty()) {
                            if (m4bFiles.isEmpty() && nonM4bAudio.isEmpty() && depth < 3) {
                                out += LibraryEntry.FolderEntry(f.uri.toString(), f.name ?: "?", nested)
                            } else {
                                out += nested
                            }
                        }
                    }
                } else {
                    if (directAudio.isEmpty() && subDirs.isNotEmpty() && depth < 3) {
                        val nested = scanDir(f, depth + 1)
                        if (nested.isNotEmpty()) {
                            out += LibraryEntry.FolderEntry(f.uri.toString(), f.name ?: "?", nested)
                        }
                    } else {
                        val files = collectAudio(f)
                        if (files.isNotEmpty()) {
                            out += LibraryEntry.BookEntry(Book(f.uri.toString(), f.name ?: "?", files, files.map(::dur)))
                        }
                    }
                }
            } else if (isAudio(f)) {
                out += LibraryEntry.BookEntry(
                    Book(f.uri.toString(), (f.name ?: "?").substringBeforeLast('.'), listOf(f.uri), listOf(dur(f.uri)))
                )
            }
        }
        return out
    }

    val result = scanDir(dir, 0)
    if (cacheChanged) cacheEdit.apply()
    return result
}

fun saveCachedLibrary(ctx: Context, entries: List<LibraryEntry>) {
    try {
        val json = JSONArray()
        fun toJson(e: LibraryEntry): JSONObject {
            val obj = JSONObject()
            when (e) {
                is LibraryEntry.BookEntry -> {
                    obj.put("type", "book")
                    val b = e.book
                    obj.put("id", b.id)
                    obj.put("title", b.title)
                    obj.put("files", JSONArray(b.files.map { it.toString() }))
                    obj.put("durs", JSONArray(b.durs))
                }
                is LibraryEntry.FolderEntry -> {
                    obj.put("type", "folder")
                    obj.put("id", e.id)
                    obj.put("name", e.name)
                    val children = JSONArray()
                    for (c in e.children) children.put(toJson(c))
                    obj.put("children", children)
                }
            }
            return obj
        }
        for (e in entries) json.put(toJson(e))
        File(ctx.filesDir, "library_cache.json").writeText(json.toString())
    } catch (_: Exception) {}
}

fun loadCachedLibrary(ctx: Context): List<LibraryEntry> {
    val file = File(ctx.filesDir, "library_cache.json")
    if (!file.exists()) return emptyList()
    return try {
        val json = JSONArray(file.readText())
        fun parseEntry(obj: JSONObject): LibraryEntry? {
            return when (obj.optString("type")) {
                "book" -> {
                    val id = obj.getString("id")
                    val title = obj.getString("title")
                    val filesArr = obj.getJSONArray("files")
                    val files = List(filesArr.length()) { Uri.parse(filesArr.getString(it)) }
                    val dursArr = obj.getJSONArray("durs")
                    val durs = List(dursArr.length()) { dursArr.getLong(it) }
                    LibraryEntry.BookEntry(Book(id, title, files, durs))
                }
                "folder" -> {
                    val id = obj.getString("id")
                    val name = obj.getString("name")
                    val childrenArr = obj.getJSONArray("children")
                    val children = List(childrenArr.length()) { parseEntry(childrenArr.getJSONObject(it)) }.filterNotNull()
                    LibraryEntry.FolderEntry(id, name, children)
                }
                else -> null
            }
        }
        List(json.length()) { parseEntry(json.getJSONObject(it)) }.filterNotNull()
    } catch (_: Exception) {
        emptyList()
    }
}

private fun allBooksFromEntries(entries: List<LibraryEntry>): List<Book> {
    val out = mutableListOf<Book>()
    for (e in entries) {
        when (e) {
            is LibraryEntry.BookEntry -> out += e.book
            is LibraryEntry.FolderEntry -> out += allBooksFromEntries(e.children)
        }
    }
    return out
}

fun loadCover(ctx: Context, uri: Uri): Bitmap? = try {
    val r = MediaMetadataRetriever()
    r.setDataSource(ctx, uri)
    val b = r.embeddedPicture
    r.release()
    b?.let { BitmapFactory.decodeByteArray(it, 0, it.size, BitmapFactory.Options().apply { inSampleSize = 2 }) }
} catch (_: Exception) {
    null
}

object CoverManager {
    private val memoryCache = LruCache<String, Bitmap>(32 * 1024 * 1024)

    fun getCover(ctx: Context, bookId: String, uri: Uri): Bitmap? {
        memoryCache.get(bookId)?.let { return it }

        val file = File(ctx.filesDir, "cover_${hash(bookId)}.jpg")
        if (file.exists()) {
            try {
                val bmp = BitmapFactory.decodeFile(file.absolutePath)
                if (bmp != null) {
                    memoryCache.put(bookId, bmp)
                    return bmp
                }
            } catch (_: Exception) {}
        }

        val embedded = loadCover(ctx, uri)
        if (embedded != null) {
            memoryCache.put(bookId, embedded)
            return embedded
        }
        return null
    }

    fun saveCustomCover(ctx: Context, bookId: String, bitmap: Bitmap) {
        val file = File(ctx.filesDir, "cover_${hash(bookId)}.jpg")
        try {
            FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
            }
            memoryCache.put(bookId, bitmap)
        } catch (_: Exception) {}
    }

    fun hasCustomCover(ctx: Context, bookId: String): Boolean {
        return File(ctx.filesDir, "cover_${hash(bookId)}.jpg").exists()
    }

    fun removeCustomCover(ctx: Context, bookId: String) {
        val file = File(ctx.filesDir, "cover_${hash(bookId)}.jpg")
        if (file.exists()) file.delete()
        memoryCache.remove(bookId)
    }

    private fun hash(s: String) = s.hashCode().toString()
}

@Composable
fun Cover(bookId: String, uri: Uri, modifier: Modifier = Modifier, key: Any? = null) {
    val ctx = LocalContext.current
    val bmp by produceState<Bitmap?>(null, bookId, uri, key) {
        value = withContext(Dispatchers.IO) { CoverManager.getCover(ctx, bookId, uri) }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        bmp?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            ?: Box(Modifier.fillMaxSize().background(Color(0xFF1A1A1A)))
    }
}

@Composable
fun Cover(uri: Uri, modifier: Modifier = Modifier) {
    Cover(bookId = uri.toString(), uri = uri, modifier = modifier)
}

private enum class AppScreen { LIBRARY, PLAYER, SETTINGS, STATS }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.BLACK),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.BLACK)
        )
        setContent {
            MaterialTheme(colorScheme = AppDarkColorScheme) {
                Surface(Modifier.fillMaxSize(), color = AppColors.Black) { App() }
            }
        }
    }
}

@Composable
fun App() {
    val ctx = LocalContext.current
    val prefs = remember { ctx.getSharedPreferences("ab", 0) }
    var root by remember { mutableStateOf(prefs.getString("root", null)) }
    var entries by remember { mutableStateOf(loadCachedLibrary(ctx)) }
    var current by remember { mutableStateOf<Book?>(null) }
    var screen by remember { mutableStateOf(AppScreen.LIBRARY) }
    var returnScreen by remember { mutableStateOf(AppScreen.LIBRARY) }
    var player by remember { mutableStateOf<MediaController?>(null) }
    var refresh by remember { mutableIntStateOf(0) }

    val allBooks = remember(entries) { allBooksFromEntries(entries) }

    val notif = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33) notif.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    DisposableEffect(Unit) {
        val f = MediaController.Builder(ctx, SessionToken(ctx, ComponentName(ctx, PlaybackService::class.java))).buildAsync()
        f.addListener({ player = f.get() }, ContextCompat.getMainExecutor(ctx))
        onDispose { MediaController.releaseFuture(f) }
    }
    LaunchedEffect(root, refresh) {
        root?.let { r ->
            val scanned = withContext(Dispatchers.IO) { scanLibraryTree(ctx, Uri.parse(r)) }
            entries = scanned
            withContext(Dispatchers.IO) { saveCachedLibrary(ctx, scanned) }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            prefs.edit().putString("root", uri.toString()).apply()
            root = uri.toString()
        }
    }

    fun openBook(b: Book) {
        current = b
        prefs.edit()
            .putString("cur_id", b.id)
            .putString("cur_title", b.title)
            .putString("cur_offs", b.durs.runningFold(0L) { a, x -> a + x }.joinToString(","))
            .putBoolean("cur_fresh", !prefs.contains("pos_${b.id}"))
            .putString("last", b.id)
            .putLong("played_at_${b.id}", System.currentTimeMillis())
            .apply()
        player?.let { p ->
            val saved = prefs.getString("pos_${b.id}", "0:0")!!.split(":")
            val startIdx = saved.getOrNull(0)?.toIntOrNull()?.coerceIn(0, b.files.lastIndex) ?: 0
            val startPos = saved.getOrNull(1)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            p.setMediaItems(
                b.files.map {
                    MediaItem.Builder().setUri(it)
                        .setMediaMetadata(MediaMetadata.Builder().setTitle(b.title).build())
                        .build()
                },
                startIdx,
                startPos
            )
            p.prepare()
            p.play()
        }
        screen = AppScreen.PLAYER
    }

    BackHandler(screen != AppScreen.LIBRARY) {
        screen = when (screen) {
            AppScreen.SETTINGS, AppScreen.STATS -> returnScreen
            AppScreen.PLAYER -> AppScreen.LIBRARY
            AppScreen.LIBRARY -> AppScreen.LIBRARY
        }
    }

    when (screen) {
        AppScreen.LIBRARY -> {
            LibraryScreen(
                entries = entries,
                prefs = prefs,
                onFolder = { picker.launch(null) },
                onRefresh = { refresh++ },
                onOpenBook = ::openBook,
                onOpenSettings = { returnScreen = AppScreen.LIBRARY; screen = AppScreen.SETTINGS },
                onOpenStats = { returnScreen = AppScreen.LIBRARY; screen = AppScreen.STATS }
            )
        }
        AppScreen.PLAYER -> {
            val book = current
            val p = player
            if (book != null && p != null) {
                PlayerScreen(
                    book = book,
                    allBooks = allBooks,
                    p = p,
                    prefs = prefs,
                    onSwitchBook = ::openBook,
                    onBackToLibrary = { screen = AppScreen.LIBRARY },
                    onOpenSettings = { returnScreen = AppScreen.PLAYER; screen = AppScreen.SETTINGS },
                    onOpenStats = { returnScreen = AppScreen.PLAYER; screen = AppScreen.STATS }
                )
            } else {
                screen = AppScreen.LIBRARY
            }
        }
        AppScreen.SETTINGS -> {
            SettingsScreen(
                prefs = prefs,
                rootUri = root,
                onPickFolder = { picker.launch(null) },
                onBack = { refresh++; screen = returnScreen }
            )
        }
        AppScreen.STATS -> {
            StatsScreen(
                books = allBooks,
                prefs = prefs,
                onOpenBook = ::openBook,
                onBack = { screen = returnScreen }
            )
        }
    }
}
