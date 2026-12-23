package com.example.audiobook

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import java.io.File
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

enum class LibraryTab(val label: String) {
    ALL("ALL"),
    NEW("NEW"),
    STARTED("STARTED"),
    FINISHED("FINISHED")
}

sealed class LibraryEntry {
    data class FolderEntry(val id: String, val name: String, val children: List<LibraryEntry>) : LibraryEntry()
    data class BookEntry(val book: Book) : LibraryEntry()
}

private fun bookProgress(book: Book, prefs: SharedPreferences): Triple<Long, Long, Int> {
    val sp = prefs.getString("pos_${book.id}", "0:0")!!.split(":")
    val idx = sp.getOrNull(0)?.toIntOrNull()?.coerceIn(0, book.files.lastIndex) ?: 0
    val pos = sp.getOrNull(1)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
    val total = book.durs.sum().coerceAtLeast(1L)
    val done = (book.durs.take(idx).sum() + pos).coerceIn(0L, total)
    val pct = ((done * 100L) / total).toInt().coerceIn(0, 100)
    return Triple(done, total, pct)
}

private fun matchesTab(book: Book, prefs: SharedPreferences, tab: LibraryTab): Boolean {
    val (done, total, pct) = bookProgress(book, prefs)
    return when (tab) {
        LibraryTab.ALL -> true
        LibraryTab.NEW -> done <= 0L
        LibraryTab.STARTED -> done > 0L && pct < 100 && done < total - 5000L
        LibraryTab.FINISHED -> pct >= 100 || (total > 0L && done >= total - 5000L)
    }
}

private fun entryMatches(entry: LibraryEntry, prefs: SharedPreferences, tab: LibraryTab, query: String): Boolean {
    return when (entry) {
        is LibraryEntry.BookEntry -> {
            val qMatch = query.isBlank() || entry.book.title.contains(query, ignoreCase = true)
            qMatch && matchesTab(entry.book, prefs, tab)
        }
        is LibraryEntry.FolderEntry -> {
            val folderNameMatch = query.isNotBlank() && entry.name.contains(query, ignoreCase = true)
            if (folderNameMatch && tab == LibraryTab.ALL) true
            else entry.children.any { entryMatches(it, prefs, tab, query) }
        }
    }
}

