package com.example.audiobook

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.documentfile.provider.DocumentFile
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

private enum class PlayerSubScreen { PLAYER, BOOKMARKS, CHARACTERS }

@Composable
fun PlayerScreen(
    book: Book,
    allBooks: List<Book>,
    p: MediaController,
    prefs: SharedPreferences,
    onSwitchBook: (Book) -> Unit,
    onBackToLibrary: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenStats: () -> Unit
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val drawerState = rememberDrawerState(DrawerValue.Closed)

    val offsets = remember(book) { book.durs.runningFold(0L) { a, b -> a + b } }
    val total = offsets.last().coerceAtLeast(1L)
    val chapters by produceState(initialValue = defaultFileChapters(ctx, book), key1 = book.id) {
        value = withContext(Dispatchers.IO) { loadChapters(ctx, book, prefs) }
    }

    var pos by remember { mutableLongStateOf(p.currentPosition.coerceAtLeast(0L)) }
    var idx by remember { mutableIntStateOf(p.currentMediaItemIndex) }
    var playing by remember { mutableStateOf(p.isPlaying) }
    var speed by remember { mutableFloatStateOf(prefs.getFloat("speed", p.playbackParameters.speed)) }
    var sleepEnd by remember { mutableLongStateOf(0L) }
    var sleepEndOfChapter by remember { mutableStateOf(false) }
    var locked by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    var sliderVal by remember { mutableFloatStateOf(0f) }

    var subScreen by remember { mutableStateOf(PlayerSubScreen.PLAYER) }
    var showChapters by remember { mutableStateOf(false) }
    var showFiles by remember { mutableStateOf(false) }
    var showSpeed by remember { mutableStateOf(false) }
    var showEq by remember { mutableStateOf(false) }
    var showSleep by remember { mutableStateOf(false) }
    var showCast by remember { mutableStateOf(false) }
    var showLink by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    var bms by remember(book.id) { mutableStateOf(prefs.getStringSet("bm_${book.id}", emptySet())!!.toSet()) }

    fun save() {
        prefs.edit()
            .putString("pos_${book.id}", "${p.currentMediaItemIndex}:${p.currentPosition}")
            .putString("last", book.id)
            .putLong("played_at_${book.id}", System.currentTimeMillis())
            .apply()
    }

    fun seekGlobal(targetGlobalMs: Long) {
        val clamped = targetGlobalMs.coerceIn(0L, total)
        val i = offsets.dropLast(1).indexOfLast { it <= clamped }.coerceIn(0, book.files.lastIndex)
        val local = (clamped - offsets[i]).coerceAtLeast(0L)
        p.seekTo(i, local)
        idx = i
        pos = local
        save()
    }

    DisposableEffect(p, book.id) {
        val l = object : Player.Listener {
            override fun onIsPlayingChanged(v: Boolean) {
                playing = v
                save()
            }

            override fun onMediaItemTransition(m: MediaItem?, r: Int) {
                idx = p.currentMediaItemIndex
                pos = p.currentPosition.coerceAtLeast(0L)
                save()
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                idx = p.currentMediaItemIndex
                pos = p.currentPosition.coerceAtLeast(0L)
            }
        }
        p.addListener(l)
        onDispose {
            save()
            p.removeListener(l)
        }
    }

    LaunchedEffect(p, book.id) {
        var tick = 0
        var lastChIdx = -1
        while (true) {
            pos = p.currentPosition.coerceAtLeast(0L)
            idx = p.currentMediaItemIndex
            val curGlobal = offsets[idx.coerceIn(0, book.files.lastIndex)] + pos
            val curChIdx = chapters.indexOfLast { it.globalStartMs <= curGlobal }.coerceAtLeast(0)
            if (sleepEndOfChapter && lastChIdx >= 0 && curChIdx != lastChIdx) {
                p.pause()
                sleepEndOfChapter = false
                sleepEnd = 0L
            }
            lastChIdx = curChIdx
            if (sleepEnd > 0L && System.currentTimeMillis() >= sleepEnd) {
                p.pause()
                sleepEnd = 0L
            }
            if (p.isPlaying) {
                recordListeningStats(prefs, book, 500L)
            }
            if (++tick % 10 == 0 && p.isPlaying) save()
            delay(500)
        }
    }

    val safeFileIdx = idx.coerceIn(0, book.files.lastIndex)
    val global = (offsets[safeFileIdx] + pos).coerceIn(0L, total)
    val chIdx = chapters.indexOfLast { it.globalStartMs <= global }.coerceAtLeast(0)
    val curCh = chapters.getOrNull(chIdx)

    when (subScreen) {
        PlayerSubScreen.BOOKMARKS -> {
            BookmarksScreen(
                book = book,
                bookmarks = bms,
                offsets = offsets,
                chapters = chapters,
                playing = playing,
                onBack = { subScreen = PlayerSubScreen.PLAYER },
                onAdd = {
                    val entry = "${p.currentMediaItemIndex}:${p.currentPosition}"
                    bms = bms + entry
                    prefs.edit().putStringSet("bm_${book.id}", bms).apply()
                },
                onDelete = { entry ->
                    bms = bms - entry
                    prefs.edit().putStringSet("bm_${book.id}", bms).apply()
                },
                onSelect = { fileIdx, filePos ->
                    p.seekTo(fileIdx, filePos)
                    subScreen = PlayerSubScreen.PLAYER
                },
                onRewind = { seekGlobal(global - 10_000L) },
                onTogglePlay = { if (p.isPlaying) p.pause() else p.play() }
            )
            return
        }
        PlayerSubScreen.CHARACTERS -> {
            CharactersScreen(
                book = book,
                prefs = prefs,
                playing = playing,
                onBack = { subScreen = PlayerSubScreen.PLAYER },
                onRewind = { seekGlobal(global - 10_000L) },
                onTogglePlay = { if (p.isPlaying) p.pause() else p.play() }
            )
            return
        }
        PlayerSubScreen.PLAYER -> Unit
    }

    val currentFileName = remember(book, safeFileIdx) {
        DocumentFile.fromSingleUri(ctx, book.files[safeFileIdx])?.name ?: "File ${safeFileIdx + 1}"
    }
    val formatTag = remember(currentFileName) {
        currentFileName.substringAfterLast('.', "").uppercase().ifBlank { "AUDIO" }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = !locked,
        drawerContent = {
            ModalDrawerSheet(
                drawerContainerColor = AppColors.Black,
                modifier = Modifier.width(300.dp)
            ) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .navigationBarsPadding()
                ) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(56.dp)
                            .clickable {
                                scope.launch { drawerState.close() }
                                onBackToLibrary()
                            }
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = { scope.launch { drawerState.close() } }) {
                            BackArrowIcon()
                        }
                        Text(
                            "Library",
                            color = AppColors.TextPrimary,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(start = 8.dp)
                        )
                    }
                    HorizontalDivider(color = AppColors.Divider, thickness = 1.dp)
                    val drawerBooks = remember(allBooks, book.id) {
                        val started = allBooks.filter {
                            it.id == book.id || prefs.getString("pos_${it.id}", "0:0") != "0:0"
                        }
                        started.ifEmpty { allBooks }
                    }
                    LazyColumn(Modifier.fillMaxSize()) {
                        items(drawerBooks, key = { it.id }) { b ->
                            val isCur = b.id == book.id
                            val sp = prefs.getString("pos_${b.id}", "0:0")!!.split(":")
                            val bIdx = sp.getOrNull(0)?.toIntOrNull()?.coerceIn(0, b.files.lastIndex) ?: 0
                            val bPos = sp.getOrNull(1)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                            val bTotal = b.durs.sum().coerceAtLeast(1L)
                            val bDone = (b.durs.take(bIdx).sum() + bPos).coerceIn(0L, bTotal)
                            val frac = (bDone.toFloat() / bTotal.toFloat()).coerceIn(0f, 1f)

                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        scope.launch { drawerState.close() }
                                        if (b.id != book.id) onSwitchBook(b)
                                    }
                                    .padding(vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(Modifier.size(76.dp)) {
                                    Cover(b.files.first(), Modifier.fillMaxSize())
                                    if (bDone > 0L) {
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
                                Text(
                                    b.title,
                                    color = if (isCur) AppColors.Cyan else Color(0xFFCCCCCC),
                                    fontSize = 16.sp,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 12.dp)
                                )
                            }
                            HorizontalDivider(color = AppColors.Divider, thickness = 1.dp)
                        }
                    }
                }
            }
        }
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .background(AppColors.Black)
                .statusBarsPadding()
                .navigationBarsPadding(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Top Toolbar
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = { scope.launch { drawerState.open() } }, enabled = !locked) {
                    MenuLinesIcon(tint = if (locked) AppColors.TextMuted else AppColors.TextPrimary)
                }
                Spacer(Modifier.weight(1f))
                Text(
                    formatTag,
                    color = AppColors.TextSecondary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clickable(enabled = !locked) { showLink = true }
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                )
                Text(
                    if (chapters.size > 1) "CH" else "ID3",
                    color = if (chapters.size > 1) AppColors.Cyan else AppColors.TextSecondary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clickable(enabled = !locked) { showChapters = true }
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                )
                IconButton(onClick = { showLink = true }, enabled = !locked) {
                    RefreshIcon(
                        Modifier.size(20.dp),
                        tint = if (locked) AppColors.TextMuted else AppColors.TextPrimary
                    )
                }
                IconButton(onClick = { showCast = true }, enabled = !locked) {
                    CastIcon(tint = if (locked) AppColors.TextMuted else AppColors.TextPrimary)
                }
                Box {
                    IconButton(onClick = { menuOpen = true }, enabled = !locked) {
                        MoreVertIcon(tint = if (locked) AppColors.TextMuted else AppColors.TextPrimary)
                    }
                    DropdownMenu(
                        expanded = menuOpen,
                        onDismissRequest = { menuOpen = false },
                        containerColor = AppColors.MenuBg
                    ) {
                        DropdownMenuItem(
                            text = { Text("Library", color = AppColors.TextPrimary) },
                            onClick = { menuOpen = false; onBackToLibrary() }
                        )
                        DropdownMenuItem(
                            text = { Text("Link to tracker", color = AppColors.TextPrimary) },
                            onClick = { menuOpen = false; showLink = true }
                        )
                        DropdownMenuItem(
                            text = { Text("Playback statistics", color = AppColors.TextPrimary) },
                            onClick = { menuOpen = false; onOpenStats() }
                        )
                        DropdownMenuItem(
                            text = { Text("Settings", color = AppColors.TextPrimary) },
                            onClick = { menuOpen = false; onOpenSettings() }
                        )
                    }
                }
            }

            // Quick Action Bar
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = { showSleep = true }, enabled = !locked) {
                    SleepIcon(
                        active = sleepEnd > 0L || sleepEndOfChapter,
                        tint = if (locked) AppColors.TextMuted else AppColors.TextSecondary
                    )
                }
                IconButton(onClick = { showEq = true }, enabled = !locked) {
                    SpeakerIcon(tint = if (locked) AppColors.TextMuted else AppColors.TextSecondary)
                }
                IconButton(onClick = { showEq = true }, enabled = !locked) {
                    EqualizerBarsIcon(tint = if (locked) AppColors.TextMuted else AppColors.TextSecondary)
                }
                Text(
                    "${fmtSpeed(speed)}x",
                    color = when {
                        locked -> AppColors.TextMuted
                        speed != 1f -> AppColors.Cyan
                        else -> AppColors.TextPrimary
                    },
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clickable(enabled = !locked) { showSpeed = true }
                        .padding(horizontal = 6.dp, vertical = 4.dp)
                )
                IconButton(onClick = { subScreen = PlayerSubScreen.CHARACTERS }, enabled = !locked) {
                    PeopleIcon(tint = if (locked) AppColors.TextMuted else AppColors.TextSecondary)
                }
                IconButton(onClick = { subScreen = PlayerSubScreen.BOOKMARKS }, enabled = !locked) {
                    BookmarkRibbonIcon(tint = if (locked) AppColors.TextMuted else AppColors.TextSecondary)
                }
                IconButton(onClick = { locked = !locked }) {
                    LockPadIcon(locked = locked)
                }
            }

            // Book title + thin cyan progress bar + Read / Left line
            Text(
                book.title,
                color = Color(0xFFBDBDBD),
                fontSize = 15.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp)
            )
            val bookFrac = (global.toFloat() / total.toFloat()).coerceIn(0f, 1f)
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .background(Color(0xFF333333))
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(bookFrac)
                        .fillMaxHeight()
                        .background(AppColors.Cyan)
                )
            }
            Text(
                "Read ${fmtHms(global)} of ${fmtHms(total)}   ${global * 100 / total}%   Left ${fmtHms((total - global).coerceAtLeast(0L))}",
                color = AppColors.TextSecondary,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 4.dp, bottom = 6.dp)
            )

            // Large Square Cover Art with centered Play/Pause Overlay
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    Modifier
                        .fillMaxHeight()
                        .aspectRatio(1f, matchHeightConstraintsFirst = true)
                        .clickable(enabled = !locked) { if (p.isPlaying) p.pause() else p.play() },
                    contentAlignment = Alignment.Center
                ) {
                    Cover(book.files[safeFileIdx], Modifier.fillMaxSize())
                    PlayPauseOverlayIcon(playing = playing)
                }
            }

            // File + Chapter Selector Row with Prev/Next track/chapter buttons
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                    if (!locked) {
                        IconButton(onClick = {
                            val cur = chapters.getOrNull(chIdx)
                            val targetIdx = if (cur != null && (global - cur.globalStartMs > 3000L || chIdx == 0)) chIdx else (chIdx - 1).coerceAtLeast(0)
                            chapters.getOrNull(targetIdx)?.let { target ->
                                p.seekTo(target.fileIndex, target.posInFileMs)
                            }
                        }) {
                            SkipTrackIcon(next = false)
                        }
                    }
                }
                Column(
                    Modifier
                        .weight(1f)
                        .padding(horizontal = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Row(
                        Modifier
                            .clickable(enabled = !locked) { showFiles = true }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Text(
                            currentFileName,
                            color = Color(0xFFD0D0D0),
                            fontSize = 14.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (!locked) {
                            Spacer(Modifier.width(4.dp))
                            DownChevronIcon()
                        }
                    }
                    Row(
                        Modifier
                            .clickable(enabled = !locked) { showChapters = true }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Text(
                            curCh?.title ?: "",
                            color = Color(0xFFB0B0B0),
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (!locked) {
                            Spacer(Modifier.width(4.dp))
                            DownChevronIcon()
                        }
                    }
                }
                Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                    if (!locked) {
                        IconButton(onClick = {
                            chapters.getOrNull(chIdx + 1)?.let { next ->
                                p.seekTo(next.fileIndex, next.posInFileMs)
                            }
                        }) {
                            SkipTrackIcon(next = true)
                        }
                    }
                }
            }

            // Chapter Scrubber Slider + Elapsed / Remaining Timestamps
            val chStart = curCh?.globalStartMs ?: 0L
            val chDur = (curCh?.durationMs?.takeIf { it > 0L } ?: total).coerceAtLeast(1L)
            val chElapsed = (global - chStart).coerceIn(0L, chDur)
            val previewElapsed = if (dragging) (sliderVal * chDur).toLong() else chElapsed
            val previewRem = (chDur - previewElapsed).coerceAtLeast(0L)

            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    fmtHms(previewElapsed),
                    color = AppColors.TextSecondary,
                    fontSize = 12.sp,
                    modifier = Modifier.widthIn(min = 44.dp)
                )
                Slider(
                    value = if (dragging) sliderVal else (chElapsed.toFloat() / chDur.toFloat()).coerceIn(0f, 1f),
                    onValueChange = { if (!locked) { dragging = true; sliderVal = it } },
                    onValueChangeFinished = {
                        if (!locked) {
                            seekGlobal(chStart + (sliderVal * chDur).toLong())
                            dragging = false
                        }
                    },
                    enabled = !locked,
                    colors = SliderDefaults.colors(
                        thumbColor = AppColors.Cyan,
                        activeTrackColor = AppColors.Cyan,
                        inactiveTrackColor = AppColors.TrackInactive,
                        disabledThumbColor = AppColors.Cyan,
                        disabledActiveTrackColor = AppColors.Cyan,
                        disabledInactiveTrackColor = AppColors.TrackInactive
                    ),
                    modifier = Modifier.weight(1f).padding(horizontal = 4.dp)
                )
                Text(
                    "-${fmtHms(previewRem)}",
                    color = AppColors.TextSecondary,
                    fontSize = 12.sp,
                    textAlign = TextAlign.End,
                    modifier = Modifier.widthIn(min = 48.dp)
                )
            }

            // Bottom Seek Buttons (hidden when locked, matching screenshot 11)
            if (!locked) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp, top = 2.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SeekButton(forward = false, label = "1 m") { seekGlobal(global - 60_000L) }
                    SeekButton(forward = false, label = "10 s") { seekGlobal(global - 10_000L) }
                    SeekButton(forward = true, label = "10 s") { seekGlobal(global + 10_000L) }
                    SeekButton(forward = true, label = "1 m") { seekGlobal(global + 60_000L) }
                }
            } else {
                Spacer(Modifier.height(12.dp))
            }
        }
    }

    if (showChapters) {
        SelectChapterDialog(
            chapters = chapters,
            currentIdx = chIdx,
            onSelect = { ch ->
                p.seekTo(ch.fileIndex, ch.posInFileMs)
                showChapters = false
            },
            onDismiss = { showChapters = false }
        )
    }

    if (showFiles) {
        SelectFileDialog(
            ctx = ctx,
            book = book,
            offsets = offsets,
            currentFileIdx = safeFileIdx,
            onSelect = { i ->
                p.seekTo(i, 0L)
                showFiles = false
            },
            onDismiss = { showFiles = false }
        )
    }

    if (showSpeed) {
        PlaybackSpeedDialog(
            initialSpeed = speed,
            initialSkipSilence = prefs.getBoolean("skip_silence", false),
            onApply = { newSpeed, skipSilence ->
                speed = newSpeed
                prefs.edit()
                    .putFloat("speed", newSpeed)
                    .putBoolean("skip_silence", skipSilence)
                    .apply()
                p.setPlaybackSpeed(newSpeed)
                showSpeed = false
            },
            onDismiss = { showSpeed = false }
        )
    }

    if (showEq) {
        EqualizerDialog(
            prefs = prefs,
            onDismiss = { showEq = false }
        )
    }

    if (showSleep) {
        SleepTimerDialog(
            sleepEnd = sleepEnd,
            endOfChapter = sleepEndOfChapter,
            onSetMinutes = { min ->
                sleepEndOfChapter = false
                sleepEnd = if (min <= 0) 0L else System.currentTimeMillis() + min * 60_000L
                showSleep = false
            },
            onSetEndOfChapter = {
                sleepEnd = 0L
                sleepEndOfChapter = true
                showSleep = false
            },
            onDismiss = { showSleep = false }
        )
    }

    if (showCast) {
        CastDialog(ctx) { showCast = false }
    }

    if (showLink) {
        LinkDialog(book, prefs) { showLink = false }
    }
}

