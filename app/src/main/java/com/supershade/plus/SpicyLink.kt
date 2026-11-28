package com.supershade.plus

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * The link to Spicy Lyrics Plus, for its live activity in the shade.
 *
 * Two ways in, so it works with every Spicy Lyrics Plus build:
 *
 *  - **Now-playing provider** (Spicy Lyrics Plus 0.20 and newer, which dropped the broadcasts
 *    below). While the shade is open, or a media pop-up shows, this reads Spicy Lyrics' `nowplaying`
 *    content provider every second or so: the song, where it is, its timed lyrics, the Canvas and
 *    the animated cover. Between answers the clock runs here, so the lyrics move smoothly.
 *  - **Broadcasts** (older builds). This asks with [ACTION_REQUEST]; Spicy Lyrics answers with
 *    [ACTION_LIVE] broadcasts. The pin that floats the lyrics out as Spicy Lyrics' own overlay
 *    only exists on this path ([Live.canOverlay]).
 */
object SpicyLink {
    private val SPICY_PACKAGES = listOf("com.behnoud.spicylyrics", "com.behnoud.spicylyrics.debug")
    private val PROVIDER_AUTHORITIES = listOf("com.behnoud.spicylyrics.nowplaying", "com.behnoud.spicylyrics.debug.nowplaying")
    const val PERMISSION = "com.behnoud.spicylyrics.permission.READ_NOW_PLAYING"
    private const val ACTION_REQUEST = "com.behnoud.spicylyrics.action.SHADE_REQUEST"
    private const val ACTION_STOP = "com.behnoud.spicylyrics.action.SHADE_STOP"
    private const val ACTION_OVERLAY = "com.behnoud.spicylyrics.action.SHADE_OVERLAY"
    private const val ACTION_LIVE = "com.behnoud.spicylyrics.action.LIVE_LYRICS"
    private const val REASK_MS = 45_000L
    private const val WHITE = -1

    /** The provider's rhythm: quick while it wakes up, relaxed once it follows a song. */
    private const val POLL_PLAYING_MS = 1_200L
    private const val POLL_PAUSED_MS = 2_000L
    private const val POLL_WAKING_MS = 700L
    private const val POLL_IDLE_MS = 3_000L
    private const val POLL_MISSING_MS = 10_000L
    private const val POLL_DENIED_MS = 15_000L

    /** How far the local clock may drift from Spicy Lyrics' before a new answer is taken up. */
    private const val DRIFT_MS = 350L

    /** An answer older than this (Spicy Lyrics gone quiet) no longer shows. */
    const val STALE_MS = 20_000L

    class Word(val text: String, val startMs: Long, val endMs: Long, val attached: Boolean, val romanized: String? = null)

    class Line(
        val startMs: Long,
        val endMs: Long,
        val background: Boolean,
        val opposite: Boolean,
        val lineTimed: Boolean,
        val words: List<Word>,
        val translation: String?,
        /** Who sings it, where the lyrics say (duets). */
        val agent: String? = null,
    ) {
        val text: String by lazy { joined(romanized = false) }
        /** The line romanized, where its words came romanized; null where none did. */
        val romanizedText: String? by lazy { if (words.any { it.romanized != null }) joined(romanized = true) else null }

        /** The line's words joined, each as itself or romanized. */
        fun joined(romanized: Boolean): String = buildString {
            for (w in words) {
                if (isNotEmpty() && !w.attached) append(' ')
                append((if (romanized) w.romanized ?: w.text else w.text).trim())
            }
        }
    }

    /** [signature] tells the provider's lyrics apart, so unchanged ones aren't parsed again. */
    class Lyrics(val type: String, val lines: List<Line>, val signature: String = "") {
        val wordSynced get() = type == "Syllable"
        val isStatic get() = type == "Static"
    }

