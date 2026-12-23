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
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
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

data class Book(
    val id: String,
    val title: String,
    val files: List<Uri>,
    val durs: List<Long>,
    val isMissing: Boolean = false
)

fun checkFilesExist(ctx: Context, book: Book): Boolean {
    if (book.files.isEmpty()) return false
    return try {
        ctx.contentResolver.openFileDescriptor(book.files.first(), "r")?.use { true } ?: false
    } catch (_: Exception) {
        false
    }
}

fun mergeScannedWithSaved(ctx: Context, scanned: List<LibraryEntry>, saved: List<LibraryEntry>): List<LibraryEntry> {
    val scannedBooks = allBooksFromEntries(scanned)
    val scannedIds = scannedBooks.map { it.id }.toSet()
    val scannedFileUris = scannedBooks.flatMap { b -> b.files.map { it.toString() } }.toSet()

    val savedBooks = allBooksFromEntries(saved)

    val missingBooks = savedBooks.filter { savedBook ->
        if (savedBook.id in scannedIds) return@filter false
        val hasScannedFile = savedBook.files.any { it.toString() in scannedFileUris }
        if (hasScannedFile) return@filter false
        val fileExists = checkFilesExist(ctx, savedBook)
        !fileExists
    }.map { missingBook ->
        missingBook.copy(isMissing = true)
    }

    if (missingBooks.isEmpty()) return scanned

    val out = scanned.toMutableList()
    for (m in missingBooks) {
        out.add(LibraryEntry.BookEntry(m))
    }
    return out
}

private val AUDIO_EXT = setOf("m4b", "m4a", "mp3", "opus", "ogg", "flac", "aac", "wav")

fun getAudioDurationMs(ctx: Context, uri: Uri): Long {
    var d = 0L

    try {
        ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            val m = MediaMetadataRetriever()
            m.setDataSource(pfd.fileDescriptor)
            val v = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L
            m.release()
            if (v > 0L) d = v
        }
    } catch (_: Exception) {}

    if (d <= 0L) {
        try {
            ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                val extractor = android.media.MediaExtractor()
                extractor.setDataSource(pfd.fileDescriptor)
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(android.media.MediaFormat.KEY_MIME).orEmpty()
                    if (mime.startsWith("audio/") || mime.startsWith("video/")) {
                        if (format.containsKey(android.media.MediaFormat.KEY_DURATION)) {
                            val us = format.getLong(android.media.MediaFormat.KEY_DURATION)
                            val ms = us / 1000L
                            if (ms > 0L) {
                                d = ms
                                break
                            }
                        }
                    }
                }
                extractor.release()
            }
        } catch (_: Exception) {}
    }

    if (d <= 0L) {
        try {
            val m = MediaMetadataRetriever()
            m.setDataSource(ctx, uri)
            val v = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L
            m.release()
            if (v > 0L) d = v
        } catch (_: Exception) {}
    }

    return d.coerceAtLeast(0L)
}

fun scanLibraryTree(
    ctx: Context,
    root: Uri,
    onProgress: (count: Int, name: String) -> Unit = { _, _ -> }
): List<LibraryEntry> {
    val dir = DocumentFile.fromTreeUri(ctx, root) ?: return emptyList()
    val cache = ctx.getSharedPreferences("ab", 0)
    val dontMergeM4b = cache.getBoolean("pref_dont_merge_m4b", false)
    val cacheEdit = cache.edit()
    var cacheChanged = false
    var bookCount = 0

    fun dur(u: Uri): Long {
        val k = "dur_$u"
        val cached = cache.getLong(k, -1)
        if (cached > 0) return cached

        val d = getAudioDurationMs(ctx, u)
        if (d > 0L) {
            cacheEdit.putLong(k, d)
            cacheChanged = true
        }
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
                        bookCount++
                        onProgress(bookCount, m4b.name ?: "?")
                        out += LibraryEntry.BookEntry(
                            Book(m4b.uri.toString(), (m4b.name ?: "?").substringBeforeLast('.'), listOf(m4b.uri), listOf(dur(m4b.uri)))
                        )
                    }

                    if (nonM4bAudio.isNotEmpty()) {
                        bookCount++
                        onProgress(bookCount, f.name ?: "?")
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
                            bookCount++
                            onProgress(bookCount, f.name ?: "?")
                            out += LibraryEntry.BookEntry(Book(f.uri.toString(), f.name ?: "?", files, files.map(::dur)))
                        }
                    }
                }
            } else if (isAudio(f)) {
                bookCount++
                onProgress(bookCount, f.name ?: "?")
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
                    obj.put("missing", b.isMissing)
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
    val cache = ctx.getSharedPreferences("ab", 0)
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
                    val durs = MutableList(dursArr.length()) { dursArr.getLong(it) }
                    val customDur = cache.getLong("custom_dur_$id", -1L)
                    val isMissing = obj.optBoolean("missing", false)
                    for (i in durs.indices) {
                        if (customDur > 0L && durs.size == 1) {
                            durs[i] = customDur
                        } else if (durs[i] <= 0L) {
                            val realDur = getAudioDurationMs(ctx, files[i])
                            if (realDur > 0L) {
                                durs[i] = realDur
                                cache.edit().putLong("dur_${files[i]}", realDur).apply()
                            }
                        }
                    }
                    LibraryEntry.BookEntry(Book(id, title, files, durs, isMissing))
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

    fun getFolderCover(ctx: Context, folderId: String): Bitmap? {
        memoryCache.get("f_$folderId")?.let { return it }
        val file = File(ctx.filesDir, "folder_cover_${hash(folderId)}.jpg")
        if (file.exists()) {
            try {
                val bmp = BitmapFactory.decodeFile(file.absolutePath)
                if (bmp != null) {
                    memoryCache.put("f_$folderId", bmp)
                    return bmp
                }
            } catch (_: Exception) {}
        }
        return null
    }

    fun saveFolderCover(ctx: Context, folderId: String, bitmap: Bitmap) {
        val file = File(ctx.filesDir, "folder_cover_${hash(folderId)}.jpg")
        try {
            FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
            }
            memoryCache.put("f_$folderId", bitmap)
        } catch (_: Exception) {}
    }

    fun hasFolderCover(ctx: Context, folderId: String): Boolean {
        return File(ctx.filesDir, "folder_cover_${hash(folderId)}.jpg").exists()
    }

    fun removeFolderCover(ctx: Context, folderId: String) {
        val file = File(ctx.filesDir, "folder_cover_${hash(folderId)}.jpg")
        if (file.exists()) file.delete()
        memoryCache.remove("f_$folderId")
    }

    private fun hash(s: String) = s.hashCode().toString()
}