private fun flattenBooks(entries: List<LibraryEntry>): List<Book> {
    val out = mutableListOf<Book>()
    for (e in entries) {
        when (e) {
            is LibraryEntry.BookEntry -> out += e.book
            is LibraryEntry.FolderEntry -> out += flattenBooks(e.children)
        }
    }
    return out
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LibraryScreen(
    entries: List<LibraryEntry>,
    prefs: SharedPreferences,
    isScanning: Boolean = false,
    scanProgressText: String? = null,
    onFolder: () -> Unit,
    onRefresh: () -> Unit,
    onOpenBook: (Book) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenStats: () -> Unit,
    onOpenTierList: () -> Unit
) {
    val ctx = LocalContext.current
    var tab by remember { mutableStateOf(LibraryTab.ALL) }
    var folderStack by remember { mutableStateOf(emptyList<LibraryEntry.FolderEntry>()) }
    var menuOpen by remember { mutableStateOf(false) }
    var searchOpen by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var sortMode by remember { mutableIntStateOf(0) } // 0 = name, 1 = recent, 2 = length
    var showHelp by remember { mutableStateOf(false) }
    var selectedBook by remember { mutableStateOf<Book?>(null) }
    var coverSearchBook by remember { mutableStateOf<Book?>(null) }
    var showTierSelectorBook by remember { mutableStateOf<Book?>(null) }
    var showEditLengthBook by remember { mutableStateOf<Book?>(null) }
    var showMetadataEditBook by remember { mutableStateOf<Book?>(null) }
    var showMissingDialogBook by remember { mutableStateOf<Book?>(null) }
    var selectedFolder by remember { mutableStateOf<LibraryEntry.FolderEntry?>(null) }
    var folderCoverSearch by remember { mutableStateOf<LibraryEntry.FolderEntry?>(null) }
    var showFilesManagerBook by remember { mutableStateOf<Book?>(null) }
    var coverVersion by remember { mutableIntStateOf(0) }

    val showSearchBtn = prefs.getBoolean("pref_search", false)
    val showSortBtn = prefs.getBoolean("pref_sort", false)
    val folderViewEnabled = prefs.getBoolean("pref_folder_view", true)
    val lastId = prefs.getString("last", null)

    if (showHelp) HelpDialog { showHelp = false }

    if (selectedFolder != null) {
        FolderContextMenuDialog(
            folder = selectedFolder!!,
            prefs = prefs,
            onClose = { selectedFolder = null },
            onDownloadCover = {
                val f = selectedFolder!!
                selectedFolder = null
                folderCoverSearch = f
            },
            onCoverUpdated = {
                coverVersion++
                onRefresh()
            }
        )
    }

    if (folderCoverSearch != null) {
        CoverDownloaderDialog(
            book = Book(folderCoverSearch!!.id, folderCoverSearch!!.name, emptyList(), emptyList()),
            onClose = { folderCoverSearch = null },
            onCoverUpdated = {
                val f = folderCoverSearch
                if (f != null) {
                    val tempBookCover = File(ctx.filesDir, "cover_${f.id.hashCode()}.jpg")
                    val folderCover = File(ctx.filesDir, "folder_cover_${f.id.hashCode()}.jpg")
                    if (tempBookCover.exists()) {
                        tempBookCover.copyTo(folderCover, overwrite = true)
                        CoverManager.saveFolderCover(ctx, f.id, BitmapFactory.decodeFile(folderCover.absolutePath))
                    }
                }
                coverVersion++
                onRefresh()
            }
        )
    }

    if (selectedBook != null) {
        BookContextMenuDialog(
            book = selectedBook!!,
            prefs = prefs,
            onClose = { selectedBook = null },
            onDownloadCover = {
                val b = selectedBook!!
                selectedBook = null
                coverSearchBook = b
            },
            onSetTier = {
                val b = selectedBook!!
                selectedBook = null
                showTierSelectorBook = b
            },
            onEditLength = {
                val b = selectedBook!!
                selectedBook = null
                showEditLengthBook = b
            },
            onEditMetadata = {
                val b = selectedBook!!
                selectedBook = null
                showMetadataEditBook = b
            },
            onManageFiles = {
                val b = selectedBook!!
                selectedBook = null
                showFilesManagerBook = b
            },
            onRemoveFromLibrary = {
                val b = selectedBook!!
                selectedBook = null
                val updated = entries.filterNot { e ->
                    when (e) {
                        is LibraryEntry.BookEntry -> e.book.id == b.id
                        is LibraryEntry.FolderEntry -> false
                    }
                }
                saveCachedLibrary(ctx, updated)
                onRefresh()
            },
            onCoverUpdated = {
                coverVersion++
                onRefresh()
            }
        )
    }

    if (showTierSelectorBook != null) {
        TierSelectorDialog(
            book = showTierSelectorBook!!,
            prefs = prefs,
            onClose = { showTierSelectorBook = null },
            onUpdated = {
                coverVersion++
                onRefresh()
            }
        )
    }

    if (showEditLengthBook != null) {
        EditLengthDialog(
            book = showEditLengthBook!!,
            prefs = prefs,
            onClose = { showEditLengthBook = null },
            onUpdated = {
                coverVersion++
                onRefresh()
            }
        )
    }

    if (showFilesManagerBook != null) {
        BookFilesManagerDialog(
            book = showFilesManagerBook!!,
            prefs = prefs,
            onClose = { showFilesManagerBook = null },
            onUpdated = {
                coverVersion++
                onRefresh()
            }
        )
    }

    if (showMetadataEditBook != null) {
        M4bMetadataEditorDialog(
            book = showMetadataEditBook!!,
            prefs = prefs,
            onClose = { showMetadataEditBook = null },
            onUpdated = {
                coverVersion++
                onRefresh()
            }
        )
    }

    if (showMissingDialogBook != null) {
        MissingBookDialog(
            book = showMissingDialogBook!!,
            prefs = prefs,
            onClose = { showMissingDialogBook = null },
            onRemove = {
                val b = showMissingDialogBook!!
                showMissingDialogBook = null
                val updated = entries.filterNot { e ->
                    when (e) {
                        is LibraryEntry.BookEntry -> e.book.id == b.id
                        is LibraryEntry.FolderEntry -> false
                    }
                }
                saveCachedLibrary(ctx, updated)
                onRefresh()
            }
        )
    }

    if (coverSearchBook != null) {
        CoverDownloaderDialog(
            book = coverSearchBook!!,
            onClose = { coverSearchBook = null },
            onCoverUpdated = {
                coverVersion++
                onRefresh()
            }
        )
    }

    val currentList: List<LibraryEntry> = remember(entries, folderStack, folderViewEnabled) {
        when {
            !folderViewEnabled -> flattenBooks(entries).map { LibraryEntry.BookEntry(it) }
            folderStack.isNotEmpty() -> folderStack.last().children
            else -> entries
        }
    }

    val filtered = remember(currentList, tab, query, sortMode, lastId, coverVersion) {
        val list = currentList.filter { entryMatches(it, prefs, tab, query) }
        when (sortMode) {
            1 -> list.sortedByDescending { e ->
                when (e) {
                    is LibraryEntry.BookEntry -> prefs.getLong("played_at_${e.book.id}", 0L)
                    is LibraryEntry.FolderEntry -> flattenBooks(e.children).maxOfOrNull { prefs.getLong("played_at_${it.id}", 0L) } ?: 0L
                }
            }
            2 -> list.sortedByDescending { e ->
                when (e) {
                    is LibraryEntry.BookEntry -> e.book.durs.sum()
                    is LibraryEntry.FolderEntry -> flattenBooks(e.children).sumOf { it.durs.sum() }
                }
            }
            3 -> list.sortedBy { e ->
                when (e) {
                    is LibraryEntry.BookEntry -> getTierOrder(getBookTier(prefs, e.book.id))
                    is LibraryEntry.FolderEntry -> flattenBooks(e.children).minOfOrNull { getTierOrder(getBookTier(prefs, it.id)) } ?: 99
                }
            }
            else -> list
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(AppColors.Black)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // Top App Bar
        Row(
            Modifier
                .fillMaxWidth()
                .height(56.dp)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (folderStack.isNotEmpty()) {
                IconButton(onClick = { folderStack = folderStack.dropLast(1) }) {
                    BackArrowIcon()
                }
                Text(
                    folderStack.last().name,
                    color = AppColors.TextPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(start = 4.dp)
                )
            } else {
                Text(
                    "Library",
                    color = AppColors.TextPrimary,
                    fontSize = 21.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f).padding(start = 10.dp)
                )
            }

            if (showSearchBtn) {
                IconButton(onClick = {
                    searchOpen = !searchOpen
                    if (!searchOpen) query = ""
                }) {
                    SearchIcon()
                }
            }
            if (showSortBtn) {
                TextButton(onClick = { sortMode = (sortMode + 1) % 4 }) {
                    Text(
                        when (sortMode) {
                            1 -> "Recent"
                            2 -> "Length"
                            3 -> "Tier"
                            else -> "A–Z"
                        },
                        color = AppColors.Cyan,
                        fontSize = 13.sp
                    )
                }
            }
            IconButton(onClick = onFolder) {
                FolderOutlineIcon(tint = AppColors.Cyan)
            }
            IconButton(onClick = onRefresh, enabled = !isScanning) {
                if (isScanning) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        color = AppColors.Cyan,
                        strokeWidth = 2.dp
                    )
                } else {
                    RefreshIcon()
                }
            }
            Box {
                IconButton(onClick = { menuOpen = true }) {
                    MoreVertIcon()
                }
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                    containerColor = AppColors.MenuBg
                ) {
                    DropdownMenuItem(
                        text = { Text("Settings", color = AppColors.TextPrimary, fontSize = 16.sp) },
                        onClick = { menuOpen = false; onOpenSettings() }
                    )
                    DropdownMenuItem(
                        text = { Text("Tier list ranking", color = AppColors.TextPrimary, fontSize = 16.sp) },
                        onClick = { menuOpen = false; onOpenTierList() }
                    )
                    DropdownMenuItem(
                        text = { Text("Playback statistics", color = AppColors.TextPrimary, fontSize = 16.sp) },
                        onClick = { menuOpen = false; onOpenStats() }
                    )
                    DropdownMenuItem(
                        text = { Text("Help", color = AppColors.TextPrimary, fontSize = 16.sp) },
                        onClick = { menuOpen = false; showHelp = true }
                    )
                }
            }
        }

        if (isScanning || scanProgressText != null) {
            Column(Modifier.fillMaxWidth()) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(3.dp),
                    color = AppColors.Cyan,
                    trackColor = Color(0xFF1E262C)
                )
                scanProgressText?.let { txt ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .background(Color(0xFF141A1E))
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            txt,
                            color = AppColors.Cyan,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        if (searchOpen) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("Search books…", color = AppColors.TextSecondary) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
            )
        }

        // Tabs: ALL / NEW / STARTED / FINISHED
        Row(
            Modifier
                .fillMaxWidth()
                .height(44.dp)
                .background(AppColors.Black)
        ) {
            LibraryTab.entries.forEach { t ->
                val selected = tab == t
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clickable { tab = t },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        t.label,
                        color = if (selected) AppColors.TextPrimary else AppColors.TextSecondary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                    if (selected) {
                        Box(
                            Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .height(2.dp)
                                .background(AppColors.TextPrimary)
                        )
                    }
                }
            }
        }
        HorizontalDivider(color = AppColors.Divider, thickness = 1.dp)

        if (filtered.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                Text(
                    if (entries.isEmpty()) "Tap the folder icon to pick your audiobooks folder."
                    else "No books in ${tab.label.lowercase()}.",
                    color = AppColors.TextSecondary,
                    fontSize = 15.sp
                )
            }
        } else {
            LazyColumn(Modifier.fillMaxSize()) {
                items(
                    filtered,
                    key = { e ->
                        when (e) {
                            is LibraryEntry.FolderEntry -> "f_${e.id}"
                            is LibraryEntry.BookEntry -> "b_${e.book.id}"
                        }
                    }
                ) { entry ->
                    when (entry) {
                        is LibraryEntry.FolderEntry -> {
                            val hasFolderBmp = remember(entry.id, coverVersion) {
                                CoverManager.hasFolderCover(ctx, entry.id)
                            }
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .height(104.dp)
                                    .background(AppColors.Black)
                                    .combinedClickable(
                                        onClick = { folderStack = folderStack + entry },
                                        onLongClick = { selectedFolder = entry }
                                    ),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    Modifier.size(104.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (hasFolderBmp) {
                                        FolderCover(entry.id, Modifier.fillMaxSize(), key = coverVersion)
                                    } else {
                                        FolderFilledIcon(Modifier.size(72.dp))
                                    }
                                }
                                Column(
                                    Modifier
                                        .weight(1f)
                                        .fillMaxHeight()
                                        .padding(horizontal = 12.dp, vertical = 14.dp),
                                    verticalArrangement = Arrangement.Top
                                ) {
                                    Text(
                                        entry.name,
                                        color = Color(0xFFCCCCCC),
                                        fontSize = 18.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                        is LibraryEntry.BookEntry -> {
                            val b = entry.book
                            val isSelected = lastId == b.id
                            val (done, total, pct) = bookProgress(b, prefs)
                            val rowBg = if (isSelected) AppColors.SelectedRow else AppColors.Black
                            val titleColor = if (isSelected) Color.White else if (b.isMissing) Color(0xFF888888) else Color(0xFFCCCCCC)
                            val subColor = if (isSelected) Color.White else AppColors.TextSecondary
                            val frac = (done.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                            val tier = getBookTier(prefs, b.id)

                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .height(104.dp)
                                    .background(rowBg)
                                    .combinedClickable(
                                        onClick = {
                                            if (b.isMissing) {
                                                showMissingDialogBook = b
                                            } else {
                                                onOpenBook(b)
                                            }
                                        },
                                        onLongClick = { selectedBook = b }
                                    ),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(Modifier.size(104.dp)) {
                                    Cover(b.id, b.files.first(), Modifier.fillMaxSize(), key = coverVersion)
                                    if (done > 0L) {
                                        Box(
                                            Modifier
                                                .align(Alignment.BottomStart)
                                                .fillMaxWidth()
                                                .height(4.dp)
                                                .background(Color(0x66000000))
                                        ) {
                                            Box(
                                                Modifier
                                                    .fillMaxWidth(frac)
                                                    .fillMaxHeight()
                                                    .background(AppColors.Cyan)
                                            )
                                        }
                                    }
                                }
                                Column(
                                    Modifier
                                        .weight(1f)
                                        .fillMaxHeight()
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        getBookDisplayTitle(prefs, b),
                                        color = titleColor,
                                        fontSize = 18.sp,
                                        lineHeight = 22.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val rightText = if (done > 0L) {
                                        "${fmtHm(done)} / ${fmtHm(total)}  $pct%"
                                    } else {
                                        fmtHm(total)
                                    }
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.align(Alignment.End)
                                    ) {
                                        if (b.isMissing) {
                                            Surface(
                                                color = Color(0x33FF0000),
                                                border = BorderStroke(1.dp, Color(0xFFFF4444)),
                                                shape = RoundedCornerShape(3.dp),
                                                modifier = Modifier.padding(end = 6.dp)
                                            ) {
                                                Text(
                                                    "Files Deleted",
                                                    color = Color(0xFFFF6666),
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                                )
                                            }
                                        }
                                        if (tier != null) {
                                            Surface(
                                                color = getTierColor(tier).copy(alpha = 0.2f),
                                                border = BorderStroke(1.dp, getTierColor(tier)),
                                                shape = RoundedCornerShape(3.dp),
                                                modifier = Modifier.padding(end = 6.dp)
                                            ) {
                                                Text(
                                                    tier,
                                                    color = getTierColor(tier),
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                                )
                                            }
                                        }
                                        Text(
                                            rightText,
                                            color = subColor,
                                            fontSize = 14.sp
                                        )
                                    }
                                }
                            }
                        }
                    }
                    HorizontalDivider(color = AppColors.Divider, thickness = 1.dp)
                }
            }
        }
    }
}

