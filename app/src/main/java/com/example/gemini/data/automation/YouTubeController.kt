package com.example.gemini.data.automation

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.util.Log
import android.view.KeyEvent
import com.example.gemini.data.live.ChatContextBridge
import com.example.gemini.data.live.VoiceDiagnostics
import com.example.gemini.ui.browser.BrowserSessionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * YouTube controller for Aura:
 * - Resolves named OR vague ("your choice") song requests directly to a real videoId (0 quota)
 * - Plays inside native YouTube or Aura's In-Built Browser
 * - Handles media keys and smart UI player actions (Skip Ad, Like, Subscribe, Fullscreen)
 */
object YouTubeController {

    private const val TAG = "YouTubeController"

    data class PlayResult(
        val success: Boolean,
        val title: String?,
        val message: String?,
        /** True only when actual playback state was confirmed on-device, not just an app/deep-link launch. */
        val playbackVerified: Boolean = false
    )

    fun isExternalMusicActive(context: Context): Boolean {
        return runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.isMusicActive == true
        }.getOrDefault(false)
    }

    /**
     * Best-effort on-device playback verification after launching YouTube or the in-built browser.
     * Avoids false positives when unrelated music was already playing before launch.
     */
    fun isPlaybackVerifiedAfterLaunch(
        context: Context,
        wasExternalMusicActiveBefore: Boolean,
        preferInBuiltBrowser: Boolean
    ): Boolean {
        val inBuiltPlaying = runCatching {
            com.example.gemini.data.media.YouTubeMediaSessionManager.playbackState.value?.isPlaying == true
        }.getOrDefault(false)
        if (preferInBuiltBrowser) return inBuiltPlaying
        return inBuiltPlaying || (!wasExternalMusicActiveBefore && isExternalMusicActive(context))
    }

    private val CURATED_HIT_SONGS = listOf(
        "Kesariya Arijit Singh official video song",
        "Apna Bana Le Arijit Singh official song",
        "Chaleya Jawan Arijit Singh official video",
        "Heeriye Jasleen Royal Arijit Singh official",
        "Husn Anuv Jain official audio",
        "Tauba Tauba Karan Aujla official video",
        "Pehle Bhi Main Animal Vishal Mishra",
        "Tere Vaaste Zara Hatke Zara Bachke",
        "Ve Kamleya Rocky Aur Rani Arijit Singh",
        "Satranga Animal Arijit Singh official",
        "Sajni Laapataa Ladies Arijit Singh",
        "Softly Karan Aujla official music video"
    )

    private var lastPickedIndex = -1

    fun cleanQuery(rawQuery: String): String = YouTubeSearchHelper.cleanQuery(rawQuery)

    private fun isVagueSurpriseQuery(rawQuery: String, cleanQ: String): Boolean {
        val rawLower = rawQuery.lowercase(Locale.ROOT)
        val cleanLower = cleanQ.lowercase(Locale.ROOT)
        val vagueMarkers = listOf(
            "apni marzi", "apne marzi", "apne man", "apni pasand", "man pasand",
            "marzi se", "maje se", "man se", "tumhari marzi", "teri marzi",
            "koi bhi", "koi accha", "koi achha", "koi badhiya", "koi badiya",
            "your choice", "surprise me", "random song", "any good song",
            "any song", "anything good", "best song", "good song"
        )
        if (vagueMarkers.any { rawLower.contains(it) || cleanLower.contains(it) }) {
            // Strip generic filler and check whether any concrete artist/song token remains
            val residual = cleanLower
                .replace(Regex("""\b(koi|bhi|apni|apne|marzi|maje|man|pasand|se|tumhari|teri|accha|achha|acha|badhiya|badiya|best|good|nice|random|any|anything|surprise|me|your|choice|song|songs|gaana|gana|gane|music|track|ek|aur)\b"""), " ")
                .replace(Regex("""\s+"""), " ")
                .trim()
            return residual.length < 3
        }
        return cleanLower in setOf("song", "songs", "gaana", "gana", "gane", "music", "track", "audio", "koi gaana", "koi gana")
    }

    private fun pickCuratedSongQuery(): String {
        val candidates = CURATED_HIT_SONGS.indices.filter { it != lastPickedIndex }
        val nextIdx = candidates.randomOrNull() ?: 0
        lastPickedIndex = nextIdx
        return CURATED_HIT_SONGS[nextIdx]
    }

    private val IN_BUILT_BROWSER_HINT_REGEX = Regex(
        """(?iu)(?:\b(?:in[-\s]?built|inbuild|inbuilt|browser|background)\b|ब्राउज़र|ब्राउजर|इनबिल्ट|इनबिल्ड|इन-बिल्ट|इनबिल्ट)"""
    )

    private val NATIVE_YOUTUBE_APP_REGEX = Regex(
        """(?iu)(?:\b(?:youtube\s+app|external\s+youtube|native\s+youtube|real\s+youtube\s+app|physical\s+youtube(?:\s+app)?|external\s+app|native\s+app)\b|यूट्यूब\s+ऐप|यूट्यूब\s+app)"""
    )

    /** Returns true ONLY when the user explicitly requests the native/external/physical YouTube app. */
    fun wantsNativeYouTubeApp(utterance: String): Boolean {
        if (utterance.isBlank()) return false
        return NATIVE_YOUTUBE_APP_REGEX.containsMatchIn(utterance)
    }

    fun searchAndPlay(
        context: Context,
        query: String,
        explicitApiKey: String? = null,
        forceInBuiltBrowser: Boolean = true
    ): PlayResult {
        val hasInBuiltHint = IN_BUILT_BROWSER_HINT_REGEX.containsMatchIn(query)
        val isBackground = forceInBuiltBrowser || hasInBuiltHint

        val cleanedInput = query
            .replace(Regex("""(?iu)\b(in\s+)?(the\s+)?(in[-\s]?built|inbuild|inbuilt)\s*(browser)?\s*(mein|me|par|pe)?\b"""), " ")
            .replace(Regex("""(?iu)\b(background\s*(browser)?|browser\s+(mein|me|par|pe)|browser)\b"""), " ")
            .replace(Regex("""(?:अपने\s+)?(?:इनबिल्ट|इनबिल्ड|इन-बिल्ट)?\s*(?:ब्राउज़र|ब्राउजर)(?:\s+में|\s+मे|\s+पर)?|(?:अपने\s+)?(?:इनबिल्ट|इनबिल्ड|इन-बिल्ट)"""), " ")
            .trim()
        val rawCleanQ = cleanQuery(cleanedInput)

        val isJustOpenYouTube = !isVagueSurpriseQuery(cleanedInput, rawCleanQ) && (
            rawCleanQ.isBlank() ||
            rawCleanQ.equals("youtube", ignoreCase = true) ||
            rawCleanQ.equals("yt", ignoreCase = true) ||
            rawCleanQ.equals("youtube app", ignoreCase = true)
        )
        if (isJustOpenYouTube && !isBackground) {
            Log.i(TAG, "Route decision: native YouTube app (explicit open, forceInBuiltBrowser=$forceInBuiltBrowser)")
            VoiceDiagnostics.logActionEvent("route", "youtube_search_and_play", "target=native_app reason=explicit_open query='$query'")
            val launchIntent = context.packageManager.getLaunchIntentForPackage("com.google.android.youtube")?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            }
            if (launchIntent != null && ActivityLauncherHelper.startActivitySafely(context, launchIntent)) {
                return PlayResult(true, null, "Opened native YouTube app.")
            }
            BrowserSessionManager.instance.openUrl("https://m.youtube.com", newTab = false)
            ChatContextBridge.requestViewMode("BROWSER")
            return PlayResult(true, null, "YouTube app not installed; opened YouTube in Aura In-Built Browser.")
        }

        val effectiveQuery = if (isVagueSurpriseQuery(cleanedInput, rawCleanQ)) {
            pickCuratedSongQuery().also {
                Log.i(TAG, "Vague song request \"$query\" -> resolved to curated track \"$it\"")
            }
        } else {
            rawCleanQ.ifBlank { cleanedInput.ifBlank { pickCuratedSongQuery() } }
        }

        val apiKey = explicitApiKey.orEmpty()
        Log.i(TAG, "searchAndPlay query=\"$query\" -> effectiveQuery=\"$effectiveQuery\" (inBrowser=$isBackground forceInBuilt=$forceInBuiltBrowser)")
        VoiceDiagnostics.logActionEvent(
            "route",
            "youtube_search_and_play",
            "target=${if (isBackground) "in_built_browser" else "native_app"} forceInBuilt=$forceInBuiltBrowser effectiveQuery='$effectiveQuery'"
        )

        // Zero-quota direct HTML lookup + optional Data API resolution
        val resolved = YouTubeApiClient.searchTopVideo(apiKey, effectiveQuery)
        val videoId = resolved?.videoId?.takeIf { it.isNotBlank() }
        val resolvedTitle = resolved?.title?.takeIf { it.isNotBlank() } ?: effectiveQuery

        if (isBackground) {
            return playInBackgroundBrowser(context, effectiveQuery, resolved)
        }

        if (!videoId.isNullOrBlank()) {
            AutomationAccessibilityService.instance?.armYouTubeAdSkipWatcher(90_000L)
            val played = playVideoId(context, videoId)
            if (played) {
                return PlayResult(true, resolvedTitle, "Opened YouTube video \"$resolvedTitle\" (auto ad-skip armed; playback start not yet verified).")
            }
        }

        // Fallback: launch YouTube search results with modern Litho auto-play + ad-skip watcher
        return try {
            AutomationAccessibilityService.instance?.armYouTubePlay()
            AutomationAccessibilityService.instance?.armYouTubeAdSkipWatcher(90_000L)

            val encoded = Uri.encode(effectiveQuery)
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=$encoded&gl=IN&hl=en")).apply {
                setPackage("com.google.android.youtube")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val started = ActivityLauncherHelper.startActivitySafely(context, intent)
            if (started) {
                PlayResult(true, resolvedTitle, "Opening YouTube search for \"$resolvedTitle\" (playback start not yet verified).")
            } else {
                playInBackgroundBrowser(context, effectiveQuery, resolved)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Playback fallback failed", e)
            PlayResult(false, null, "Couldn't open YouTube: ${e.message}")
        }
    }

    fun playInBackgroundBrowser(
        context: Context,
        query: String,
        preResolved: YouTubeApiClient.VideoResult? = null
    ): PlayResult {
        val cleanQ = cleanQuery(query).ifBlank { pickCuratedSongQuery() }
        val resolved = preResolved ?: YouTubeApiClient.searchTopVideo("", cleanQ)
        val url = if (!resolved?.videoId.isNullOrBlank()) {
            "https://m.youtube.com/watch?v=${resolved!!.videoId}"
        } else {
            "https://m.youtube.com/results?search_query=${Uri.encode(cleanQ)}"
        }
        val title = resolved?.title?.takeIf { it.isNotBlank() } ?: cleanQ
        Log.i(TAG, "playInBackgroundBrowser route=in_built_browser title=\"$title\" url=$url")
        return try {
            BrowserSessionManager.instance.openUrl(url, newTab = false)
            ChatContextBridge.requestViewMode("BROWSER")
            PlayResult(true, title, "Opened \"$title\" in Aura In-Built Browser ($url; playback start not yet verified).")
        } catch (e: Exception) {
            Log.e(TAG, "In-built browser playback failed", e)
            PlayResult(false, title, "Could not play in Aura In-Built Browser: ${e.message}")
        }
    }

    /**
     * Deterministic single-attempt In-Built Browser playback:
     * 1) Opens & foregrounds the watch URL in Aura In-Built Browser (never falls back to native YouTube).
     * 2) Waits for the video page to load and checks playback via MediaSession / JS video state.
     * 3) If not playing yet, attempts WebView autoplay (unmute + click play + video.play()).
     * 4) Retries once inside the in-built browser only if still not playing.
     */
    suspend fun playInBackgroundBrowserAndVerify(
        context: Context,
        query: String,
        preResolved: YouTubeApiClient.VideoResult? = null
    ): PlayResult {
        val cleanQ = cleanQuery(query).ifBlank { pickCuratedSongQuery() }
        val resolved = preResolved ?: YouTubeApiClient.searchTopVideo("", cleanQ)
        val url = if (!resolved?.videoId.isNullOrBlank()) {
            "https://m.youtube.com/watch?v=${resolved!!.videoId}"
        } else {
            "https://m.youtube.com/results?search_query=${Uri.encode(cleanQ)}"
        }
        val title = resolved?.title?.takeIf { it.isNotBlank() } ?: cleanQ
        VoiceDiagnostics.logActionEvent("route", "play_in_built_browser", "title='$title' url='$url'")

        val tab = try {
            withContext(Dispatchers.Main) {
                val opened = BrowserSessionManager.instance.openUrl(url, newTab = false)
                ChatContextBridge.requestViewMode("BROWSER")
                opened
            }
        } catch (e: Exception) {
            Log.e(TAG, "In-built browser open failed", e)
            return PlayResult(false, title, "Could not open Aura In-Built Browser: ${e.message}", playbackVerified = false)
        }

        val checkPlayingJs = """
            (function(){
              var v = document.querySelector('video');
              if (!v) return 'NO_VIDEO';
              if (!v.paused && !v.ended && v.readyState >= 2) return 'PLAYING';
              return 'PAUSED';
            })()
        """.trimIndent()

        val autoPlayJs = """
            (function(){
              try {
                var v = document.querySelector('video');
                if (v) {
                  v.muted = false;
                  if (v.paused) {
                    var p = v.play();
                    if (p && p.catch) p.catch(function(){});
                  }
                }
                var btns = document.querySelectorAll('.ytp-large-play-button, .ytp-play-button, .icon-button.player-middle-play-button, button[aria-label*="Play" i]');
                for (var i = 0; i < btns.length; i++) {
                  var b = btns[i];
                  if (b && b.offsetParent !== null && (!v || v.paused)) {
                    b.click();
                    break;
                  }
                }
                if (location.pathname.indexOf('/results') === 0) {
                  var first = document.querySelector('ytm-video-with-context-renderer a[href*="/watch?v="], ytd-video-renderer a#thumbnail[href*="/watch?v="], a[href*="/watch?v="]');
                  if (first) { first.click(); return 'CLICKED_RESULT'; }
                }
                return v ? (v.paused ? 'TRIGGERED_PLAY' : 'ALREADY_PLAYING') : 'NO_VIDEO';
              } catch(e) { return 'ERR:' + e.message; }
            })()
        """.trimIndent()

        suspend fun checkPlayingNow(): Boolean {
            val msPlaying = runCatching {
                com.example.gemini.data.media.YouTubeMediaSessionManager.playbackState.value?.isPlaying == true
            }.getOrDefault(false)
            if (msPlaying) return true
            val state = BrowserSessionManager.instance.evaluateJs(tab.id, checkPlayingJs).getOrNull().orEmpty()
            return state == "PLAYING"
        }

        // Wait up to ~4.5s for the page & video element to appear.
        var verified = false
        for (attempt in 0 until 9) {
            delay(500L)
            if (checkPlayingNow()) {
                verified = true
                break
            }
            val ready = BrowserSessionManager.instance.evaluateJs(tab.id, "document.readyState").getOrNull().orEmpty()
            if (!tab.isLoading && (ready == "complete" || ready == "interactive" || attempt >= 3)) {
                BrowserSessionManager.instance.evaluateJs(tab.id, autoPlayJs)
                delay(650L)
                if (checkPlayingNow()) {
                    verified = true
                    break
                }
            }
        }

        // Retry ONCE inside the in-built browser only — never fall back to the native YouTube app.
        if (!verified) {
            Log.i(TAG, "In-built browser playback not started on first pass; retrying once inside browser ($url)")
            VoiceDiagnostics.logActionEvent("retry", "play_in_built_browser", "url='$url'")
            withContext(Dispatchers.Main) {
                BrowserSessionManager.instance.openUrl(url, tabId = tab.id, newTab = false)
                ChatContextBridge.requestViewMode("BROWSER")
            }
            delay(1_200L)
            BrowserSessionManager.instance.evaluateJs(tab.id, autoPlayJs)
            delay(750L)
            verified = checkPlayingNow()
        }

        val statusSuffix = if (verified) "playback verified active" else "playback start not yet verified"
        VoiceDiagnostics.logActionEvent("result", "play_in_built_browser", "title='$title' verified=$verified")
        return PlayResult(
            success = true,
            title = title,
            message = "Opened \"$title\" in Aura In-Built Browser ($statusSuffix).",
            playbackVerified = verified
        )
    }

    fun searchYouTube(context: Context, query: String): PlayResult {
        val cleanQ = cleanQuery(query)
        if (cleanQ.isBlank() || cleanQ.equals("youtube", ignoreCase = true)) {
            val launchIntent = context.packageManager.getLaunchIntentForPackage("com.google.android.youtube")?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            }
            if (launchIntent != null && ActivityLauncherHelper.startActivitySafely(context, launchIntent)) {
                return PlayResult(true, null, "Opened native YouTube app.")
            }
        }
        return try {
            val encoded = Uri.encode(cleanQ)
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=$encoded&gl=IN&hl=en")).apply {
                setPackage("com.google.android.youtube")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val ok = ActivityLauncherHelper.startActivitySafely(context, intent)
            if (ok) {
                PlayResult(true, null, "Showing YouTube search results for \"$cleanQ\".")
            } else {
                val browserUrl = if (cleanQ.isBlank()) "https://m.youtube.com" else "https://m.youtube.com/results?search_query=$encoded"
                BrowserSessionManager.instance.openUrl(browserUrl, newTab = false)
                ChatContextBridge.requestViewMode("BROWSER")
                PlayResult(true, null, "YouTube app not installed; showing results for \"$cleanQ\" in Aura In-Built Browser.")
            }
        } catch (e: Exception) {
            Log.e(TAG, "YouTube search intent failed", e)
            PlayResult(false, null, "Couldn't open YouTube.")
        }
    }

    fun playVideoId(context: Context, videoId: String): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=$videoId")).apply {
                setPackage("com.google.android.youtube")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            if (ActivityLauncherHelper.startActivitySafely(context, intent)) {
                true
            } else {
                val appIntent = Intent(Intent.ACTION_VIEW, Uri.parse("vnd.youtube:$videoId")).apply {
                    setPackage("com.google.android.youtube")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                if (ActivityLauncherHelper.startActivitySafely(context, appIntent)) {
                    true
                } else {
                    val webIntent = Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("https://www.youtube.com/watch?v=$videoId")
                    ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                    ActivityLauncherHelper.startActivitySafely(context, webIntent)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Deep link play failed", e)
            false
        }
    }

    private fun findExternalMediaController(context: Context): MediaController? {
        return runCatching {
            val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager ?: return null
            val component = ComponentName(context, AuraNotificationListenerService::class.java)
            val controllers = msm.getActiveSessions(component)
                .filter { it.packageName != context.packageName && !it.packageName.contains("gemini") && !it.packageName.contains("aura.ai") }
            controllers.firstOrNull {
                it.packageName.contains("youtube", ignoreCase = true) ||
                    it.playbackState?.state == PlaybackState.STATE_PLAYING
            } ?: controllers.firstOrNull()
        }.getOrNull()
    }

    fun sendMediaKey(context: Context, action: String, seekSeconds: Int = 10): Boolean {
        val norm = action.lowercase(Locale.ROOT).trim()
        val controller = findExternalMediaController(context)
        if (controller != null) {
            val tc = controller.transportControls
            val handled = when (norm) {
                "play", "resume" -> { tc.play(); true }
                "pause" -> { tc.pause(); true }
                "play_pause", "toggle" -> {
                    val isPlaying = controller.playbackState?.state == PlaybackState.STATE_PLAYING
                    if (isPlaying) tc.pause() else tc.play()
                    true
                }
                "next", "skip" -> { tc.skipToNext(); true }
                "prev", "previous" -> { tc.skipToPrevious(); true }
                "stop" -> { tc.stop(); true }
                "forward", "seek_forward" -> {
                    val curPos = controller.playbackState?.position ?: -1L
                    if (curPos >= 0L) {
                        tc.seekTo(curPos + (seekSeconds.coerceIn(1, 300) * 1000L))
                        true
                    } else false
                }
                "rewind", "seek_back", "backward" -> {
                    val curPos = controller.playbackState?.position ?: -1L
                    if (curPos >= 0L) {
                        tc.seekTo((curPos - seekSeconds.coerceIn(1, 300) * 1000L).coerceAtLeast(0L))
                        true
                    } else false
                }
                else -> false
            }
            if (handled) {
                Log.i(TAG, "MediaSession transportControls '$norm' sent to ${controller.packageName}")
                return true
            }
        }

        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        val keyCode = when (norm) {
            "play", "resume" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "play_pause", "toggle" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next", "skip" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "prev", "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            "forward", "seek_forward" -> KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
            "rewind", "seek_back", "backward" -> KeyEvent.KEYCODE_MEDIA_REWIND
            else -> return false
        }
        return try {
            audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            true
        } catch (e: Exception) {
            Log.e(TAG, "Media key dispatch failed", e)
            false
        }
    }

    /**
     * Executes smart YouTube & short-video player actions (`skip_ad`, `like`, `subscribe`,
     * `fullscreen`, `play_first`, `forward`, `rewind`, `play`, `pause`, `next`, `previous`)
     * in either Aura's In-Built Browser or native apps (YouTube, YouTube Shorts, Instagram Reels).
     */
    suspend fun performPlayerAction(context: Context, action: String, seekSeconds: Int = 10): PlayResult {
        val normalized = action.trim().lowercase(Locale.ROOT)
        // In-process background media session works even when screen is off/locked (no ADB/Shizuku/Accessibility needed)
        val activeSession = com.example.gemini.data.media.YouTubeMediaSessionManager.playbackState.value
        if (activeSession != null && normalized in setOf("play", "resume", "pause", "stop", "toggle", "play_pause", "next", "skip", "prev", "previous", "forward", "seek_forward", "rewind", "seek_back", "backward")) {
            val ms = com.example.gemini.data.media.YouTubeMediaSessionManager
            val msg = when (normalized) {
                "next", "skip" -> { ms.next(); "Skipped to next track." }
                "prev", "previous" -> { ms.previous(); "Went to previous track." }
                "play", "resume" -> { ms.play(); "Resumed playback." }
                "pause" -> { ms.pause(); "Paused playback." }
                "stop" -> { ms.release(); "Stopped playback." }
                "toggle", "play_pause" -> {
                    if (activeSession.isPlaying) { ms.pause(); "Paused playback." } else { ms.play(); "Resumed playback." }
                }
                "forward", "seek_forward" -> {
                    ms.seekTo((activeSession.positionMs + seekSeconds * 1000L).coerceAtMost(activeSession.durationMs.coerceAtLeast(0L)))
                    "Seeked forward ${seekSeconds}s."
                }
                else -> {
                    ms.seekTo((activeSession.positionMs - seekSeconds * 1000L).coerceAtLeast(0L))
                    "Seeked back ${seekSeconds}s."
                }
            }
            return PlayResult(true, null, msg)
        }
        if (ChatContextBridge.isInBuiltBrowserActive()) {
            val activeUrl = BrowserSessionManager.instance.getActiveTab()?.let { it.webView?.url ?: it.url }.orEmpty().lowercase(Locale.ROOT)
            if (activeUrl.contains("youtube") || activeUrl.contains("youtu.be")) {
                val res = BrowserSessionManager.instance.controlWebVideo(normalized, seekSeconds.toDouble())
                return PlayResult(!res.startsWith("Failed", ignoreCase = true) && !res.startsWith("No ", ignoreCase = true), null, res)
            }
        }
        // Standard MediaSession / AudioManager media key dispatch also works with screen off/locked without ADB/Shizuku
        if (normalized in setOf("play", "resume", "pause", "stop", "toggle", "play_pause", "next", "skip", "prev", "previous", "forward", "seek_forward", "rewind", "seek_back", "backward")) {
            if (sendMediaKey(context, normalized, seekSeconds)) {
                return PlayResult(true, null, "Sent '$normalized' to active media player.")
            }
        }

        val svc = AutomationAccessibilityService.instance
        return when (normalized) {
            "skip_ad", "skip", "skip_ads", "ad_skip" -> {
                if (svc == null) return PlayResult(false, null, "Accessibility Service is not running; cannot click YouTube Skip Ad.")
                var skipped = svc.skipYouTubeAd()
                if (!skipped) {
                    kotlinx.coroutines.delay(700L)
                    skipped = svc.skipYouTubeAd()
                }
                if (skipped) {
                    PlayResult(true, null, "Clicked YouTube Skip Ad button.")
                } else {
                    svc.armYouTubeAdSkipWatcher(45_000L)
                    PlayResult(true, null, "Ad countdown in progress — auto ad-skip watcher is armed and will click Skip Ad automatically as soon as it becomes clickable.")
                }
            }
            "like" -> {
                if (svc == null) return PlayResult(false, null, "Accessibility Service is not running.")
                val (ok, msg) = svc.likeCurrentVideoOrReel()
                PlayResult(ok, null, msg)
            }
            "subscribe" -> {
                if (svc == null) return PlayResult(false, null, "Accessibility Service is not running.")
                val ok = svc.subscribeYouTubeChannel()
                PlayResult(ok, null, if (ok) "Clicked Subscribe on YouTube." else "Could not find Subscribe button on screen.")
            }
            "fullscreen" -> {
                if (svc == null) return PlayResult(false, null, "Accessibility Service is not running.")
                val ok = svc.toggleYouTubeFullscreen()
                PlayResult(ok, null, if (ok) "Toggled YouTube fullscreen." else "Could not find Fullscreen button on screen.")
            }
            "play_first", "play_visible" -> {
                if (svc == null) return PlayResult(false, null, "Accessibility Service is not running.")
                var ok = svc.clickFirstYouTubeVideoNow()
                if (!ok) {
                    svc.performSmartScrollAndAwait("down", "small")
                    kotlinx.coroutines.delay(450L)
                    ok = svc.clickFirstYouTubeVideoNow()
                }
                PlayResult(ok, null, if (ok) "Tapped first visible YouTube video." else "No visible YouTube video card found to play.")
            }
            "forward", "seek_forward" -> {
                if (svc != null && svc.isExternalAppForeground()) {
                    val fg = svc.foregroundPackage.orEmpty().lowercase(Locale.ROOT)
                    if (fg.contains("youtube")) {
                        val (ok, msg) = svc.seekYouTubeVideo(forward = true, seconds = seekSeconds)
                        if (ok) return PlayResult(true, null, msg)
                    }
                }
                val ok = sendMediaKey(context, "forward", seekSeconds)
                PlayResult(ok, null, if (ok) "Skipped forward ${seekSeconds}s." else "Could not seek video forward.")
            }
            "rewind", "seek_back", "backward" -> {
                if (svc != null && svc.isExternalAppForeground()) {
                    val fg = svc.foregroundPackage.orEmpty().lowercase(Locale.ROOT)
                    if (fg.contains("youtube")) {
                        val (ok, msg) = svc.seekYouTubeVideo(forward = false, seconds = seekSeconds)
                        if (ok) return PlayResult(true, null, msg)
                    }
                }
                val ok = sendMediaKey(context, "rewind", seekSeconds)
                PlayResult(ok, null, if (ok) "Rewound ${seekSeconds}s." else "Could not rewind video.")
            }
            "pause", "play", "toggle", "play_pause", "resume" -> {
                if (svc != null && svc.isCurrentlyShortVideoFeed()) {
                    val tapped = svc.toggleShortVideoPlayPause()
                    return PlayResult(tapped, null, if (tapped) "Toggled playback on short video." else "Failed to toggle playback.")
                }
                val ok = sendMediaKey(context, normalized, seekSeconds) || (svc?.toggleShortVideoPlayPause() == true)
                PlayResult(ok, null, if (ok) "Dispatched '$normalized' playback control." else "Failed to '$normalized' playback.")
            }
            "next", "previous", "prev" -> {
                if (svc != null && svc.isCurrentlyShortVideoFeed()) {
                    val upward = normalized == "next"
                    val swiped = svc.performReelSwipeAndAwait(upward = upward)
                    return PlayResult(
                        swiped,
                        null,
                        if (swiped) "Swiped to ${if (upward) "next" else "previous"} short video." else "Could not swipe short video."
                    )
                }
                val ok = sendMediaKey(context, normalized, seekSeconds)
                PlayResult(ok, null, if (ok) "Dispatched media action '$normalized'." else "Unsupported or failed media action '$normalized'.")
            }
            else -> {
                val ok = sendMediaKey(context, normalized, seekSeconds)
                PlayResult(ok, null, if (ok) "Dispatched media action '$normalized'." else "Unsupported or failed media action '$normalized'.")
            }
        }
    }
}