fun getOrderedBook(prefs: android.content.SharedPreferences, book: Book): Book {
    val orderStr = prefs.getString("file_order_${book.id}", null) ?: return book
    val savedUris = orderStr.split(",").filter { it.isNotBlank() }
    if (savedUris.isEmpty() || savedUris.size != book.files.size) return book

    val uriToDur = book.files.zip(book.durs).toMap()
    val newFiles = mutableListOf<Uri>()
    val newDurs = mutableListOf<Long>()

    for (uStr in savedUris) {
        val matchingUri = book.files.firstOrNull { it.toString() == uStr }
        if (matchingUri != null) {
            newFiles.add(matchingUri)
            newDurs.add(uriToDur[matchingUri] ?: 0L)
        }
    }

    if (newFiles.size != book.files.size) return book
    return book.copy(files = newFiles, durs = newDurs)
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
fun FolderCover(folderId: String, modifier: Modifier = Modifier, key: Any? = null) {
    val ctx = LocalContext.current
    val bmp by produceState<Bitmap?>(null, folderId, key) {
        value = withContext(Dispatchers.IO) { CoverManager.getFolderCover(ctx, folderId) }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        bmp?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            ?: FolderFilledIcon(Modifier.size(72.dp))
    }
}

@Composable
fun Cover(uri: Uri, modifier: Modifier = Modifier) {
    Cover(bookId = uri.toString(), uri = uri, modifier = modifier)
}

private enum class AppScreen { LIBRARY, PLAYER, SETTINGS, STATS, TIER_LIST }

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

    var isScanning by remember { mutableStateOf(false) }
    var scanProgressText by remember { mutableStateOf<String?>(null) }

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
            isScanning = true
            scanProgressText = "Scanning library…"
            val scanned = withContext(Dispatchers.IO) {
                scanLibraryTree(ctx, Uri.parse(r)) { count, _ ->
                    scanProgressText = "Scanning audiobooks… ($count found)"
                }
            }
            val merged = mergeScannedWithSaved(ctx, scanned, entries)
            entries = merged
            isScanning = false
            scanProgressText = null
            withContext(Dispatchers.IO) { saveCachedLibrary(ctx, merged) }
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
        val validDurs = b.durs.toMutableList()
        var fixed = false
        for (i in validDurs.indices) {
            if (validDurs[i] <= 0L) {
                val realD = getAudioDurationMs(ctx, b.files[i])
                if (realD > 0L) {
                    validDurs[i] = realD
                    fixed = true
                    prefs.edit().putLong("dur_${b.files[i]}", realD).apply()
                }
            }
        }
        val bookToPlay = if (fixed) b.copy(durs = validDurs) else b
        current = bookToPlay
        prefs.edit()
            .putString("cur_id", bookToPlay.id)
            .putString("cur_title", bookToPlay.title)
            .putString("cur_offs", bookToPlay.durs.runningFold(0L) { a, x -> a + x }.joinToString(","))
            .putBoolean("cur_fresh", !prefs.contains("pos_${bookToPlay.id}"))
            .putString("last", bookToPlay.id)
            .putLong("played_at_${bookToPlay.id}", System.currentTimeMillis())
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
            AppScreen.SETTINGS, AppScreen.STATS, AppScreen.TIER_LIST -> returnScreen
            AppScreen.PLAYER -> AppScreen.LIBRARY
            AppScreen.LIBRARY -> AppScreen.LIBRARY
        }
    }

    when (screen) {
        AppScreen.LIBRARY -> {
            LibraryScreen(
                entries = entries,
                prefs = prefs,
                isScanning = isScanning,
                scanProgressText = scanProgressText,
                onFolder = { picker.launch(null) },
                onRefresh = { refresh++ },
                onOpenBook = ::openBook,
                onOpenSettings = { returnScreen = AppScreen.LIBRARY; screen = AppScreen.SETTINGS },
                onOpenStats = { returnScreen = AppScreen.LIBRARY; screen = AppScreen.STATS },
                onOpenTierList = { returnScreen = AppScreen.LIBRARY; screen = AppScreen.TIER_LIST }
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
        AppScreen.TIER_LIST -> {
            TierListScreen(
                books = allBooks,
                prefs = prefs,
                onOpenBook = ::openBook,
                onRefresh = { refresh++ },
                onBack = { screen = returnScreen }
            )
        }
    }
}