@Composable
fun SettingsScreen(
    prefs: SharedPreferences,
    rootUri: String?,
    onPickFolder: () -> Unit,
    onBack: () -> Unit
) {
    val ctx = LocalContext.current
    var hideNoMedia by remember { mutableStateOf(prefs.getBoolean("pref_nomedia", false)) }
    var searchBtn by remember { mutableStateOf(prefs.getBoolean("pref_search", false)) }
    var sortBtn by remember { mutableStateOf(prefs.getBoolean("pref_sort", false)) }
    var folderViewBtn by remember { mutableStateOf(prefs.getBoolean("pref_folder_view", true)) }
    var queueBtn by remember { mutableStateOf(prefs.getBoolean("pref_queue", false)) }
    var statsEnabled by remember { mutableStateOf(prefs.getBoolean("pref_stats", true)) }
    var quickScroll by remember { mutableStateOf(prefs.getBoolean("pref_quick_scroll", false)) }
    var dontMergeM4b by remember { mutableStateOf(prefs.getBoolean("pref_dont_merge_m4b", false)) }

    val folderDisplay = remember(rootUri) {
        if (rootUri == null) "Not selected"
        else DocumentFile.fromTreeUri(ctx, Uri.parse(rootUri))?.name ?: rootUri
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(AppColors.Black)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(56.dp)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) { BackArrowIcon() }
            Text(
                "Settings",
                color = AppColors.TextPrimary,
                fontSize = 20.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f).padding(start = 8.dp)
            )
            IconButton(onClick = onPickFolder) { FolderOutlineIcon(tint = AppColors.TextPrimary) }
        }
        HorizontalDivider(color = AppColors.Divider, thickness = 1.dp)

        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            SettingsActionRow("Root folder", folderDisplay, onPickFolder)
            SettingsCheckRow(
                title = "Do not merge M4B files",
                subtitle = "Treat each M4B file in a folder as an individual audiobook instead of merging them",
                checked = dontMergeM4b,
                onToggle = { v ->
                    dontMergeM4b = v
                    prefs.edit().putBoolean("pref_dont_merge_m4b", v).apply()
                }
            )
            SettingsCheckRow(
                title = "Hide books from other apps",
                subtitle = "Hide books from other media players and photo galleries by creating a \".nomedia\" file in the root folder",
                checked = hideNoMedia,
                onToggle = { v ->
                    hideNoMedia = v
                    prefs.edit().putBoolean("pref_nomedia", v).apply()
                    toggleNoMedia(ctx, rootUri, v)
                }
            )
            SettingsCheckRow(
                title = "Search button",
                subtitle = "Search helps you find the book in a large library",
                checked = searchBtn,
                onToggle = { v -> searchBtn = v; prefs.edit().putBoolean("pref_search", v).apply() }
            )
            SettingsCheckRow(
                title = "Sort button",
                subtitle = "Books can be sorted by path, title, recently played, length and date added",
                checked = sortBtn,
                onToggle = { v -> sortBtn = v; prefs.edit().putBoolean("pref_sort", v).apply() }
            )
            SettingsCheckRow(
                title = "Folder view button",
                subtitle = "Folder view makes it easier to find books in the complex hierarchy of folders",
                checked = folderViewBtn,
                onToggle = { v -> folderViewBtn = v; prefs.edit().putBoolean("pref_folder_view", v).apply() }
            )
            SettingsCheckRow(
                title = "Book queue button",
                subtitle = "The book queue determines which book will be played next",
                checked = queueBtn,
                onToggle = { v -> queueBtn = v; prefs.edit().putBoolean("pref_queue", v).apply() }
            )
            SettingsCheckRow(
                title = "Playback statistics",
                subtitle = "Playback statistics allow you to see all the books you've read.",
                checked = statsEnabled,
                onToggle = { v -> statsEnabled = v; prefs.edit().putBoolean("pref_stats", v).apply() }
            )
            SettingsCheckRow(
                title = "Quick scroll",
                subtitle = "Allows you to quickly scroll by swiping on the right edge of the screen",
                checked = quickScroll,
                onToggle = { v -> quickScroll = v; prefs.edit().putBoolean("pref_quick_scroll", v).apply() }
            )
        }
    }
}

