package com.example.audiobook

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.MetadataRetriever
import androidx.media3.extractor.metadata.flac.VorbisComment
import androidx.media3.extractor.metadata.id3.ChapterFrame
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import org.json.JSONArray
import org.json.JSONObject
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SeekableByteChannel
import java.util.concurrent.TimeUnit

data class Chapter(
    val title: String,
    val fileIndex: Int,
    val posInFileMs: Long,
    val globalStartMs: Long,
    val durationMs: Long
)

internal data class RawChapter(val startMs: Long, val title: String)

private val MP4_EXT = setOf("m4b", "m4a", "mp4", "m4p", "m4r")

fun defaultFileChapters(ctx: Context, book: Book): List<Chapter> {
    val offsets = book.durs.runningFold(0L) { a, x -> a + x }
    return book.files.indices.map { i ->
        val name = if (book.files.size == 1) book.title else fileDisplayName(ctx, book.files[i], i)
        Chapter(
            title = name,
            fileIndex = i,
            posInFileMs = 0L,
            globalStartMs = offsets[i],
            durationMs = book.durs.getOrElse(i) { 0L }
        )
    }
}

private fun fileDisplayName(ctx: Context, uri: Uri, index: Int): String {
    val name = DocumentFile.fromSingleUri(ctx, uri)?.name
    return name?.substringBeforeLast('.')?.takeIf { it.isNotBlank() } ?: "Part ${index + 1}"
}

fun loadChapters(ctx: Context, book: Book, prefs: SharedPreferences): List<Chapter> {
    val cacheKey = "chap_${book.id}"
    val totalDur = book.durs.sum()
    readChapterCache(prefs.getString(cacheKey, null), book.files.size, totalDur)?.let { return it }

    val offsets = book.durs.runningFold(0L) { a, x -> a + x }
    val out = mutableListOf<Chapter>()

    for (i in book.files.indices) {
        val uri = book.files[i]
        val rawDur = book.durs.getOrElse(i) { 0L }
        val fileDur = if (rawDur > 0L) rawDur else getAudioDurationMs(ctx, uri)
        val ext = DocumentFile.fromSingleUri(ctx, uri)?.name?.substringAfterLast('.', "")?.lowercase().orEmpty()
        val mime = ctx.contentResolver.getType(uri).orEmpty().lowercase()

        val raw = if (ext in MP4_EXT || mime.contains("mp4")) {
            extractMp4Chapters(ctx, uri)
        } else {
            extractMedia3Chapters(ctx, uri)
        }.sortedBy { it.startMs }

        if (raw.isEmpty()) {
            val title = if (book.files.size == 1) book.title else fileDisplayName(ctx, uri, i)
            out += Chapter(title, i, 0L, offsets[i], fileDur)
        } else {
            for (k in raw.indices) {
                val start = raw[k].startMs.coerceAtLeast(0L)
                val end = if (k + 1 < raw.size) raw[k + 1].startMs else fileDur.coerceAtLeast(start)
                val title = raw[k].title.ifBlank { "Chapter ${k + 1}" }
                out += Chapter(
                    title = title,
                    fileIndex = i,
                    posInFileMs = start,
                    globalStartMs = offsets[i] + start,
                    durationMs = (end - start).coerceAtLeast(0L)
                )
            }
        }
    }

    val result = out.ifEmpty { defaultFileChapters(ctx, book) }
    writeChapterCache(prefs, cacheKey, book.files.size, totalDur, result)
    return result
}

private fun readChapterCache(json: String?, fileCount: Int, totalDur: Long): List<Chapter>? {
    if (json.isNullOrBlank()) return null
    return try {
        val obj = JSONObject(json)
        if (obj.optInt("f", -1) != fileCount || obj.optLong("d", -1L) != totalDur) return null
        val arr = obj.getJSONArray("c")
        List(arr.length()) { idx ->
            val it = arr.getJSONObject(idx)
            Chapter(
                title = it.getString("t"),
                fileIndex = it.getInt("i"),
                posInFileMs = it.getLong("p"),
                globalStartMs = it.getLong("g"),
                durationMs = it.getLong("d")
            )
        }
    } catch (_: Exception) {
        null
    }
}