@Composable
private fun SeekButton(forward: Boolean, label: String, onClick: () -> Unit) {
    Column(
        Modifier
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        DoubleSkipIcon(forward = forward, modifier = Modifier.size(34.dp))
        Text(label, color = AppColors.TextSecondary, fontSize = 13.sp)
    }
}

private fun fmtSpeed(s: Float): String {
    val r = (s * 100f).roundToInt() / 100f
    return if (r * 10f == (r * 10f).roundToInt().toFloat()) "%.1f".format(r) else "%.2f".format(r)
}

@Composable
private fun SelectChapterDialog(
    chapters: List<Chapter>,
    currentIdx: Int,
    onSelect: (Chapter) -> Unit,
    onDismiss: () -> Unit
) {
    var showLength by remember { mutableStateOf(true) }
    var showPosition by remember { mutableStateOf(false) }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = (currentIdx - 1).coerceAtLeast(0))

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            color = AppColors.DialogBg,
            shape = RoundedCornerShape(2.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.fillMaxWidth()) {
                Text(
                    "Select chapter",
                    color = Color.White,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(start = 24.dp, top = 20.dp, end = 24.dp, bottom = 12.dp)
                )
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp)
                ) {
                    itemsIndexed(chapters) { i, ch ->
                        val isCur = i == currentIdx
                        val rightText = when {
                            showLength && showPosition -> "${fmtHms(ch.globalStartMs)} · ${fmtHms(ch.durationMs)}"
                            showLength -> fmtHms(ch.durationMs)
                            showPosition -> fmtHms(ch.globalStartMs)
                            else -> ""
                        }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { onSelect(ch) }
                                .padding(horizontal = 24.dp, vertical = 11.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                ch.title,
                                color = if (isCur) AppColors.Cyan else AppColors.TextPrimary,
                                fontSize = 16.sp,
                                modifier = Modifier.weight(1f).padding(end = 12.dp)
                            )
                            if (rightText.isNotEmpty()) {
                                Text(
                                    rightText,
                                    color = if (isCur) AppColors.Cyan else Color(0xFFCCCCCC),
                                    fontSize = 16.sp
                                )
                            }
                        }
                    }
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 16.dp, top = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = showLength,
                        onCheckedChange = { showLength = it },
                        colors = CheckboxDefaults.colors(
                            checkedColor = AppColors.Cyan,
                            checkmarkColor = Color.Black,
                            uncheckedColor = AppColors.TextSecondary
                        )
                    )
                    Text(
                        "Length",
                        color = AppColors.TextPrimary,
                        fontSize = 15.sp,
                        modifier = Modifier.clickable { showLength = !showLength }
                    )
                    Spacer(Modifier.width(12.dp))
                    Checkbox(
                        checked = showPosition,
                        onCheckedChange = { showPosition = it },
                        colors = CheckboxDefaults.colors(
                            checkedColor = AppColors.Cyan,
                            checkmarkColor = Color.Black,
                            uncheckedColor = AppColors.TextSecondary
                        )
                    )
                    Text(
                        "Position",
                        color = AppColors.TextPrimary,
                        fontSize = 15.sp,
                        modifier = Modifier.clickable { showPosition = !showPosition }
                    )
                }
                Row(
                    Modifier.fillMaxWidth().padding(end = 12.dp, bottom = 8.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("CANCEL", color = AppColors.Cyan, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
    }
}

@Composable
private fun SelectFileDialog(
    ctx: Context,
    book: Book,
    offsets: List<Long>,
    currentFileIdx: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    var showLength by remember { mutableStateOf(false) }
    var showPosition by remember { mutableStateOf(true) }
    val names = remember(book) {
        book.files.mapIndexed { i, uri ->
            DocumentFile.fromSingleUri(ctx, uri)?.name ?: "File ${i + 1}"
        }
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            color = AppColors.DialogBg,
            shape = RoundedCornerShape(2.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.fillMaxWidth()) {
                Text(
                    "Select file",
                    color = Color.White,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(start = 24.dp, top = 20.dp, end = 24.dp, bottom = 12.dp)
                )
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                    itemsIndexed(names) { i, name ->
                        val isCur = i == currentFileIdx
                        val startMs = offsets.getOrElse(i) { 0L }
                        val lenMs = book.durs.getOrElse(i) { 0L }
                        val rightText = when {
                            showLength && showPosition -> "${fmtHms(startMs)} · ${fmtHms(lenMs)}"
                            showLength -> fmtHms(lenMs)
                            showPosition -> fmtHms(startMs)
                            else -> ""
                        }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { onSelect(i) }
                                .padding(horizontal = 24.dp, vertical = 11.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                name,
                                color = if (isCur) AppColors.Cyan else AppColors.TextPrimary,
                                fontSize = 16.sp,
                                modifier = Modifier.weight(1f).padding(end = 12.dp)
                            )
                            if (rightText.isNotEmpty()) {
                                Text(
                                    rightText,
                                    color = if (isCur) AppColors.Cyan else Color(0xFFCCCCCC),
                                    fontSize = 16.sp
                                )
                            }
                        }
                    }
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 16.dp, top = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = showLength,
                        onCheckedChange = { showLength = it },
                        colors = CheckboxDefaults.colors(
                            checkedColor = AppColors.Cyan,
                            checkmarkColor = Color.Black,
                            uncheckedColor = AppColors.TextSecondary
                        )
                    )
                    Text(
                        "Length",
                        color = AppColors.TextPrimary,
                        fontSize = 15.sp,
                        modifier = Modifier.clickable { showLength = !showLength }
                    )
                    Spacer(Modifier.width(12.dp))
                    Checkbox(
                        checked = showPosition,
                        onCheckedChange = { showPosition = it },
                        colors = CheckboxDefaults.colors(
                            checkedColor = AppColors.Cyan,
                            checkmarkColor = Color.Black,
                            uncheckedColor = AppColors.TextSecondary
                        )
                    )
                    Text(
                        "Position",
                        color = AppColors.TextPrimary,
                        fontSize = 15.sp,
                        modifier = Modifier.clickable { showPosition = !showPosition }
                    )
                }
                Row(
                    Modifier.fillMaxWidth().padding(end = 12.dp, bottom = 8.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("CANCEL", color = AppColors.Cyan, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
    }
}

@Composable
private fun PlaybackSpeedDialog(
    initialSpeed: Float,
    initialSkipSilence: Boolean,
    onApply: (Float, Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    var spd by remember { mutableFloatStateOf(initialSpeed.coerceIn(0.5f, 3.0f)) }
    var skipSilence by remember { mutableStateOf(initialSkipSilence) }

    Dialog(onDismissRequest = onDismiss) {
        Surface(color = AppColors.DialogBg, shape = RoundedCornerShape(2.dp)) {
            Column(Modifier.fillMaxWidth().padding(start = 24.dp, top = 20.dp, end = 24.dp, bottom = 12.dp)) {
                Text("Playback speed", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(14.dp))
                Text(
                    "${fmtSpeed(spd)}x",
                    color = Color.White,
                    fontSize = 18.sp,
                    modifier = Modifier.align(Alignment.CenterHorizontally)
                )
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { spd = (spd - 0.1f).coerceAtLeast(0.5f) }) {
                        Text("−", color = Color(0xFFCCCCCC), fontSize = 24.sp)
                    }
                    Slider(
                        value = spd,
                        onValueChange = { spd = (it * 20f).roundToInt() / 20f },
                        valueRange = 0.5f..3.0f,
                        colors = SliderDefaults.colors(
                            thumbColor = AppColors.Cyan,
                            activeTrackColor = AppColors.Cyan,
                            inactiveTrackColor = AppColors.TrackInactive
                        ),
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = { spd = (spd + 0.1f).coerceAtMost(3.0f) }) {
                        Text("+", color = Color(0xFFCCCCCC), fontSize = 22.sp)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    listOf(1.0f, 1.25f, 1.5f, 1.75f, 2.0f).forEach { p ->
                        val isSel = kotlin.math.abs(spd - p) < 0.02f
                        Text(
                            "${fmtSpeed(p)}x",
                            color = if (isSel) AppColors.Cyan else AppColors.TextPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .clickable { spd = p }
                                .padding(vertical = 8.dp, horizontal = 4.dp)
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = skipSilence,
                        onCheckedChange = { skipSilence = it },
                        colors = CheckboxDefaults.colors(
                            checkedColor = AppColors.Cyan,
                            checkmarkColor = Color.Black,
                            uncheckedColor = AppColors.TextSecondary
                        )
                    )
                    Text(
                        "Skip silence",
                        color = AppColors.TextPrimary,
                        fontSize = 15.sp,
                        modifier = Modifier.clickable { skipSilence = !skipSilence }
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { onApply(spd, skipSilence) }) {
                        Text("OK", color = AppColors.Cyan, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
    }
}

@Composable
private fun EqualizerDialog(prefs: SharedPreferences, onDismiss: () -> Unit) {
    val bands = remember {
        mutableStateListOf(
            prefs.getFloat("eq_band_0", 0f),
            prefs.getFloat("eq_band_1", 0f),
            prefs.getFloat("eq_band_2", 0f),
            prefs.getFloat("eq_band_3", 0f),
            prefs.getFloat("eq_band_4", 0f)
        )
    }
    var balance by remember { mutableFloatStateOf(prefs.getFloat("eq_balance", 0f)) }
    var mono by remember { mutableStateOf(prefs.getBoolean("eq_mono", false)) }
    var pitch by remember { mutableFloatStateOf(prefs.getFloat("pitch", 1f)) }
    var noiseRed by remember { mutableStateOf(prefs.getBoolean("eq_nr", false)) }

    val labels = listOf("60\nHz", "230\nHz", "910\nHz", "4\nkHz", "14\nkHz")

    fun persist() {
        val e = prefs.edit()
        bands.forEachIndexed { idx, v -> e.putFloat("eq_band_$idx", v) }
        e.putFloat("eq_balance", balance)
        e.putBoolean("eq_mono", mono)
        e.putFloat("pitch", pitch)
        e.putBoolean("eq_nr", noiseRed)
        e.apply()
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(color = AppColors.DialogBg, shape = RoundedCornerShape(2.dp)) {
            Column(Modifier.fillMaxWidth().padding(start = 20.dp, top = 20.dp, end = 20.dp, bottom = 10.dp)) {
                Text("Equalizer", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Medium)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    Text(
                        "Reset",
                        color = AppColors.TextPrimary,
                        fontSize = 14.sp,
                        modifier = Modifier
                            .clickable {
                                for (i in bands.indices) bands[i] = 0f
                                balance = 0f
                                mono = false
                                pitch = 1f
                                noiseRed = false
                                persist()
                            }
                            .padding(8.dp)
                    )
                }
                Spacer(Modifier.height(4.dp))
                Row(
                    Modifier.fillMaxWidth().height(170.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(
                        Modifier.fillMaxHeight().padding(end = 6.dp),
                        verticalArrangement = Arrangement.SpaceBetween,
                        horizontalAlignment = Alignment.End
                    ) {
                        Text("+15 dB", color = AppColors.TextSecondary, fontSize = 12.sp)
                        Text("0 dB", color = AppColors.TextSecondary, fontSize = 12.sp)
                        Text("-15 dB", color = AppColors.TextSecondary, fontSize = 12.sp)
                    }
                    bands.forEachIndexed { idx, db ->
                        VerticalBandSlider(
                            value = (db + 15f) / 30f,
                            onValueChange = { frac ->
                                bands[idx] = (frac * 30f - 15f).coerceIn(-15f, 15f)
                                persist()
                            },
                            modifier = Modifier.weight(1f).fillMaxHeight()
                        )
                    }
                }
                Row(Modifier.fillMaxWidth().padding(start = 46.dp, top = 4.dp)) {
                    labels.forEach { lbl ->
                        Text(
                            lbl,
                            color = AppColors.TextSecondary,
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center,
                            lineHeight = 14.sp,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Balance", color = AppColors.TextPrimary, fontSize = 14.sp, modifier = Modifier.width(60.dp))
                    Slider(
                        value = balance,
                        onValueChange = { balance = it; persist() },
                        valueRange = -1f..1f,
                        colors = SliderDefaults.colors(
                            thumbColor = AppColors.Cyan,
                            activeTrackColor = AppColors.Cyan,
                            inactiveTrackColor = AppColors.TrackInactive
                        ),
                        modifier = Modifier.weight(1f)
                    )
                    Checkbox(
                        checked = mono,
                        onCheckedChange = { mono = it; persist() },
                        colors = CheckboxDefaults.colors(
                            checkedColor = AppColors.Cyan,
                            checkmarkColor = Color.Black,
                            uncheckedColor = AppColors.TextSecondary
                        )
                    )
                    Text("Mono", color = AppColors.TextPrimary, fontSize = 14.sp)
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Pitch", color = AppColors.TextPrimary, fontSize = 14.sp, modifier = Modifier.width(60.dp))
                    Slider(
                        value = pitch,
                        onValueChange = { pitch = it; persist() },
                        valueRange = 0.5f..1.5f,
                        colors = SliderDefaults.colors(
                            thumbColor = AppColors.Cyan,
                            activeTrackColor = AppColors.Cyan,
                            inactiveTrackColor = AppColors.TrackInactive
                        ),
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = noiseRed,
                        onCheckedChange = { noiseRed = it; persist() },
                        colors = CheckboxDefaults.colors(
                            checkedColor = AppColors.Cyan,
                            checkmarkColor = Color.Black,
                            uncheckedColor = AppColors.TextSecondary
                        )
                    )
                    Text(
                        "Noise reduction",
                        color = AppColors.TextPrimary,
                        fontSize = 14.sp,
                        modifier = Modifier.clickable { noiseRed = !noiseRed; persist() }
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { persist(); onDismiss() }) {
                        Text("OK", color = AppColors.Cyan, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
    }
}

@Composable
private fun VerticalBandSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    val cur by rememberUpdatedState(onValueChange)
    Box(
        modifier
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    val frac = 1f - (offset.y / size.height.toFloat()).coerceIn(0f, 1f)
                    cur(frac)
                }
            }
            .pointerInput(Unit) {
                detectDragGestures { change, _ ->
                    change.consume()
                    val frac = 1f - (change.position.y / size.height.toFloat()).coerceIn(0f, 1f)
                    cur(frac)
                }
            }
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val cx = size.width / 2f
            val topY = 12.dp.toPx()
            val botY = size.height - 12.dp.toPx()
            val thumbY = botY - value.coerceIn(0f, 1f) * (botY - topY)
            drawLine(AppColors.TrackInactive, Offset(cx, topY), Offset(cx, thumbY), strokeWidth = 3.dp.toPx(), cap = StrokeCap.Round)
            drawLine(AppColors.Cyan, Offset(cx, thumbY), Offset(cx, botY), strokeWidth = 3.dp.toPx(), cap = StrokeCap.Round)
            drawCircle(AppColors.Cyan, 7.dp.toPx(), Offset(cx, thumbY))
        }
    }
}

@Composable
private fun SleepTimerDialog(
    sleepEnd: Long,
    endOfChapter: Boolean,
    onSetMinutes: (Int) -> Unit,
    onSetEndOfChapter: () -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(color = AppColors.DialogBg, shape = RoundedCornerShape(2.dp)) {
            Column(Modifier.fillMaxWidth().padding(vertical = 16.dp)) {
                Text(
                    "Sleep timer",
                    color = Color.White,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp)
                )
                listOf(10, 15, 30, 45, 60, 90).forEach { m ->
                    Text(
                        "$m minutes",
                        color = AppColors.TextPrimary,
                        fontSize = 16.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSetMinutes(m) }
                            .padding(horizontal = 24.dp, vertical = 12.dp)
                    )
                }
                Text(
                    "End of current chapter",
                    color = if (endOfChapter) AppColors.Cyan else AppColors.TextPrimary,
                    fontSize = 16.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSetEndOfChapter() }
                        .padding(horizontal = 24.dp, vertical = 12.dp)
                )
                if (sleepEnd > 0L || endOfChapter) {
                    Text(
                        "Turn off",
                        color = AppColors.Cyan,
                        fontSize = 16.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSetMinutes(0) }
                            .padding(horizontal = 24.dp, vertical = 12.dp)
                    )
                }
                Row(Modifier.fillMaxWidth().padding(end = 12.dp), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) {
                        Text("CANCEL", color = AppColors.Cyan, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
    }
}

@Composable
private fun CastDialog(ctx: Context, onDismiss: () -> Unit) {
    val outputs = remember {
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .mapNotNull { dev ->
                    val name = dev.productName?.toString()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val type = when (dev.type) {
                        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth"
                        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired"
                        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB"
                        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Phone Speaker"
                        else -> "Audio Output"
                    }
                    "$name ($type)"
                }
                .distinct()
        } catch (_: Exception) {
            emptyList()
        }
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(color = AppColors.DialogBg, shape = RoundedCornerShape(2.dp)) {
            Column(Modifier.fillMaxWidth().padding(24.dp)) {
                Text("Cast to", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(16.dp))
                if (outputs.isEmpty()) {
                    Text("No external audio output devices found.", color = AppColors.TextSecondary, fontSize = 15.sp)
                } else {
                    outputs.forEach { label ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { onDismiss() }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CastIcon(tint = AppColors.TextPrimary)
                            Spacer(Modifier.width(16.dp))
                            Text(label, color = AppColors.TextPrimary, fontSize = 16.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BookmarksScreen(
    book: Book,
    bookmarks: Set<String>,
    offsets: List<Long>,
    chapters: List<Chapter>,
    playing: Boolean,
    onBack: () -> Unit,
    onAdd: () -> Unit,
    onDelete: (String) -> Unit,
    onSelect: (Int, Long) -> Unit,
    onRewind: () -> Unit,
    onTogglePlay: () -> Unit
) {
    val sorted = remember(bookmarks) {
        bookmarks.sortedBy {
            it.substringBefore(':').toLongOrNull()?.times(1_000_000_000L)?.plus(
                it.substringAfter(':').toLongOrNull() ?: 0L
            ) ?: 0L
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(AppColors.Black)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack) { BackArrowIcon() }
                Text(
                    "Bookmarks",
                    color = AppColors.TextPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(start = 8.dp)
                )
            }
            HorizontalDivider(color = AppColors.Divider, thickness = 1.dp)

            LazyColumn(Modifier.fillMaxSize()) {
                items(sorted) { b ->
                    val parts = b.split(":")
                    val fIdx = parts.getOrNull(0)?.toIntOrNull()?.coerceIn(0, book.files.lastIndex) ?: 0
                    val fPos = parts.getOrNull(1)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                    val gPos = offsets.getOrElse(fIdx) { 0L } + fPos
                    val ch = chapters.lastOrNull { it.globalStartMs <= gPos }

                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(fIdx, fPos) }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(ch?.title ?: "File ${fIdx + 1}", color = AppColors.TextPrimary, fontSize = 16.sp)
                            Text(fmtHms(gPos), color = AppColors.TextSecondary, fontSize = 13.sp)
                        }
                        TextButton(onClick = { onDelete(b) }) {
                            Text("Remove", color = AppColors.Cyan, fontSize = 13.sp)
                        }
                    }
                    HorizontalDivider(color = AppColors.Divider, thickness = 1.dp)
                }
            }
        }

        Column(
            Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 18.dp, bottom = 18.dp),
            horizontalAlignment = Alignment.End
        ) {
            FloatingActionButton(
                onClick = onAdd,
                shape = CircleShape,
                containerColor = AppColors.Cyan,
                contentColor = Color.White
            ) {
                Text("+", fontSize = 26.sp, color = Color.White)
            }
            Spacer(Modifier.height(14.dp))
            Row {
                FloatingActionButton(
                    onClick = onRewind,
                    shape = CircleShape,
                    containerColor = AppColors.Cyan,
                    contentColor = Color.White
                ) {
                    DoubleSkipIcon(forward = false, modifier = Modifier.size(26.dp), tint = Color.White)
                }
                Spacer(Modifier.width(14.dp))
                FloatingActionButton(
                    onClick = onTogglePlay,
                    shape = CircleShape,
                    containerColor = AppColors.Cyan,
                    contentColor = Color.White
                ) {
                    Text(if (playing) "❚❚" else "▶", fontSize = 18.sp, color = Color.White)
                }
            }
        }
    }
}

private data class CharacterNote(val name: String, val description: String)

@Composable
private fun CharactersScreen(
    book: Book,
    prefs: SharedPreferences,
    playing: Boolean,
    onBack: () -> Unit,
    onRewind: () -> Unit,
    onTogglePlay: () -> Unit
) {
    var itemsList by remember(book.id) {
        val raw = prefs.getString("chars_${book.id}", "[]") ?: "[]"
        val parsed = try {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                CharacterNote(o.optString("n"), o.optString("d"))
            }
        } catch (_: Exception) {
            emptyList()
        }
        mutableStateOf(parsed)
    }
    var showAdd by remember { mutableStateOf(false) }

    fun saveChars(list: List<CharacterNote>) {
        itemsList = list
        val arr = JSONArray()
        list.forEach { c -> arr.put(JSONObject().put("n", c.name).put("d", c.description)) }
        prefs.edit().putString("chars_${book.id}", arr.toString()).apply()
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(AppColors.Black)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack) { BackArrowIcon() }
                Text(
                    "Characters",
                    color = AppColors.TextPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(start = 8.dp)
                )
            }
            HorizontalDivider(color = AppColors.Divider, thickness = 1.dp)

            LazyColumn(Modifier.fillMaxSize()) {
                itemsIndexed(itemsList) { idx, c ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(c.name, color = AppColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                            if (c.description.isNotBlank()) {
                                Text(c.description, color = AppColors.TextSecondary, fontSize = 14.sp)
                            }
                        }
                        TextButton(onClick = { saveChars(itemsList.filterIndexed { i, _ -> i != idx }) }) {
                            Text("Remove", color = AppColors.Cyan, fontSize = 13.sp)
                        }
                    }
                    HorizontalDivider(color = AppColors.Divider, thickness = 1.dp)
                }
            }
        }

        Column(
            Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 18.dp, bottom = 18.dp),
            horizontalAlignment = Alignment.End
        ) {
            FloatingActionButton(
                onClick = { showAdd = true },
                shape = CircleShape,
                containerColor = AppColors.Cyan,
                contentColor = Color.White
            ) {
                Text("+", fontSize = 26.sp, color = Color.White)
            }
            Spacer(Modifier.height(14.dp))
            Row {
                FloatingActionButton(
                    onClick = onRewind,
                    shape = CircleShape,
                    containerColor = AppColors.Cyan,
                    contentColor = Color.White
                ) {
                    DoubleSkipIcon(forward = false, modifier = Modifier.size(26.dp), tint = Color.White)
                }
                Spacer(Modifier.width(14.dp))
                FloatingActionButton(
                    onClick = onTogglePlay,
                    shape = CircleShape,
                    containerColor = AppColors.Cyan,
                    contentColor = Color.White
                ) {
                    Text(if (playing) "❚❚" else "▶", fontSize = 18.sp, color = Color.White)
                }
            }
        }

        if (showAdd) {
            var name by remember { mutableStateOf("") }
            var desc by remember { mutableStateOf("") }
            Dialog(onDismissRequest = { showAdd = false }) {
                Surface(color = AppColors.DialogBg, shape = RoundedCornerShape(2.dp)) {
                    Column(Modifier.fillMaxWidth().padding(24.dp)) {
                        Text("Character", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.height(12.dp))
                        TextField(
                            value = name,
                            onValueChange = { name = it },
                            placeholder = { Text("Name", color = AppColors.TextSecondary) },
                            singleLine = true,
                            colors = TextFieldDefaults.colors(
                                focusedContainerColor = Color.Transparent,
                                unfocusedContainerColor = Color.Transparent,
                                focusedIndicatorColor = AppColors.Cyan,
                                unfocusedIndicatorColor = AppColors.TextSecondary,
                                focusedTextColor = Color.White,
                                unfocusedTextColor = Color.White
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(Modifier.height(8.dp))
                        TextField(
                            value = desc,
                            onValueChange = { desc = it },
                            placeholder = { Text("Description", color = AppColors.TextSecondary) },
                            colors = TextFieldDefaults.colors(
                                focusedContainerColor = Color.Transparent,
                                unfocusedContainerColor = Color.Transparent,
                                focusedIndicatorColor = AppColors.Cyan,
                                unfocusedIndicatorColor = AppColors.TextSecondary,
                                focusedTextColor = Color.White,
                                unfocusedTextColor = Color.White
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(Modifier.height(14.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { showAdd = false }) {
                                Text("CANCEL", color = AppColors.Cyan, fontWeight = FontWeight.Medium)
                            }
                            TextButton(onClick = {
                                if (name.isNotBlank()) saveChars(itemsList + CharacterNote(name.trim(), desc.trim()))
                                showAdd = false
                            }) {
                                Text("OK", color = AppColors.Cyan, fontWeight = FontWeight.Medium)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun LinkDialog(book: Book, prefs: SharedPreferences, onClose: () -> Unit) {
    val t = prefs.getString("gh_token", "").orEmpty()
    val g = prefs.getString("gh_gist", "").orEmpty()
    val titles by produceState<List<String>?>(null) {
        value = if (t.isBlank() || g.isBlank()) emptyList() else withContext(Dispatchers.IO) {
            try { Tracker.titles(t, g) } catch (e: Exception) { Tracker.status = "Load failed: ${e.message}"; emptyList() }
        }
    }
    val linked = prefs.getString("link_${book.id}", null)
    Dialog(onDismissRequest = onClose) {
        Surface(color = AppColors.DialogBg, shape = RoundedCornerShape(2.dp)) {
            Column(Modifier.fillMaxWidth().padding(20.dp)) {
                Text("Link to tracker entry", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(8.dp))
                Text(
                    if (t.isBlank() || g.isBlank()) "Set the token and gist ID in Settings → Progress tracker sync first."
                    else Tracker.status.ifEmpty { "Matches by title automatically. Tap an entry to link manually." },
                    color = AppColors.TextSecondary,
                    fontSize = 13.sp
                )
                TextButton(onClick = { prefs.edit().remove("link_${book.id}").apply(); onClose() }) {
                    Text("Auto-match by title", color = AppColors.Cyan)
                }
                LazyColumn(Modifier.heightIn(max = 260.dp)) {
                    items(titles ?: emptyList()) { s ->
                        Text(
                            s,
                            color = if (s == linked) AppColors.Cyan else AppColors.TextPrimary,
                            fontSize = 15.sp,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    prefs.edit().putString("link_${book.id}", s).apply()
                                    onClose()
                                }
                                .padding(vertical = 8.dp, horizontal = 4.dp)
                        )
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onClose) { Text("CLOSE", color = AppColors.Cyan) }
                }
            }
        }
    }
}