private fun toggleNoMedia(ctx: Context, rootUri: String?, create: Boolean) {
    val r = rootUri ?: return
    try {
        val dir = DocumentFile.fromTreeUri(ctx, Uri.parse(r)) ?: return
        val existing = dir.findFile(".nomedia")
        if (create && existing == null) {
            dir.createFile("application/octet-stream", ".nomedia")
        } else if (!create && existing != null) {
            existing.delete()
        }
    } catch (_: Exception) {
    }
}

@Composable
private fun SettingsActionRow(title: String, subtitle: String, onClick: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
        Text(title, color = AppColors.TextPrimary, fontSize = 16.sp)
        Spacer(Modifier.height(2.dp))
        Text(subtitle, color = AppColors.TextSecondary, fontSize = 14.sp, lineHeight = 19.sp)
    }
    HorizontalDivider(color = AppColors.Divider, thickness = 1.dp)
}

@Composable
private fun SettingsCheckRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onToggle: (Boolean) -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onToggle(!checked) }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, color = AppColors.TextPrimary, fontSize = 16.sp)
            Spacer(Modifier.height(2.dp))
            Text(subtitle, color = AppColors.TextSecondary, fontSize = 14.sp, lineHeight = 19.sp)
        }
        Checkbox(
            checked = checked,
            onCheckedChange = onToggle,
            colors = CheckboxDefaults.colors(
                checkedColor = AppColors.Cyan,
                checkmarkColor = Color.Black,
                uncheckedColor = AppColors.TextSecondary
            )
        )
    }
    HorizontalDivider(color = AppColors.Divider, thickness = 1.dp)
}

fun recordListeningStats(prefs: SharedPreferences, book: Book, deltaMs: Long) {
    if (deltaMs <= 0L || !prefs.getBoolean("pref_stats", true)) return
    val cal = Calendar.getInstance()
    val monthKey = "%04d-%02d".format(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1)
    val key = "stats_$monthKey"
    val obj = try {
        JSONObject(prefs.getString(key, "{}") ?: "{}")
    } catch (_: Exception) {
        JSONObject()
    }
    val prev = obj.optLong(book.id, 0L)
    obj.put(book.id, prev + deltaMs)
    prefs.edit().putString(key, obj.toString()).apply()
}

@Composable
fun StatsScreen(
    books: List<Book>,
    prefs: SharedPreferences,
    onOpenBook: (Book) -> Unit,
    onBack: () -> Unit
) {
    val months = remember {
        val cal = Calendar.getInstance()
        val fmtKey = SimpleDateFormat("yyyy-MM", Locale.US)
        val fmtName = SimpleDateFormat("MMMM", Locale.US)
        List(6) { idx ->
            val c = (cal.clone() as Calendar).apply { add(Calendar.MONTH, -idx) }
            fmtKey.format(c.time) to fmtName.format(c.time).uppercase(Locale.US)
        }
    }
    var selectedMonth by remember { mutableIntStateOf(0) }
    val monthKey = months[selectedMonth].first

    val statsMap = remember(monthKey) {
        val obj = try {
            JSONObject(prefs.getString("stats_$monthKey", "{}") ?: "{}")
        } catch (_: Exception) {
            JSONObject()
        }
        val map = mutableMapOf<String, Long>()
        obj.keys().forEach { k -> map[k] = obj.optLong(k, 0L) }
        map
    }

    val bookById = remember(books) { books.associateBy { it.id } }
    val entries = remember(statsMap, bookById) {
        statsMap.entries
            .mapNotNull { (id, ms) -> bookById[id]?.let { it to ms } }
            .sortedByDescending { it.second }
    }
    val totalMs = entries.sumOf { it.second }

    Column(
        Modifier
            .fillMaxSize()
            .background(AppColors.Black)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(56.dp)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) { BackArrowIcon() }
            Text(
                "Per month",
                color = AppColors.TextPrimary,
                fontSize = 19.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f).padding(start = 8.dp)
            )
        }

        LazyRow(
            Modifier
                .fillMaxWidth()
                .height(44.dp)
                .background(AppColors.Black)
        ) {
            items(months.indices.toList()) { i ->
                val selected = i == selectedMonth
                Box(
                    Modifier
                        .clickable { selectedMonth = i }
                        .padding(horizontal = 16.dp)
                        .fillMaxHeight(),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        months[i].second,
                        color = if (selected) AppColors.TextPrimary else AppColors.TextSecondary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                    if (selected) {
                        Box(
                            Modifier
                                .align(Alignment.BottomCenter)
                                .width(84.dp)
                                .height(2.dp)
                                .background(AppColors.TextPrimary)
                        )
                    }
                }
            }
        }
        HorizontalDivider(color = AppColors.Divider, thickness = 1.dp)

        Column(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("Playback time: ${fmtHms(totalMs)}", color = AppColors.TextPrimary, fontSize = 16.sp)
            Text("Number of books: ${entries.size}", color = AppColors.TextPrimary, fontSize = 16.sp)
        }
        HorizontalDivider(color = AppColors.Divider, thickness = 1.dp)

        LazyColumn(Modifier.fillMaxSize()) {
            items(entries) { (b, ms) ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(100.dp)
                        .clickable { onOpenBook(b) },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Cover(b.id, b.files.first(), Modifier.size(100.dp))
                    Column(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            b.title,
                            color = Color(0xFFCCCCCC),
                            fontSize = 17.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            fmtHms(ms),
                            color = AppColors.TextSecondary,
                            fontSize = 14.sp,
                            modifier = Modifier.align(Alignment.End)
                        )
                    }
                }
                HorizontalDivider(color = AppColors.Divider, thickness = 1.dp)
            }
        }
    }
}

@Composable
fun HelpDialog(onClose: () -> Unit) {
    Dialog(onDismissRequest = onClose) {
        Surface(color = AppColors.DialogBg, shape = RoundedCornerShape(2.dp)) {
            Column(Modifier.fillMaxWidth().padding(20.dp)) {
                Text("Help", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(10.dp))
                Text(
                    "• Tap the folder icon to select your audiobooks root folder.\n" +
                        "• Tap a book to play. Tap the cover art to play or pause.\n" +
                        "• Tap the chapter title to jump between embedded chapters, or tap the file name to switch files.\n" +
                        "• Long press a book to mark it as New, Started, or Finished, or download a cover image.",
                    color = AppColors.TextPrimary,
                    fontSize = 14.sp,
                    lineHeight = 20.sp
                )
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClose) { Text("OK", color = AppColors.Cyan) }
                }
            }
        }
    }
}