    data class Live(
        val key: String,
        val title: String,
        val artist: String,
        val album: String,
        val durationMs: Long,
        val player: String?,
        val playing: Boolean,
        val positionMs: Long,
        val atElapsed: Long,
        val state: String,
        val lyrics: Lyrics?,
        val canvasUrl: String?,
        val motionUrl: String?,
        val overlayOn: Boolean,
        val ink: Int,
        val inkEnd: Int,
        val glow: Boolean,
        val glowStrength: Float,
        val lyricsOpacity: Float,
        val backdropOpacity: Float,
        val fontScale: Float,
        val receivedAt: Long,
        /** "UnderLine" or "Replace", as on Spicy Lyrics' lyrics screen. */
        val translationMode: String = "UnderLine",
        val romanize: Boolean = false,
        val romanizationMode: String = "Replace",
        /** Whether Spicy Lyrics can be told to float the lyrics out as its overlay (older builds only). */
        val canOverlay: Boolean = true,
    ) {
        /** Where the song is now, run on from the last answer while it plays. */
        fun position(): Long = positionAt(SystemClock.elapsedRealtime())

        /** Where the song is at [elapsed] on the elapsed-realtime clock. */
        fun positionAt(elapsed: Long): Long =
            if (playing) positionMs + (elapsed - atElapsed) else positionMs

        /** Spicy Lyrics is still answering. */
        fun fresh(): Boolean = SystemClock.elapsedRealtime() - SpicyLink.answeredAt < STALE_MS
    }

    /** What the link is doing, for the settings screen. */
    enum class Link { OFF, NOT_INSTALLED, NEEDS_PERMISSION, WAITING, CONNECTED }

    private enum class Transport { NONE, PROVIDER, BROADCAST }

    private sealed class Reply {
        class Json(val text: String, val at: Long) : Reply()
        object Missing : Reply()
        object Denied : Reply()
    }

    /** What the provider said: whether it follows the player yet, and the song if there is one. */
    internal class Snapshot(val following: Boolean, val live: Live?)

    private val _live = MutableStateFlow<Live?>(null)
    val live: StateFlow<Live?> = _live

    /** When Spicy Lyrics last answered, on the elapsed-realtime clock. */
    @Volatile private var answeredAt = 0L
    @Volatile private var transport = Transport.NONE
    @Volatile private var open = false
    @Volatile private var popupShowing = false

    /** When the shade last changed the song (a seek, play/pause): answers from before it are stale. */
    @Volatile private var actedAt = 0L

    private val main = Handler(Looper.getMainLooper())
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nudge = Channel<Unit>(Channel.CONFLATED)
    private val poke = Runnable { nudge.trySend(Unit) }
    private var pollJob: Job? = null
    private var receiver: BroadcastReceiver? = null
    private var app: Context? = null

    /** The song was just moved to [positionMs] from the shade: show it there until Spicy Lyrics answers. */
    fun seeked(positionMs: Long) {
        val current = _live.value ?: return
        _live.value = current.copy(positionMs = positionMs.coerceAtLeast(0L), atElapsed = SystemClock.elapsedRealtime())
        refreshSoon()
    }

    /**
     * The shade just changed the song (play/pause, a skip or a seek): read the provider again in a
     * moment, not at the next beat, and drop any answer that was already on its way.
     */
    fun refreshSoon() {
        actedAt = SystemClock.elapsedRealtime()
        main.removeCallbacks(poke)
        main.postDelayed(poke, 350L)
    }

    /** The shade just played or paused the song: show that at once, and let Spicy Lyrics confirm it. */
    fun playPauseTapped() {
        val current = _live.value ?: return
        val now = SystemClock.elapsedRealtime()
        _live.value = current.copy(playing = !current.playing, positionMs = current.positionAt(now), atElapsed = now)
        refreshSoon()
    }

