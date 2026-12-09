package com.example.audiobook

import android.content.SharedPreferences
import android.media.audiofx.Equalizer
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@androidx.annotation.OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private lateinit var exo: ExoPlayer
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var playedId: String? = null
    private var equalizer: Equalizer? = null
    private lateinit var prefs: SharedPreferences

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null) return@OnSharedPreferenceChangeListener
        when {
            key == "skip_silence" -> exo.skipSilenceEnabled = prefs.getBoolean("skip_silence", false)
            key == "pitch" || key == "speed" -> applyPlaybackParams()
            key.startsWith("eq_") -> applyEqualizer()
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences("ab", 0)
        exo = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder().setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                    .setUsage(C.USAGE_MEDIA).build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        exo.skipSilenceEnabled = prefs.getBoolean("skip_silence", false)
        applyPlaybackParams()
        prefs.registerOnSharedPreferenceChangeListener(prefListener)

        session = MediaSession.Builder(this, exo).build()
        exo.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) playedId = prefs.getString("cur_id", null)
                else syncProgress()
            }

            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                initEqualizer(audioSessionId)
            }
        })
        // Auto-track: save position + push to the tracker every 30 s while playing,
        // even when the app UI is closed.
        scope.launch { while (true) { delay(30_000); if (exo.isPlaying) syncProgress() } }
    }

    private fun applyPlaybackParams() {
        val spd = prefs.getFloat("speed", 1f).coerceIn(0.5f, 3f)
        val pitch = prefs.getFloat("pitch", 1f).coerceIn(0.5f, 2f)
        exo.playbackParameters = PlaybackParameters(spd, pitch)
    }

    private fun initEqualizer(sessionId: Int) {
        if (sessionId == C.AUDIO_SESSION_ID_UNSET || sessionId == 0) return
        try {
            equalizer?.release()
            equalizer = Equalizer(0, sessionId)
            applyEqualizer()
        } catch (_: Exception) {
            equalizer = null
        }
    }

    private fun applyEqualizer() {
        val eq = equalizer ?: return
        try {
            val bands = eq.numberOfBands.toInt()
            val range = eq.bandLevelRange
            val minLv = range[0]
            val maxLv = range[1]
            var anyActive = false
            for (b in 0 until bands.coerceAtMost(5)) {
                val db = prefs.getFloat("eq_band_$b", 0f)
                if (db != 0f) anyActive = true
                val mb = (db * 100f).toInt().coerceIn(minLv.toInt(), maxLv.toInt()).toShort()
                eq.setBandLevel(b.toShort(), mb)
            }
            eq.enabled = anyActive
        } catch (_: Exception) {
        }
    }

    private fun syncProgress() {
        val id = prefs.getString("cur_id", null) ?: return
        if (playedId != id) return // only track books actually played this session
        val offs = prefs.getString("cur_offs", "")!!.split(",").mapNotNull { it.toLongOrNull() }
        if (offs.size < 2) return
        val idx = exo.currentMediaItemIndex.coerceIn(0, offs.size - 2)
        val gp = offs[idx] + exo.currentPosition
        prefs.edit().putString("pos_$id", "${exo.currentMediaItemIndex}:${exo.currentPosition}")
            .putString("last", id).apply()
        val token = prefs.getString("gh_token", "").orEmpty()
        val gist = prefs.getString("gh_gist", "").orEmpty()
        if (token.isBlank() || gist.isBlank()) return
        val pct = (Math.round(gp * 1000.0 / offs.last().coerceAtLeast(1)) / 10.0).coerceIn(0.0, 100.0)
        Tracker.push(
            token,
            gist,
            prefs.getString("cur_title", "")!!,
            prefs.getString("link_$id", null),
            pct,
            prefs.getBoolean("cur_fresh", false)
        )
    }

    override fun onGetSession(info: MediaSession.ControllerInfo) = session

    override fun onDestroy() {
        syncProgress()
        prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
        equalizer?.release()
        equalizer = null
        scope.cancel()
        session?.run { player.release(); release() }
        session = null
        super.onDestroy()
    }
}