@Composable
fun BookContextMenuDialog(
    book: Book,
    prefs: SharedPreferences,
    onClose: () -> Unit,
    onDownloadCover: () -> Unit,
    onSetTier: () -> Unit,
    onEditLength: () -> Unit,
    onEditMetadata: () -> Unit,
    onManageFiles: () -> Unit,
    onRemoveFromLibrary: () -> Unit,
    onCoverUpdated: () -> Unit
) {
    val ctx = LocalContext.current
    val hasCustom = remember(book.id) { CoverManager.hasCustomCover(ctx, book.id) }
    val currentTier = remember(book.id) { getBookTier(prefs, book.id) }

    Dialog(onDismissRequest = onClose) {
        Surface(color = AppColors.DialogBg, shape = RoundedCornerShape(4.dp)) {
            Column(Modifier.fillMaxWidth().padding(20.dp)) {
                Text(
                    getBookDisplayTitle(prefs, book),
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(16.dp))

                ContextMenuItem("Mark as New") {
                    prefs.edit().putString("pos_${book.id}", "0:0").apply()
                    onCoverUpdated()
                    onClose()
                }

                ContextMenuItem("Mark as Started") {
                    prefs.edit().putString("pos_${book.id}", "0:60000").apply()
                    onCoverUpdated()
                    onClose()
                }

                ContextMenuItem("Mark as Finished") {
                    val lastIdx = (book.files.size - 1).coerceAtLeast(0)
                    val lastDur = book.durs.lastOrNull() ?: 0L
                    prefs.edit().putString("pos_${book.id}", "$lastIdx:$lastDur").apply()
                    onCoverUpdated()
                    onClose()
                }

                HorizontalDivider(Modifier.padding(vertical = 8.dp), color = AppColors.Divider)

                ContextMenuItem("Set rank / tier (${currentTier ?: "Unranked"})") {
                    onSetTier()
                }

                if (book.files.size > 1) {
                    ContextMenuItem("Manage parts & reorder (${book.files.size} parts)") {
                        onManageFiles()
                    }
                }

                ContextMenuItem("Edit M4B metadata") {
                    onEditMetadata()
                }

                ContextMenuItem("Edit audiobook length") {
                    onEditLength()
                }

                ContextMenuItem("Download cover image") {
                    onDownloadCover()
                }

                if (hasCustom) {
                    ContextMenuItem("Reset to original cover") {
                        CoverManager.removeCustomCover(ctx, book.id)
                        onCoverUpdated()
                        onClose()
                    }
                }

                HorizontalDivider(Modifier.padding(vertical = 8.dp), color = AppColors.Divider)

                ContextMenuItem("Remove from library") {
                    onRemoveFromLibrary()
                }

                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onClose) {
                        Text("CANCEL", color = AppColors.Cyan)
                    }
                }
            }
        }
    }
}

@Composable
fun TierSelectorDialog(
    book: Book,
    prefs: SharedPreferences,
    onClose: () -> Unit,
    onUpdated: () -> Unit
) {
    val tiers = listOf("S+", "S", "A", "B", "C", "D", "E", "F")
    val currentTier = remember(book.id) { getBookTier(prefs, book.id) }

    Dialog(onDismissRequest = onClose) {
        Surface(color = AppColors.DialogBg, shape = RoundedCornerShape(4.dp)) {
            Column(Modifier.fillMaxWidth().padding(20.dp)) {
                Text("Select Rank / Tier", color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(8.dp))
                Text(book.title, color = AppColors.TextSecondary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(16.dp))

                LazyRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(tiers) { t ->
                        val isSelected = currentTier?.equals(t, ignoreCase = true) == true
                        Surface(
                            color = if (isSelected) getTierColor(t) else AppColors.Black,
                            border = BorderStroke(1.dp, getTierColor(t)),
                            shape = RoundedCornerShape(6.dp),
                            modifier = Modifier
                                .size(48.dp)
                                .clickable {
                                    prefs.edit().putString("tier_${book.id}", t).apply()
                                    onUpdated()
                                    onClose()
                                }
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    t,
                                    color = if (isSelected) Color.Black else getTierColor(t),
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = {
                        prefs.edit().remove("tier_${book.id}").apply()
                        onUpdated()
                        onClose()
                    }) {
                        Text("CLEAR RANK", color = Color(0xFFFF6666))
                    }
                    TextButton(onClick = onClose) {
                        Text("CANCEL", color = AppColors.Cyan)
                    }
                }
            }
        }
    }
}

@Composable
fun EditLengthDialog(
    book: Book,
    prefs: SharedPreferences,
    onClose: () -> Unit,
    onUpdated: () -> Unit
) {
    val totalMs = remember(book) { book.durs.sum() }
    val initialHours = (totalMs / 3600_000L).toString()
    val initialMinutes = ((totalMs % 3600_000L) / 60_000L).toString()
    val initialSeconds = ((totalMs % 60_000L) / 1000L).toString()

    var hours by remember { mutableStateOf(if (initialHours == "0") "" else initialHours) }
    var minutes by remember { mutableStateOf(if (initialMinutes == "0") "" else initialMinutes) }
    var seconds by remember { mutableStateOf(if (initialSeconds == "0") "" else initialSeconds) }

    Dialog(onDismissRequest = onClose) {
        Surface(color = AppColors.DialogBg, shape = RoundedCornerShape(4.dp)) {
            Column(Modifier.fillMaxWidth().padding(20.dp)) {
                Text("Edit Audiobook Length", color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(6.dp))
                Text(book.title, color = AppColors.TextSecondary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(16.dp))

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = hours,
                        onValueChange = { hours = it.filter { c -> c.isDigit() } },
                        label = { Text("Hours") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = minutes,
                        onValueChange = { minutes = it.filter { c -> c.isDigit() } },
                        label = { Text("Minutes") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = seconds,
                        onValueChange = { seconds = it.filter { c -> c.isDigit() } },
                        label = { Text("Seconds") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }

                val parsedH = hours.toLongOrNull() ?: 0L
                val parsedM = minutes.toLongOrNull() ?: 0L
                val parsedS = seconds.toLongOrNull() ?: 0L
                val previewMs = (parsedH * 3600L + parsedM * 60L + parsedS) * 1000L

                Spacer(Modifier.height(12.dp))
                Text("Length preview: ${fmtHm(previewMs)}", color = AppColors.Cyan, fontSize = 14.sp)

                Spacer(Modifier.height(16.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onClose) {
                        Text("CANCEL", color = AppColors.TextSecondary)
                    }
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = {
                        if (previewMs > 0L) {
                            prefs.edit().putLong("custom_dur_${book.id}", previewMs).apply()
                            if (book.files.isNotEmpty()) {
                                prefs.edit().putLong("dur_${book.files.first()}", previewMs).apply()
                            }
                        } else {
                            prefs.edit().remove("custom_dur_${book.id}").apply()
                        }
                        onUpdated()
                        onClose()
                    }) {
                        Text("SAVE", color = AppColors.Cyan)
                    }
                }
            }
        }
    }
}

@Composable
fun MissingBookDialog(
    book: Book,
    prefs: SharedPreferences,
    onClose: () -> Unit,
    onRemove: () -> Unit
) {
    val tier = remember(book.id) { getBookTier(prefs, book.id) }

    Dialog(onDismissRequest = onClose) {
        Surface(color = AppColors.DialogBg, shape = RoundedCornerShape(4.dp)) {
            Column(Modifier.fillMaxWidth().padding(20.dp)) {
                Text("Files Missing on Storage", color = Color(0xFFFF6666), fontSize = 19.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(10.dp))
                Text(
                    "The audio files for \u201c${book.title}\u201d were removed or unmounted from storage.\n\n" +
                        "Your listening progress, statistics, custom length, and tier ranking (${tier ?: "Unranked"}) are fully preserved.",
                    color = AppColors.TextPrimary,
                    fontSize = 14.sp,
                    lineHeight = 20.sp
                )
                Spacer(Modifier.height(16.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onRemove) {
                        Text("REMOVE FROM LIBRARY", color = Color(0xFFFF6666))
                    }
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = onClose) {
                        Text("KEEP IN LIBRARY", color = AppColors.Cyan)
                    }
                }
            }
        }
    }
}