    fun start(context: Context) {
        val appContext = context.applicationContext
        app = appContext
        if (receiver != null) return
        val created = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == ACTION_LIVE) onLive(intent)
            }
        }
        receiver = created
        ContextCompat.registerReceiver(appContext, created, IntentFilter(ACTION_LIVE), ContextCompat.RECEIVER_EXPORTED)
    }

    fun stop(context: Context) {
        receiver?.let { runCatching { context.applicationContext.unregisterReceiver(it) } }
        receiver = null
        main.removeCallbacks(reask)
        main.removeCallbacks(poke)
        pollJob?.cancel()
        pollJob = null
    }

    /** The shade opened or closed: ask Spicy Lyrics to follow along while it's open. */
    fun shadeOpen(context: Context, isOpen: Boolean) {
        app = context.applicationContext
        open = isOpen
        main.removeCallbacks(reask)
        if (isOpen && PlusSettings.spicyLiveActivity(context)) {
            send(context, Intent(ACTION_REQUEST))
            main.postDelayed(reask, REASK_MS)
        } else if (!isOpen) {
            send(context, Intent(ACTION_STOP))
        }
        syncPolling()
    }

    /**
     * The media pop-up showed or went: ask Spicy Lyrics for this song while it shows, and let it
     * stop after unless the shade is open (it also stops by itself when no one asks).
     */
    fun popup(context: Context, showing: Boolean) {
        app = context.applicationContext
        popupShowing = showing
        if (showing) {
            if (PlusSettings.spicyLiveActivity(context)) send(context, Intent(ACTION_REQUEST))
        } else if (!open) {
            send(context, Intent(ACTION_STOP))
        }
        syncPolling()
    }

    private val reask: Runnable = object : Runnable {
        override fun run() {
            val context = app ?: return
            if (!open) return
            send(context, Intent(ACTION_REQUEST))
            main.postDelayed(this, REASK_MS)
        }
    }

    /** Floats the lyrics out as Spicy Lyrics' overlay, or brings them back into the shade (older builds only). */
    fun setOverlay(context: Context, on: Boolean) {
        val current = _live.value ?: return
        if (!current.canOverlay) return
        _live.value = current.copy(overlayOn = on)
        send(context, Intent(ACTION_OVERLAY).putExtra("on", on))
    }

    private fun send(context: Context, intent: Intent) {
        for (pkg in SPICY_PACKAGES) runCatching { context.sendBroadcast(Intent(intent).setPackage(pkg)) }
    }

    // ------------------------------------------------------------------ status, for the settings

    /** Whether the link is working, and if not, what's missing. */
    fun link(context: Context): Link {
        if (!PlusSettings.spicyLiveActivity(context)) return Link.OFF
        val pm = context.packageManager
        val installed = SPICY_PACKAGES.any { pkg -> runCatching { pm.getPackageInfo(pkg, 0) }.isSuccess }
        if (!installed) return Link.NOT_INSTALLED
        val current = _live.value
        if (current != null && current.fresh()) return Link.CONNECTED
        val granted = context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED
        if (!granted && transport != Transport.BROADCAST) return Link.NEEDS_PERMISSION
        return Link.WAITING
    }

    // ------------------------------------------------------------------ the provider (current builds)

    private fun syncPolling() {
        val context = app ?: return
        val wanted = (open || popupShowing) && PlusSettings.spicyLiveActivity(context)
        if (!wanted) {
            pollJob?.cancel()
            pollJob = null
            return
        }
        if (pollJob?.isActive == true) {
            nudge.trySend(Unit)
            return
        }
        pollJob = io.launch {
            while (isActive) {
                val wait = pollOnce(context)
                withTimeoutOrNull(wait) { nudge.receive() }
            }
        }
    }

    /** One read of the provider; returns how long to wait for the next. */
    private fun pollOnce(context: Context): Long {
        val wait: Long = when (val reply = readProvider(context)) {
            is Reply.Json -> {
                transport = Transport.PROVIDER
                val snapshot = if (reply.at < actedAt) null else parseSnapshot(reply.text, reply.at, _live.value)
                if (snapshot == null) {
                    // Not an answer, or one from before the shade changed the song: ask again soon.
                    POLL_WAKING_MS
                } else {
                    // After a quiet spell the last song reads as stale (it is hidden): even an answer
                    // that agrees with it has to be published, or the card would stay hidden.
                    val wasStale = _live.value?.fresh() != true
                    answeredAt = SystemClock.elapsedRealtime()
                    publish(snapshot.live, force = wasStale)
                    val song = snapshot.live
                    when {
                        !snapshot.following -> POLL_WAKING_MS
                        song == null -> POLL_IDLE_MS
                        song.playing -> POLL_PLAYING_MS
                        else -> POLL_PAUSED_MS
                    }
                }
            }
            Reply.Missing -> POLL_MISSING_MS
            Reply.Denied -> POLL_DENIED_MS
        }
        // Spicy Lyrics gone quiet: let the live activity go rather than hold the last song.
        if (_live.value != null && SystemClock.elapsedRealtime() - answeredAt > STALE_MS) _live.value = null
        return wait
    }

    private fun readProvider(context: Context): Reply {
        var denied = false
        for (authority in PROVIDER_AUTHORITIES) {
            try {
                val before = SystemClock.elapsedRealtime()
                val cursor = context.contentResolver.query(Uri.parse("content://$authority"), null, null, null, null) ?: continue
                val after = SystemClock.elapsedRealtime()
                cursor.use { c ->
                    if (c.moveToFirst()) {
                        val column = c.getColumnIndex("json")
                        if (column >= 0) {
                            val text = c.getString(column)
                            // The answer was worked out about mid-way through the round trip.
                            if (!text.isNullOrEmpty()) return Reply.Json(text, (before + after) / 2)
                        }
                    }
                }
            } catch (_: SecurityException) {
                denied = true
            } catch (_: Exception) {
                // The provider isn't there, or died mid-read: try the next, then wait.
            }
        }
        return if (denied) Reply.Denied else Reply.Missing
    }

    /** Takes the provider's JSON into a [Snapshot]; null when it isn't one. [previous] lets unchanged lyrics be reused. */
    internal fun parseSnapshot(json: String, at: Long, previous: Live?): Snapshot? {
        val root = try { JSONObject(json) } catch (_: Exception) { return null }
        val following = root.optBoolean("following", false)
        val title = root.optString("title", "")
        if (!following || title.isBlank()) return Snapshot(following, null)
        val artist = root.optString("artist", "")
        val album = root.optString("album", "")
        val key = "$title|$artist|$album"

        val lyrics = parseProviderLyrics(root, previous?.takeIf { it.key == key }?.lyrics)
        val settled = root.optBoolean("settled", false)
        val state = when {
            lyrics != null && lyrics.lines.isNotEmpty() -> "ready"
            settled -> "none"
            else -> "loading"
        }
        val live = Live(
            key = key,
            title = title,
            artist = artist,
            album = album,
            durationMs = root.optLong("durationMs", 0L),
            player = null,
            playing = root.optBoolean("playing", false),
            positionMs = root.optLong("positionMs", 0L),
            atElapsed = at,
            state = state,
            lyrics = lyrics,
            canvasUrl = root.optString("canvasUrl", "").takeIf { it.isNotBlank() },
            motionUrl = root.optString("motionCoverUrl", "").takeIf { it.isNotBlank() },
            overlayOn = false,
            ink = WHITE,
            inkEnd = WHITE,
            glow = true,
            glowStrength = 1f,
            lyricsOpacity = 1f,
            backdropOpacity = 0.45f,
            fontScale = 0.78f,
            receivedAt = at,
            canOverlay = false,
        )
        return Snapshot(true, live)
    }

    /** The lyrics in the provider's answer; [last] again when they haven't changed. */
    private fun parseProviderLyrics(root: JSONObject, last: Lyrics?): Lyrics? {
        val lines = root.optJSONArray("lines") ?: return null
        val count = lines.length()
        if (count == 0) return null
        val type = root.optString("lyricsType", "Syllable")
        val first = lines.optJSONObject(0)
        val final = lines.optJSONObject(count - 1)
        val signature = "$type|$count|${first?.optLong("startMs")}|${first?.optString("text")}|${final?.optLong("endMs")}|${final?.optString("text")}"
        if (last != null && last.signature == signature) return last
        return try {
            val parsed = ArrayList<Line>(count)
            for (i in 0 until count) {
                val o = lines.getJSONObject(i)
                val w = o.optJSONArray("words")
                val words = ArrayList<Word>(w?.length() ?: 0)
                if (w != null) {
                    for (j in 0 until w.length()) {
                        val wo = w.getJSONObject(j)
                        words += Word(
                            text = wo.optString("text", ""),
                            startMs = wo.optLong("startMs", 0L),
                            endMs = wo.optLong("endMs", 0L),
                            attached = wo.optBoolean("attached", false),
                        )
                    }
                }
                if (words.isEmpty()) {
                    // A line that came as plain text: one word spanning it.
                    val text = o.optString("text", "")
                    if (text.isNotBlank()) words += Word(text, o.optLong("startMs", 0L), o.optLong("endMs", 0L), false)
                }
                parsed += Line(
                    startMs = o.optLong("startMs", 0L),
                    endMs = o.optLong("endMs", 0L),
                    background = o.optBoolean("background", false),
                    opposite = o.optBoolean("opposite", false),
                    lineTimed = false,
                    words = words,
                    translation = null,
                )
            }
            Lyrics(type, parsed, signature)
        } catch (_: Exception) {
            last
        }
    }

    /** Takes [next] up when it says something new; an answer that only agrees changes nothing (and recomposes nothing). */
    private fun publish(next: Live?, force: Boolean = false) {
        val previous = _live.value
        if (next == null) {
            if (previous != null) _live.value = null
            return
        }
        if (previous == null || force || !sameAs(previous, next)) _live.value = next
    }

    private fun sameAs(a: Live, b: Live): Boolean =
        a.key == b.key &&
            a.playing == b.playing &&
            a.state == b.state &&
            a.lyrics === b.lyrics &&
            a.canvasUrl == b.canvasUrl &&
            a.motionUrl == b.motionUrl &&
            a.durationMs == b.durationMs &&
            kotlin.math.abs(a.positionAt(b.atElapsed) - b.positionMs) <= DRIFT_MS

    // ------------------------------------------------------------------ broadcasts (older builds)

    private fun onLive(intent: Intent) {
        answeredAt = SystemClock.elapsedRealtime()
        transport = Transport.BROADCAST
        if (!intent.getBooleanExtra("has_track", false)) {
            _live.value = null
            return
        }
        val key = intent.getStringExtra("key") ?: return
        val previous = _live.value
        // The lyrics come only when new; otherwise the last ones for this song stay.
        val lyrics = intent.getStringExtra("lyrics")?.let(::parseLyrics)
            ?: previous?.takeIf { it.key == key }?.lyrics
        _live.value = Live(
            key = key,
            title = intent.getStringExtra("title").orEmpty(),
            artist = intent.getStringExtra("artist").orEmpty(),
            album = intent.getStringExtra("album").orEmpty(),
            durationMs = intent.getLongExtra("duration", 0L),
            player = intent.getStringExtra("player"),
            playing = intent.getBooleanExtra("playing", false),
            positionMs = intent.getLongExtra("position", 0L),
            atElapsed = intent.getLongExtra("at", SystemClock.elapsedRealtime()),
            state = intent.getStringExtra("state") ?: "none",
            lyrics = lyrics,
            canvasUrl = intent.getStringExtra("canvas_url"),
            motionUrl = intent.getStringExtra("motion_url"),
            overlayOn = intent.getBooleanExtra("overlay_on", false),
            ink = intent.getIntExtra("ink", WHITE),
            inkEnd = intent.getIntExtra("ink_end", WHITE),
            glow = intent.getBooleanExtra("glow", true),
            glowStrength = intent.getFloatExtra("glow_strength", 1f),
            lyricsOpacity = intent.getFloatExtra("lyrics_opacity", 1f),
            backdropOpacity = intent.getFloatExtra("backdrop_opacity", 0.45f),
            fontScale = intent.getFloatExtra("font_scale", 0.78f),
            receivedAt = SystemClock.elapsedRealtime(),
            translationMode = intent.getStringExtra("translation_mode") ?: "UnderLine",
            romanize = intent.getBooleanExtra("romanize", false),
            romanizationMode = intent.getStringExtra("romanization_mode") ?: "Replace",
            canOverlay = true,
        )
    }

    private fun parseLyrics(json: String): Lyrics? = runCatching {
        val root = JSONObject(json)
        val lines = root.getJSONArray("lines")
        val parsed = ArrayList<Line>(lines.length())
        for (i in 0 until lines.length()) {
            val o = lines.getJSONObject(i)
            val w = o.getJSONArray("w")
            val words = ArrayList<Word>(w.length())
            for (j in 0 until w.length()) {
                val a = w.getJSONArray(j)
                words += Word(a.getString(0), a.getLong(1), a.getLong(2), a.optInt(3) == 1, a.optString(4).takeIf { a.length() > 4 && it.isNotBlank() })
            }
            parsed += Line(
                startMs = o.getLong("s"),
                endMs = o.getLong("e"),
                background = o.optBoolean("bg"),
                opposite = o.optBoolean("op"),
                lineTimed = o.optBoolean("lt"),
                words = words,
                translation = o.optString("tr").takeIf { it.isNotBlank() },
                agent = o.optString("ag").takeIf { it.isNotBlank() },
            )
        }
        Lyrics(root.optString("type", "Syllable"), parsed)
    }.getOrNull()

    /** Whether [live] is the song [title] by [artist] shown by the media card. */
    fun matches(live: Live, title: String, artist: String): Boolean {
        fun norm(s: String) = s.lowercase().replace(Regex("""\s*[(\[].*?[)\]]"""), "").replace(Regex("[^\\p{L}\\p{N}]"), "")
        val t = norm(title)
        val lt = norm(live.title)
        return t.isNotEmpty() && (t == lt || t.startsWith(lt) || lt.startsWith(t))
    }
}