private fun writeChapterCache(
    prefs: SharedPreferences,
    key: String,
    fileCount: Int,
    totalDur: Long,
    chapters: List<Chapter>
) {
    val arr = JSONArray()
    for (c in chapters) {
        arr.put(
            JSONObject()
                .put("t", c.title)
                .put("i", c.fileIndex)
                .put("p", c.posInFileMs)
                .put("g", c.globalStartMs)
                .put("d", c.durationMs)
        )
    }
    val root = JSONObject().put("f", fileCount).put("d", totalDur).put("c", arr)
    prefs.edit().putString(key, root.toString()).apply()
}

@androidx.annotation.OptIn(UnstableApi::class)
private fun extractMedia3Chapters(ctx: Context, uri: Uri): List<RawChapter> {
    return try {
        val groups = MetadataRetriever.retrieveMetadata(ctx, MediaItem.fromUri(uri))
            .get(5, TimeUnit.SECONDS)
        val id3 = mutableListOf<RawChapter>()
        val vorbisTimes = mutableMapOf<Int, Long>()
        val vorbisNames = mutableMapOf<Int, String>()

        for (g in 0 until groups.length) {
            val group = groups[g]
            for (t in 0 until group.length) {
                val meta = group.getFormat(t).metadata ?: continue
                for (m in 0 until meta.length()) {
                    when (val entry = meta[m]) {
                        is ChapterFrame -> {
                            var title = ""
                            for (s in 0 until entry.subFrameCount) {
                                val sub = entry.getSubFrame(s)
                                if (sub is TextInformationFrame && sub.id == "TIT2") {
                                    title = sub.values.firstOrNull().orEmpty().trim()
                                    if (title.isNotEmpty()) break
                                }
                            }
                            id3 += RawChapter(
                                startMs = entry.startTimeMs.toLong().coerceAtLeast(0L),
                                title = title.ifBlank { entry.chapterId }
                            )
                        }
                        is VorbisComment -> {
                            val k = entry.key
                            if (k.startsWith("CHAPTER")) {
                                val rest = k.removePrefix("CHAPTER")
                                if (rest.endsWith("NAME")) {
                                    rest.removeSuffix("NAME").toIntOrNull()?.let { n ->
                                        vorbisNames[n] = entry.value.trim()
                                    }
                                } else {
                                    rest.toIntOrNull()?.let { n ->
                                        parseVorbisTimestampMs(entry.value)?.let { ms ->
                                            vorbisTimes[n] = ms
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (id3.isNotEmpty()) return id3
        if (vorbisTimes.isNotEmpty()) {
            return vorbisTimes.keys.sorted().map { n ->
                RawChapter(vorbisTimes.getValue(n), vorbisNames[n].orEmpty())
            }
        }
        emptyList()
    } catch (_: Exception) {
        emptyList()
    }
}

internal fun parseVorbisTimestampMs(raw: String): Long? {
    val parts = raw.trim().split(":")
    return try {
        when (parts.size) {
            3 -> {
                val h = parts[0].toLong()
                val m = parts[1].toLong()
                val sMs = (parts[2].toDouble() * 1000.0).toLong()
                ((h * 3600L) + (m * 60L)) * 1000L + sMs
            }
            2 -> {
                val m = parts[0].toLong()
                val sMs = (parts[1].toDouble() * 1000.0).toLong()
                (m * 60L) * 1000L + sMs
            }
            else -> null
        }
    } catch (_: Exception) {
        null
    }
}

private fun extractMp4Chapters(ctx: Context, uri: Uri): List<RawChapter> {
    return try {
        ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            FileInputStream(pfd.fileDescriptor).channel.use { ch ->
                parseMp4Chapters(ch)
            }
        } ?: emptyList()
    } catch (_: Exception) {
        emptyList()
    }
}

internal fun parseMp4Chapters(ch: SeekableByteChannel): List<RawChapter> {
    val fileSize = ch.size()
    val hdr = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
    while (ch.position() + 8 <= fileSize) {
        val boxStart = ch.position()
        hdr.clear()
        hdr.limit(8)
        if (!readFully(ch, hdr)) break
        hdr.flip()
        val size32 = hdr.int.toLong() and 0xFFFF_FFFFL
        val type = fourCc(hdr.get(), hdr.get(), hdr.get(), hdr.get())
        var headerLen = 8L
        var boxSize = size32
        if (size32 == 1L) {
            if (boxStart + 16 > fileSize) break
            hdr.clear()
            hdr.limit(8)
            if (!readFully(ch, hdr)) break
            hdr.flip()
            boxSize = hdr.long
            headerLen = 16L
        } else if (size32 == 0L) {
            boxSize = fileSize - boxStart
        }
        if (boxSize < headerLen) break
        val boxEnd = (boxStart + boxSize).coerceAtMost(fileSize)

        if (type == "moov") {
            val payloadSize = boxEnd - (boxStart + headerLen)
            if (payloadSize <= 0L || payloadSize > 64L * 1024L * 1024L) return emptyList()
            val moovBuf = ByteBuffer.allocate(payloadSize.toInt()).order(ByteOrder.BIG_ENDIAN)
            if (!readFully(ch, moovBuf)) return emptyList()
            moovBuf.flip()
            return parseMoovChapters(moovBuf, ch)
        }
        ch.position(boxEnd)
    }
    return emptyList()
}

private class Mp4TrackInfo {
    var trackId: Int = -1
    var timescale: Long = 0L
    var handlerType: String = ""
    val stts = mutableListOf<Pair<Long, Long>>()
    val stsc = mutableListOf<Triple<Int, Int, Int>>()
    var constSampleSize: Int = 0
    var sampleCount: Int = 0
    var sampleSizes: IntArray = IntArray(0)
    var chunkOffsets: LongArray = LongArray(0)
}

private fun parseMoovChapters(buf: ByteBuffer, ch: SeekableByteChannel): List<RawChapter> {
    var chplChapters = emptyList<RawChapter>()
    val chapRefIds = mutableSetOf<Int>()
    val tracks = mutableListOf<Mp4TrackInfo>()

    walkBoxes(buf, 0, buf.limit()) { type, pStart, pEnd ->
        when (type) {
            "udta" -> {
                walkBoxes(buf, pStart, pEnd) { uType, uStart, uEnd ->
                    if (uType == "chpl") {
                        chplChapters = parseChpl(buf, uStart, uEnd)
                    }
                }
            }
            "trak" -> {
                val track = Mp4TrackInfo()
                walkBoxes(buf, pStart, pEnd) { tType, tStart, tEnd ->
                    when (tType) {
                        "tkhd" -> {
                            if (tEnd - tStart >= 16) {
                                val ver = buf.get(tStart).toInt() and 0xFF
                                val idOff = if (ver == 0) tStart + 12 else tStart + 20
                                if (idOff + 4 <= tEnd) track.trackId = buf.getInt(idOff)
                            }
                        }
                        "tref" -> {
                            walkBoxes(buf, tStart, tEnd) { rType, rStart, rEnd ->
                                if (rType == "chap") {
                                    var p = rStart
                                    while (p + 4 <= rEnd) {
                                        chapRefIds += buf.getInt(p)
                                        p += 4
                                    }
                                }
                            }
                        }
                        "mdia" -> parseMdia(buf, tStart, tEnd, track)
                    }
                }
                tracks += track
            }
        }
    }

    val chapTrack = tracks.firstOrNull {
        it.trackId in chapRefIds && it.timescale > 0 && it.sampleCount > 0 && it.chunkOffsets.isNotEmpty()
    } ?: tracks.firstOrNull {
        (it.handlerType == "text" || it.handlerType == "sbtl") &&
            it.timescale > 0 && it.sampleCount > 0 && it.chunkOffsets.isNotEmpty()
    }

    val trackChapters = if (chapTrack != null) readTrackChapters(chapTrack, ch) else emptyList()
    return when {
        trackChapters.isNotEmpty() && trackChapters.size >= chplChapters.size -> trackChapters
        chplChapters.isNotEmpty() -> chplChapters
        else -> trackChapters
    }
}

private fun parseMdia(buf: ByteBuffer, start: Int, end: Int, track: Mp4TrackInfo) {
    walkBoxes(buf, start, end) { type, pStart, pEnd ->
        when (type) {
            "mdhd" -> {
                if (pEnd - pStart >= 16) {
                    val ver = buf.get(pStart).toInt() and 0xFF
                    val tsOff = if (ver == 0) pStart + 12 else pStart + 20
                    if (tsOff + 4 <= pEnd) {
                        track.timescale = buf.getInt(tsOff).toLong() and 0xFFFF_FFFFL
                    }
                }
            }
            "hdlr" -> {
                if (pEnd - pStart >= 12) {
                    track.handlerType = fourCc(
                        buf.get(pStart + 8), buf.get(pStart + 9),
                        buf.get(pStart + 10), buf.get(pStart + 11)
                    )
                }
            }
            "minf" -> {
                walkBoxes(buf, pStart, pEnd) { mType, mStart, mEnd ->
                    if (mType == "stbl") parseStbl(buf, mStart, mEnd, track)
                }
            }
        }
    }
}

private fun parseStbl(buf: ByteBuffer, start: Int, end: Int, track: Mp4TrackInfo) {
    walkBoxes(buf, start, end) { type, pStart, pEnd ->
        when (type) {
            "stts" -> {
                if (pEnd - pStart >= 8) {
                    val n = buf.getInt(pStart + 4).coerceIn(0, 100_000)
                    var p = pStart + 8
                    repeat(n) {
                        if (p + 8 <= pEnd) {
                            val cnt = buf.getInt(p).toLong() and 0xFFFF_FFFFL
                            val delta = buf.getInt(p + 4).toLong() and 0xFFFF_FFFFL
                            track.stts += cnt to delta
                            p += 8
                        }
                    }
                }
            }
            "stsc" -> {
                if (pEnd - pStart >= 8) {
                    val n = buf.getInt(pStart + 4).coerceIn(0, 100_000)
                    var p = pStart + 8
                    repeat(n) {
                        if (p + 12 <= pEnd) {
                            track.stsc += Triple(buf.getInt(p), buf.getInt(p + 4), buf.getInt(p + 8))
                            p += 12
                        }
                    }
                }
            }
            "stsz" -> {
                if (pEnd - pStart >= 12) {
                    track.constSampleSize = buf.getInt(pStart + 4)
                    val count = buf.getInt(pStart + 8).coerceIn(0, 10_000)
                    track.sampleCount = count
                    if (track.constSampleSize == 0 && count > 0) {
                        val sizes = IntArray(count)
                        var p = pStart + 12
                        var i = 0
                        while (i < count && p + 4 <= pEnd) {
                            sizes[i++] = buf.getInt(p)
                            p += 4
                        }
                        track.sampleSizes = sizes
                    }
                }
            }
            "stco" -> {
                if (pEnd - pStart >= 8) {
                    val n = buf.getInt(pStart + 4).coerceIn(0, 100_000)
                    val offs = LongArray(n)
                    var p = pStart + 8
                    var i = 0
                    while (i < n && p + 4 <= pEnd) {
                        offs[i++] = buf.getInt(p).toLong() and 0xFFFF_FFFFL
                        p += 4
                    }
                    track.chunkOffsets = offs
                }
            }
            "co64" -> {
                if (pEnd - pStart >= 8) {
                    val n = buf.getInt(pStart + 4).coerceIn(0, 100_000)
                    val offs = LongArray(n)
                    var p = pStart + 8
                    var i = 0
                    while (i < n && p + 8 <= pEnd) {
                        offs[i++] = buf.getLong(p)
                        p += 8
                    }
                    track.chunkOffsets = offs
                }
            }
        }
    }
}

private fun readTrackChapters(track: Mp4TrackInfo, ch: SeekableByteChannel): List<RawChapter> {
    if (track.stsc.isEmpty() || track.chunkOffsets.isEmpty()) return emptyList()
    val sampleCount = track.sampleCount.coerceAtMost(10_000)
    if (sampleCount <= 0) return emptyList()

    // Expand start ticks per sample from stts
    val startTicks = LongArray(sampleCount)
    var curSample = 0
    var accTicks = 0L
    for ((cnt, delta) in track.stts) {
        var rem = cnt
        while (rem > 0 && curSample < sampleCount) {
            startTicks[curSample++] = accTicks
            accTicks += delta
            rem--
        }
        if (curSample >= sampleCount) break
    }

    // Map each sample to (fileOffset, size) via stsc + chunkOffsets
    val out = mutableListOf<RawChapter>()
    var sampleIdx = 0
    var stscIdx = 0
    val sampleBuf = ByteBuffer.allocate(4096)
    val fileSize = ch.size()

    for (chunkIdx in track.chunkOffsets.indices) {
        if (sampleIdx >= sampleCount) break
        val chunkNum = chunkIdx + 1
        while (stscIdx + 1 < track.stsc.size && track.stsc[stscIdx + 1].first <= chunkNum) {
            stscIdx++
        }
        val samplesInChunk = track.stsc[stscIdx].second
        var offset = track.chunkOffsets[chunkIdx]
        for (s in 0 until samplesInChunk) {
            if (sampleIdx >= sampleCount) break
            val sz = if (track.constSampleSize != 0) track.constSampleSize else track.sampleSizes.getOrElse(sampleIdx) { 0 }
            val startMs = (startTicks[sampleIdx] * 1000L) / track.timescale
            if (sz >= 2 && offset >= 0 && offset + sz <= fileSize) {
                val readLen = sz.coerceAtMost(sampleBuf.capacity())
                ch.position(offset)
                sampleBuf.clear()
                sampleBuf.limit(readLen)
                if (readFully(ch, sampleBuf)) {
                    val arr = sampleBuf.array()
                    val textLen = (((arr[0].toInt() and 0xFF) shl 8) or (arr[1].toInt() and 0xFF))
                        .coerceAtMost(readLen - 2)
                    val title = decodeChapterText(arr, textLen).trim()
                    out += RawChapter(startMs, title)
                }
            }
            offset += sz
            sampleIdx++
        }
    }
    return out
}

private fun decodeChapterText(bytes: ByteArray, length: Int): String {
    if (length <= 0) return ""
    if (length >= 2) {
        val b0 = bytes[2]
        val b1 = bytes[3]
        if (b0 == 0xFE.toByte() && b1 == 0xFF.toByte()) {
            return String(bytes, 4, length - 2, Charsets.UTF_16BE)
        }
        if (b0 == 0xFF.toByte() && b1 == 0xFE.toByte()) {
            return String(bytes, 4, length - 2, Charsets.UTF_16LE)
        }
    }
    return String(bytes, 2, length, Charsets.UTF_8)
}

private fun parseChpl(buf: ByteBuffer, start: Int, end: Int): List<RawChapter> {
    if (end - start < 5) return emptyList()
    val version = buf.get(start).toInt() and 0xFF
    var cur = start + 4
    val count: Int
    if (version == 0) {
        if (cur >= end) return emptyList()
        count = buf.get(cur++).toInt() and 0xFF
    } else {
        if (cur + 5 > end) return emptyList()
        val reserved0 = buf.get(cur).toInt() and 0xFF
        val count32 = buf.getInt(cur + 1).toLong() and 0xFFFF_FFFFL
        count = if (reserved0 == 0 && count32 in 256..10_000 && cur + 5 + count32 * 9 <= end) {
            count32.toInt()
        } else {
            buf.get(cur + 4).toInt() and 0xFF
        }
        cur += 5
    }
    val out = ArrayList<RawChapter>(count)
    while (out.size < count) {
        if (cur + 9 > end) break
        val start100Ns = buf.getLong(cur)
        val strLen = buf.get(cur + 8).toInt() and 0xFF
        cur += 9
        if (cur + strLen > end) break
        val bytes = ByteArray(strLen)
        for (k in 0 until strLen) bytes[k] = buf.get(cur + k)
        cur += strLen
        val title = String(bytes, Charsets.UTF_8).trim()
        out += RawChapter((start100Ns / 10_000L).coerceAtLeast(0L), title)
    }
    return out
}

private inline fun walkBoxes(
    buf: ByteBuffer,
    start: Int,
    end: Int,
    onBox: (type: String, pStart: Int, pEnd: Int) -> Unit
) {
    var pos = start
    while (pos + 8 <= end) {
        val size32 = buf.getInt(pos).toLong() and 0xFFFF_FFFFL
        val type = fourCc(buf.get(pos + 4), buf.get(pos + 5), buf.get(pos + 6), buf.get(pos + 7))
        var hdr = 8L
        var size = size32
        if (size32 == 1L) {
            if (pos + 16 > end) break
            size = buf.getLong(pos + 8)
            hdr = 16L
        } else if (size32 == 0L) {
            size = (end - pos).toLong()
        }
        if (size < hdr) break
        val pStart = (pos + hdr).toInt()
        val pEnd = (pos + size).coerceAtMost(end.toLong()).toInt()
        if (pStart > pEnd) break
        onBox(type, pStart, pEnd)
        pos = pEnd
    }
}

private fun fourCc(b0: Byte, b1: Byte, b2: Byte, b3: Byte): String =
    String(byteArrayOf(b0, b1, b2, b3), Charsets.US_ASCII)

private fun readFully(ch: SeekableByteChannel, buf: ByteBuffer): Boolean {
    while (buf.hasRemaining()) {
        if (ch.read(buf) <= 0) return false
    }
    return true
}