@Composable
private fun ContextMenuItem(text: String, onClick: () -> Unit) {
    Text(
        text = text,
        color = AppColors.TextPrimary,
        fontSize = 16.sp,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp, horizontal = 4.dp)
    )
}

@Composable
fun CoverDownloaderDialog(
    book: Book,
    onClose: () -> Unit,
    onCoverUpdated: () -> Unit
) {
    val ctx = LocalContext.current
    var query by remember { mutableStateOf(book.title) }
    var customUrl by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<String>>(emptyList()) }
    var isLoading by remember { mutableStateOf(false) }
    var isDownloading by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    fun searchCovers(searchTerm: String) {
        if (searchTerm.isBlank()) return
        isLoading = true
        statusText = "Searching online covers…"
        results = emptyList()
        scope.launch(Dispatchers.IO) {
            try {
                val encoded = Uri.encode(searchTerm)
                val http = OkHttpClient()
                val url = "https://itunes.apple.com/search?term=$encoded&media=audiobook&limit=12"
                val req = Request.Builder().url(url).build()
                http.newCall(req).execute().use { resp ->
                    val bodyStr = resp.body?.string().orEmpty()
                    val json = JSONObject(bodyStr)
                    val arr = json.optJSONArray("results") ?: JSONArray()
                    val list = mutableListOf<String>()
                    for (i in 0 until arr.length()) {
                        val item = arr.getJSONObject(i)
                        val raw = item.optString("artworkUrl100").ifEmpty { item.optString("artworkUrl60") }
                        if (raw.isNotBlank()) {
                            val highRes = raw.replace("100x100bb", "600x600bb").replace("600x600", "600x600")
                            if (!list.contains(highRes)) list.add(highRes)
                        }
                    }
                    withContext(Dispatchers.Main) {
                        results = list
                        isLoading = false
                        statusText = if (list.isEmpty()) "No covers found. Try editing the search query." else ""
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    isLoading = false
                    statusText = "Search failed: ${e.message}"
                }
            }
        }
    }

    fun applyCoverFromUrl(imageUrl: String) {
        if (imageUrl.isBlank()) return
        isDownloading = true
        statusText = "Downloading cover image…"
        scope.launch(Dispatchers.IO) {
            try {
                val http = OkHttpClient()
                val req = Request.Builder().url(imageUrl).build()
                http.newCall(req).execute().use { resp ->
                    val bytes = resp.body?.bytes() ?: throw RuntimeException("Empty response body")
                    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        ?: throw RuntimeException("Failed to decode image")
                    CoverManager.saveCustomCover(ctx, book.id, bitmap)
                    withContext(Dispatchers.Main) {
                        isDownloading = false
                        onCoverUpdated()
                        onClose()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    isDownloading = false
                    statusText = "Download failed: ${e.message}"
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        searchCovers(book.title)
    }

    Dialog(onDismissRequest = onClose) {
        Surface(color = AppColors.DialogBg, shape = RoundedCornerShape(4.dp)) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
            ) {
                Text("Download cover image", color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(10.dp))

                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        label = { Text("Search query") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = { searchCovers(query) },
                        colors = ButtonDefaults.buttonColors(containerColor = AppColors.Cyan)
                    ) {
                        Text("Search", color = Color.Black)
                    }
                }

                if (statusText.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(statusText, color = AppColors.TextSecondary, fontSize = 13.sp)
                }

                if (isLoading || isDownloading) {
                    Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = AppColors.Cyan)
                    }
                } else if (results.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    Text("Select a cover image:", color = AppColors.TextPrimary, fontSize = 14.sp)
                    Spacer(Modifier.height(8.dp))
                    LazyRow(
                        Modifier
                            .fillMaxWidth()
                            .height(140.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(results) { imgUrl ->
                            Box(
                                Modifier
                                    .size(120.dp, 140.dp)
                                    .background(Color.Black, shape = RoundedCornerShape(4.dp))
                                    .clickable { applyCoverFromUrl(imgUrl) },
                                contentAlignment = Alignment.Center
                            ) {
                                AsyncUrlImage(url = imgUrl, modifier = Modifier.fillMaxSize())
                            }
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = customUrl,
                    onValueChange = { customUrl = it },
                    label = { Text("Or paste image URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (customUrl.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    TextButton(
                        onClick = { applyCoverFromUrl(customUrl.trim()) },
                        modifier = Modifier.align(Alignment.End)
                    ) {
                        Text("Use URL", color = AppColors.Cyan)
                    }
                }

                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onClose) {
                        Text("CLOSE", color = AppColors.Cyan)
                    }
                }
            }
        }
    }
}

@Composable
private fun AsyncUrlImage(url: String, modifier: Modifier = Modifier) {
    val bmp by produceState<Bitmap?>(null, url) {
        value = withContext(Dispatchers.IO) {
            try {
                val http = OkHttpClient()
                val req = Request.Builder().url(url).build()
                http.newCall(req).execute().use { resp ->
                    val bytes = resp.body?.bytes() ?: return@withContext null
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                }
            } catch (_: Exception) {
                null
            }
        }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        bmp?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            ?: CircularProgressIndicator(Modifier.size(24.dp), color = AppColors.Cyan, strokeWidth = 2.dp)
    }
}

fun getBookDisplayTitle(prefs: SharedPreferences, book: Book): String {
    val customTitle = prefs.getString("meta_title_${book.id}", null)
    return if (!customTitle.isNullOrBlank()) customTitle else book.title
}

@Composable
fun M4bMetadataEditorDialog(
    book: Book,
    prefs: SharedPreferences,
    onClose: () -> Unit,
    onUpdated: () -> Unit
) {
    val ctx = LocalContext.current
    var title by remember { mutableStateOf(prefs.getString("meta_title_${book.id}", book.title).orEmpty()) }
    var author by remember { mutableStateOf(prefs.getString("meta_artist_${book.id}", "").orEmpty()) }
    var album by remember { mutableStateOf(prefs.getString("meta_album_${book.id}", "").orEmpty()) }
    var genre by remember { mutableStateOf(prefs.getString("meta_genre_${book.id}", "").orEmpty()) }
    var year by remember { mutableStateOf(prefs.getString("meta_year_${book.id}", "").orEmpty()) }

    var isSaving by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    LaunchedEffect(book.id) {
        if (author.isEmpty() && book.files.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                try {
                    val m = MediaMetadataRetriever()
                    m.setDataSource(ctx, book.files.first())
                    val a: String? = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                        ?: m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_AUTHOR)
                    val alb: String? = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                    val g: String? = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE)
                    val y: String? = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_YEAR)
                    m.release()
                    withContext(Dispatchers.Main) {
                        if (a != null && author.isEmpty()) author = a
                        if (alb != null && album.isEmpty()) album = alb
                        if (g != null && genre.isEmpty()) genre = g
                        if (y != null && year.isEmpty()) year = y
                    }
                } catch (_: Exception) {}
            }
        }
    }

    Dialog(onDismissRequest = onClose) {
        Surface(color = AppColors.DialogBg, shape = RoundedCornerShape(4.dp)) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(20.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text("M4B Metadata Editor", color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(6.dp))
                Text(
                    if (book.files.isNotEmpty()) DocumentFile.fromSingleUri(ctx, book.files.first())?.name ?: book.title else book.title,
                    color = AppColors.TextSecondary,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(14.dp))

                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Title / Audiobook Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))

                OutlinedTextField(
                    value = author,
                    onValueChange = { author = it },
                    label = { Text("Author / Artist") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))

                OutlinedTextField(
                    value = album,
                    onValueChange = { album = it },
                    label = { Text("Book Series / Album") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = genre,
                        onValueChange = { genre = it },
                        label = { Text("Genre") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = year,
                        onValueChange = { year = it },
                        label = { Text("Year") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }

                if (statusText.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(statusText, color = AppColors.Cyan, fontSize = 12.sp)
                }

                Spacer(Modifier.height(16.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onClose, enabled = !isSaving) {
                        Text("CANCEL", color = AppColors.TextSecondary)
                    }
                    Spacer(Modifier.width(8.dp))
                    TextButton(
                        onClick = {
                            isSaving = true
                            statusText = "Saving metadata…"
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    val ed = prefs.edit()
                                    if (title.isNotBlank()) ed.putString("meta_title_${book.id}", title.trim())
                                    else ed.remove("meta_title_${book.id}")

                                    if (author.isNotBlank()) ed.putString("meta_artist_${book.id}", author.trim())
                                    else ed.remove("meta_artist_${book.id}")

                                    if (album.isNotBlank()) ed.putString("meta_album_${book.id}", album.trim())
                                    else ed.remove("meta_album_${book.id}")

                                    if (genre.isNotBlank()) ed.putString("meta_genre_${book.id}", genre.trim())
                                    else ed.remove("meta_genre_${book.id}")

                                    if (year.isNotBlank()) ed.putString("meta_year_${book.id}", year.trim())
                                    else ed.remove("meta_year_${book.id}")

                                    ed.apply()
                                }
                                isSaving = false
                                onUpdated()
                                onClose()
                            }
                        },
                        enabled = !isSaving
                    ) {
                        Text("SAVE", color = AppColors.Cyan)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TierListScreen(
    books: List<Book>,
    prefs: SharedPreferences,
    onOpenBook: (Book) -> Unit,
    onRefresh: () -> Unit,
    onBack: () -> Unit
) {
    val tierListOrder = listOf("S+", "S", "A", "B", "C", "D", "E", "F", "UNRANKED")
    var selectedBook by remember { mutableStateOf<Book?>(null) }
    var coverSearchBook by remember { mutableStateOf<Book?>(null) }
    var showTierSelectorBook by remember { mutableStateOf<Book?>(null) }
    var showEditLengthBook by remember { mutableStateOf<Book?>(null) }
    var showMetadataEditBook by remember { mutableStateOf<Book?>(null) }
    var showFilesManagerBook by remember { mutableStateOf<Book?>(null) }
    var coverVersion by remember { mutableIntStateOf(0) }

    val booksByTier = remember(books, coverVersion) {
        val map = mutableMapOf<String, MutableList<Book>>()
        for (t in tierListOrder) map[t] = mutableListOf()
        for (b in books) {
            val t = getBookTier(prefs, b.id)?.uppercase() ?: "UNRANKED"
            map.getOrPut(t) { mutableListOf() }.add(b)
        }
        map
    }

    if (selectedBook != null) {
        BookContextMenuDialog(
            book = selectedBook!!,
            prefs = prefs,
            onClose = { selectedBook = null },
            onDownloadCover = {
                val b = selectedBook!!
                selectedBook = null
                coverSearchBook = b
            },
            onSetTier = {
                val b = selectedBook!!
                selectedBook = null
                showTierSelectorBook = b
            },
            onEditLength = {
                val b = selectedBook!!
                selectedBook = null
                showEditLengthBook = b
            },
            onEditMetadata = {
                val b = selectedBook!!
                selectedBook = null
                showMetadataEditBook = b
            },
            onManageFiles = {
                val b = selectedBook!!
                selectedBook = null
                showFilesManagerBook = b
            },
            onRemoveFromLibrary = {
                selectedBook = null
                onRefresh()
            },
            onCoverUpdated = {
                coverVersion++
                onRefresh()
            }
        )
    }

    if (showTierSelectorBook != null) {
        TierSelectorDialog(
            book = showTierSelectorBook!!,
            prefs = prefs,
            onClose = { showTierSelectorBook = null },
            onUpdated = {
                coverVersion++
                onRefresh()
            }
        )
    }

    if (showEditLengthBook != null) {
        EditLengthDialog(
            book = showEditLengthBook!!,
            prefs = prefs,
            onClose = { showEditLengthBook = null },
            onUpdated = {
                coverVersion++
                onRefresh()
            }
        )
    }

    if (showMetadataEditBook != null) {
        M4bMetadataEditorDialog(
            book = showMetadataEditBook!!,
            prefs = prefs,
            onClose = { showMetadataEditBook = null },
            onUpdated = {
                coverVersion++
                onRefresh()
            }
        )
    }

    if (showFilesManagerBook != null) {
        BookFilesManagerDialog(
            book = showFilesManagerBook!!,
            prefs = prefs,
            onClose = { showFilesManagerBook = null },
            onUpdated = {
                coverVersion++
                onRefresh()
            }
        )
    }

    if (coverSearchBook != null) {
        CoverDownloaderDialog(
            book = coverSearchBook!!,
            onClose = { coverSearchBook = null },
            onCoverUpdated = {
                coverVersion++
                onRefresh()
            }
        )
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(AppColors.Black)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(56.dp)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) { BackArrowIcon() }
            Text(
                "Tier List Ranking",
                color = AppColors.TextPrimary,
                fontSize = 20.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f).padding(start = 8.dp)
            )
        }
        HorizontalDivider(color = AppColors.Divider, thickness = 1.dp)

        LazyColumn(
            Modifier
                .fillMaxSize()
                .padding(vertical = 8.dp)
        ) {
            items(tierListOrder) { tierKey ->
                val list = booksByTier[tierKey].orEmpty()
                if (list.isNotEmpty()) {
                    val tierColor = if (tierKey == "UNRANKED") Color.Gray else getTierColor(tierKey)
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 6.dp)
                    ) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Surface(
                                color = tierColor.copy(alpha = 0.25f),
                                border = BorderStroke(1.dp, tierColor),
                                shape = RoundedCornerShape(4.dp)
                            ) {
                                Text(
                                    tierKey,
                                    color = tierColor,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp)
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                            Text(
                                "${list.size} book${if (list.size > 1) "s" else ""}",
                                color = AppColors.TextSecondary,
                                fontSize = 13.sp
                            )
                        }

                        LazyRow(
                            Modifier.fillMaxWidth(),
                            contentPadding = PaddingValues(horizontal = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            items(list, key = { it.id }) { b ->
                                val title = getBookDisplayTitle(prefs, b)
                                Column(
                                    Modifier
                                        .width(100.dp)
                                        .combinedClickable(
                                            onClick = { onOpenBook(b) },
                                            onLongClick = { selectedBook = b }
                                        )
                                ) {
                                    Box(Modifier.size(100.dp, 120.dp)) {
                                        Cover(b.id, b.files.first(), Modifier.fillMaxSize(), key = coverVersion)
                                        if (b.isMissing) {
                                            Surface(
                                                color = Color(0xCC000000),
                                                modifier = Modifier.fillMaxSize()
                                            ) {
                                                Box(contentAlignment = Alignment.Center) {
                                                    Text(
                                                        "DELETED",
                                                        color = Color(0xFFFF4444),
                                                        fontSize = 11.sp,
                                                        fontWeight = FontWeight.Bold
                                                    )
                                                }
                                            }
                                        }
                                    }
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        title,
                                        color = if (b.isMissing) Color(0xFF888888) else Color.White,
                                        fontSize = 12.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        HorizontalDivider(color = AppColors.Divider, thickness = 0.5.dp)
                    }
                }
            }
        }
    }
}

@Composable
fun FolderContextMenuDialog(
    folder: LibraryEntry.FolderEntry,
    prefs: SharedPreferences,
    onClose: () -> Unit,
    onDownloadCover: () -> Unit,
    onCoverUpdated: () -> Unit
) {
    val ctx = LocalContext.current
    val hasCustom = remember(folder.id) { CoverManager.hasFolderCover(ctx, folder.id) }

    Dialog(onDismissRequest = onClose) {
        Surface(color = AppColors.DialogBg, shape = RoundedCornerShape(4.dp)) {
            Column(Modifier.fillMaxWidth().padding(20.dp)) {
                Text(
                    folder.name,
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(16.dp))

                ContextMenuItem("Download cover image for folder") {
                    onDownloadCover()
                }

                if (hasCustom) {
                    ContextMenuItem("Reset to default folder icon") {
                        CoverManager.removeFolderCover(ctx, folder.id)
                        onCoverUpdated()
                        onClose()
                    }
                }

                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onClose) {
                        Text("CANCEL", color = AppColors.Cyan)
                    }
                }
            }
        }
    }
}

