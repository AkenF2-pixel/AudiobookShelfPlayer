package com.example.audiobook

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.documentfile.provider.DocumentFile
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

@Composable
fun LibraryScreen(
    entries: List<LibraryEntry>,
    prefs: SharedPreferences,
    onFolder: () -> Unit,
    onRefresh: () -> Unit,
    onOpenBook: (Book) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenStats: () -> Unit
) {
    var tab by remember { mutableStateOf(LibraryTab.ALL) }
    var folderStack by remember { mutableStateOf(emptyList<LibraryEntry.FolderEntry>()) }
    var menuOpen by remember { mutableStateOf(false) }
    var searchOpen by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var sortMode by remember { mutableIntStateOf(0) } // 0 = name, 1 = recent, 2 = length
    var showTracker by remember { mutableStateOf(false) }
    var showHelp by remember { mutableStateOf(false) }

    val showSearchBtn = prefs.getBoolean("pref_search", false)
    val showSortBtn = prefs.getBoolean("pref_sort", false)
    val folderViewEnabled = prefs.getBoolean("pref_folder_view", true)
    val lastId = prefs.getString("last", null)

    if (showTracker) TrackerDialog(prefs) { showTracker = false }
    if (showHelp) HelpDialog { showHelp = false }

    val currentList: List<LibraryEntry> = remember(entries, folderStack, folderViewEnabled) {
        when {
            !folderViewEnabled -> flattenBooks(entries).map { LibraryEntry.BookEntry(it) }
            folderStack.isNotEmpty() -> folderStack.last().children
            else -> entries
        }
    }

    val filtered = remember(currentList, tab, query, sortMode, lastId) {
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
                TextButton(onClick = { sortMode = (sortMode + 1) % 3 }) {
                    Text(
                        when (sortMode) {
                            1 -> "Recent"
                            2 -> "Length"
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
            IconButton(onClick = onRefresh) {
                RefreshIcon()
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
                        text = { Text("Playback statistics", color = AppColors.TextPrimary, fontSize = 16.sp) },
                        onClick = { menuOpen = false; onOpenStats() }
                    )
                    DropdownMenuItem(
                        text = { Text("Tracker sync", color = AppColors.TextPrimary, fontSize = 16.sp) },
                        onClick = { menuOpen = false; showTracker = true }
                    )
                    DropdownMenuItem(
                        text = { Text("Help", color = AppColors.TextPrimary, fontSize = 16.sp) },
                        onClick = { menuOpen = false; showHelp = true }
                    )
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
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .height(104.dp)
                                    .background(AppColors.Black)
                                    .clickable { folderStack = folderStack + entry },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    Modifier.size(104.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    FolderFilledIcon(Modifier.size(72.dp))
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
                            val titleColor = if (isSelected) Color.White else Color(0xFFCCCCCC)
                            val subColor = if (isSelected) Color.White else AppColors.TextSecondary
                            val frac = (done.toFloat() / total.toFloat()).coerceIn(0f, 1f)

                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .height(104.dp)
                                    .background(rowBg)
                                    .clickable { onOpenBook(b) },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(Modifier.size(104.dp)) {
                                    Cover(b.files.first(), Modifier.fillMaxSize())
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
                                        b.title,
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
                                    Text(
                                        rightText,
                                        color = subColor,
                                        fontSize = 14.sp,
                                        modifier = Modifier.align(Alignment.End)
                                    )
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
    var showTracker by remember { mutableStateOf(false) }

    if (showTracker) TrackerDialog(prefs) { showTracker = false }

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
            SettingsActionRow(
                "Progress tracker sync",
                prefs.getString("gh_gist", "")?.takeIf { it.isNotBlank() }?.let { "Gist: $it" } ?: "Not configured"
            ) { showTracker = true }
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
                    Cover(b.files.first(), Modifier.size(100.dp))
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
fun TrackerDialog(prefs: SharedPreferences, onClose: () -> Unit) {
    var token by remember { mutableStateOf(prefs.getString("gh_token", "").orEmpty()) }
    var gist by remember { mutableStateOf(prefs.getString("gh_gist", "").orEmpty()) }
    Dialog(onDismissRequest = onClose) {
        Surface(color = AppColors.DialogBg, shape = RoundedCornerShape(2.dp)) {
            Column(Modifier.fillMaxWidth().padding(20.dp)) {
                Text("Progress tracker sync", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(8.dp))
                Text(
                    "Use the same GitHub token and gist ID as your tracker.",
                    color = AppColors.TextSecondary,
                    fontSize = 13.sp
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    token,
                    { token = it },
                    label = { Text("GitHub token") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    gist,
                    { gist = it },
                    label = { Text("Gist ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (Tracker.status.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text(Tracker.status, color = AppColors.TextSecondary, fontSize = 12.sp)
                }
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClose) { Text("CANCEL", color = AppColors.Cyan) }
                    TextButton({
                        prefs.edit().putString("gh_token", token.trim()).putString("gh_gist", gist.trim()).apply()
                        onClose()
                    }) { Text("OK", color = AppColors.Cyan) }
                }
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
                        "• Use Settings → Progress tracker sync to connect your GitHub Gist tracker.",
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