@Composable
fun BookFilesManagerDialog(
    book: Book,
    prefs: SharedPreferences,
    onClose: () -> Unit,
    onUpdated: () -> Unit
) {
    val ctx = LocalContext.current
    val orderedBook = remember(book) { getOrderedBook(prefs, book) }
    val files = remember { orderedBook.files.toMutableStateList() }
    val durs = remember { orderedBook.durs.toMutableStateList() }
    var selectedFileUri by remember { mutableStateOf<Uri?>(null) }
    var showFileEditor by remember { mutableStateOf(false) }

    if (showFileEditor && selectedFileUri != null) {
        FileItemEditorDialog(
            fileUri = selectedFileUri!!,
            book = book,
            prefs = prefs,
            onClose = { showFileEditor = false; selectedFileUri = null },
            onUpdated = onUpdated
        )
    }

    Dialog(onDismissRequest = onClose) {
        Surface(color = AppColors.DialogBg, shape = RoundedCornerShape(4.dp)) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(20.dp)
                    .heightIn(max = 480.dp)
            ) {
                Text(
                    "Manage Parts & Reorder",
                    color = Color.White,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Medium
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    book.title,
                    color = AppColors.TextSecondary,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(12.dp))

                LazyColumn(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    itemsIndexed(files) { idx, uri ->
                        val fileName = DocumentFile.fromSingleUri(ctx, uri)?.name ?: "Part ${idx + 1}"
                        val fileTier = prefs.getString("tier_$uri", null)
                        val fileTitle = prefs.getString("meta_title_$uri", fileName)

                        Surface(
                            color = AppColors.Black,
                            border = BorderStroke(1.dp, AppColors.Divider),
                            shape = RoundedCornerShape(4.dp)
                        ) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        fileTitle ?: fileName,
                                        color = AppColors.TextPrimary,
                                        fontSize = 14.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            fmtHm(durs.getOrElse(idx) { 0L }),
                                            color = AppColors.TextSecondary,
                                            fontSize = 12.sp
                                        )
                                        if (fileTier != null) {
                                            Spacer(Modifier.width(6.dp))
                                            Surface(
                                                color = getTierColor(fileTier).copy(alpha = 0.2f),
                                                shape = RoundedCornerShape(2.dp)
                                            ) {
                                                Text(
                                                    fileTier,
                                                    color = getTierColor(fileTier),
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                                )
                                            }
                                        }
                                    }
                                }

                                Row {
                                    IconButton(
                                        onClick = {
                                            selectedFileUri = uri
                                            showFileEditor = true
                                        },
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Text("✎", color = AppColors.Cyan, fontSize = 14.sp)
                                    }
                                    IconButton(
                                        onClick = {
                                            if (idx > 0) {
                                                val u = files.removeAt(idx)
                                                val d = durs.removeAt(idx)
                                                files.add(idx - 1, u)
                                                durs.add(idx - 1, d)
                                            }
                                        },
                                        enabled = idx > 0,
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Text("▲", color = if (idx > 0) AppColors.TextPrimary else AppColors.TextMuted, fontSize = 12.sp)
                                    }
                                    IconButton(
                                        onClick = {
                                            if (idx < files.lastIndex) {
                                                val u = files.removeAt(idx)
                                                val d = durs.removeAt(idx)
                                                files.add(idx + 1, u)
                                                durs.add(idx + 1, d)
                                            }
                                        },
                                        enabled = idx < files.lastIndex,
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Text("▼", color = if (idx < files.lastIndex) AppColors.TextPrimary else AppColors.TextMuted, fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onClose) {
                        Text("CANCEL", color = AppColors.TextSecondary)
                    }
                    Spacer(Modifier.width(8.dp))
                    TextButton(
                        onClick = {
                            val orderStr = files.map { it.toString() }.joinToString(",")
                            prefs.edit().putString("file_order_${book.id}", orderStr).apply()
                            onUpdated()
                            onClose()
                        }
                    ) {
                        Text("SAVE ORDER", color = AppColors.Cyan)
                    }
                }
            }
        }
    }
}

@Composable
fun FileItemEditorDialog(
    fileUri: Uri,
    book: Book,
    prefs: SharedPreferences,
    onClose: () -> Unit,
    onUpdated: () -> Unit
) {
    val ctx = LocalContext.current
    val defaultName = DocumentFile.fromSingleUri(ctx, fileUri)?.name?.substringBeforeLast('.') ?: "Part"
    var title by remember { mutableStateOf(prefs.getString("meta_title_$fileUri", defaultName).orEmpty()) }
    var tier by remember { mutableStateOf(prefs.getString("tier_$fileUri", "").orEmpty()) }
    val tiers = listOf("S+", "S", "A", "B", "C", "D", "E", "F")

    Dialog(onDismissRequest = onClose) {
        Surface(color = AppColors.DialogBg, shape = RoundedCornerShape(4.dp)) {
            Column(Modifier.fillMaxWidth().padding(20.dp)) {
                Text("Edit Part / File", color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(12.dp))

                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Part Title") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(16.dp))

                Text("Rank / Tier:", color = AppColors.TextPrimary, fontSize = 14.sp)
                Spacer(Modifier.height(8.dp))
                LazyRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(tiers) { t ->
                        val isSelected = tier.equals(t, ignoreCase = true)
                        Surface(
                            color = if (isSelected) getTierColor(t) else AppColors.Black,
                            border = BorderStroke(1.dp, getTierColor(t)),
                            shape = RoundedCornerShape(4.dp),
                            modifier = Modifier
                                .size(40.dp)
                                .clickable {
                                    tier = if (tier == t) "" else t
                                }
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    t,
                                    color = if (isSelected) Color.Black else getTierColor(t),
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(20.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onClose) {
                        Text("CANCEL", color = AppColors.TextSecondary)
                    }
                    Spacer(Modifier.width(8.dp))
                    TextButton(
                        onClick = {
                            val ed = prefs.edit()
                            if (title.isNotBlank()) ed.putString("meta_title_$fileUri", title.trim())
                            else ed.remove("meta_title_$fileUri")

                            if (tier.isNotBlank()) ed.putString("tier_$fileUri", tier)
                            else ed.remove("tier_$fileUri")

                            ed.apply()
                            onUpdated()
                            onClose()
                        }
                    ) {
                        Text("SAVE", color = AppColors.Cyan)
                    }
                }
            }
        }
    }
}
