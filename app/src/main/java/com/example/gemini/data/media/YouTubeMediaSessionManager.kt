package com.example.gemini.data.media

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.FrameLayout
import coil.imageLoader
import coil.request.ImageRequest
import com.example.gemini.MainActivity
import com.example.gemini.ui.browser.BrowserSessionManager
import com.example.gemini.ui.components.MarkdownBlock
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Singleton manager that retains the active YouTube player WebView across Compose list recycling,
 * and maintains the Android MediaSession & System Media Notification with full playback controls.
 */
object YouTubeMediaSessionManager {
    private const val TAG = "YouTubeMediaSession"
    private const val CHANNEL_ID = "antigravity_youtube_playback"
    internal const val NOTIFICATION_ID = 8092

    const val ACTION_YT_PLAY = "com.antigem.action.YT_PLAY"
    const val ACTION_YT_PAUSE = "com.antigem.action.YT_PAUSE"
    const val ACTION_YT_NEXT = "com.antigem.action.YT_NEXT"
    const val ACTION_YT_PREV = "com.antigem.action.YT_PREV"
    const val ACTION_YT_STOP = "com.antigem.action.YT_STOP"
    private const val EXTRA_OPEN_BROWSER_TOKEN = "com.aura.ai.media.open_browser_token"

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var appContext: Context? = null

    private fun runOnMainThread(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try { block() } catch (e: Throwable) { Log.e(TAG, "Error on main thread", e) }
        } else {
            mainHandler.post {
                try { block() } catch (e: Throwable) { Log.e(TAG, "Error on main thread", e) }
            }
        }
    }

    @Volatile
    private var activeWebView: WebView? = null
    @Volatile
    private var activeTabId: String? = null
    @Volatile
    private var activeVideoId: String? = null
    @Volatile
    private var activeTitle: String = "YouTube Video"
    @Volatile
    private var activeArtist: String = "YouTube"
    @Volatile
    private var activeUrl: String? = null
    @Volatile
    private var activeThumbnailUrl: String? = null
    @Volatile
    private var activeDurationMs: Long = 0L
    @Volatile
    private var activePositionMs: Long = 0L
    @Volatile
    private var isPlaying: Boolean = false
    @Volatile
    private var openBrowserToken: String? = null
    private var thumbnailBitmap: Bitmap? = null
    private var thumbnailGeneration: Long = 0L
    private var lastTimeSyncElapsedMs: Long = 0L

    private val _openBrowserRequest = MutableStateFlow(0L)
    val openBrowserRequest: StateFlow<Long> = _openBrowserRequest.asStateFlow()

    private var mediaSession: MediaSession? = null
    private var isReceiverRegistered = false

    private val mediaActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_YT_PLAY -> play()
                ACTION_YT_PAUSE -> pause()
                ACTION_YT_NEXT -> next()
                ACTION_YT_PREV -> previous()
                ACTION_YT_STOP -> release()
                AudioManager.ACTION_AUDIO_BECOMING_NOISY -> if (isPlaying) pause()
            }
        }
    }

    data class ActiveVideoPlayback(
        val videoId: String,
        val title: String,
        val isPlaying: Boolean,
        val positionMs: Long,
        val durationMs: Long,
        val thumbnailUrl: String?,
        val isBrowserMedia: Boolean = false
    )

    private val _playbackState = MutableStateFlow<ActiveVideoPlayback?>(null)
    val playbackState: StateFlow<ActiveVideoPlayback?> = _playbackState.asStateFlow()

    private fun syncPlaybackState() {
        val id = activeVideoId
        if (id == null) {
            _playbackState.value = null
        } else {
            _playbackState.value = ActiveVideoPlayback(
                videoId = id,
                title = activeTitle,
                isPlaying = isPlaying,
                positionMs = activePositionMs,
                durationMs = activeDurationMs,
                thumbnailUrl = activeThumbnailUrl,
                isBrowserMedia = isBrowserMedia
            )
        }
    }

    fun getActiveVideoId(): String? = activeVideoId

    fun isVideoActive(videoId: String): Boolean = !isBrowserMedia && activeVideoId == videoId && activeWebView != null

    fun hasActiveSession(): Boolean = mediaSession != null && activeWebView != null

    fun isCurrentlyPlaying(): Boolean = isPlaying

    fun isTrackedBrowserWebView(webView: WebView): Boolean = isBrowserMedia && activeWebView === webView

    fun handleNotificationIntent(intent: Intent?): Boolean {
        val token = intent?.getStringExtra(EXTRA_OPEN_BROWSER_TOKEN) ?: return false
        intent.removeExtra(EXTRA_OPEN_BROWSER_TOKEN)
        val expected = openBrowserToken ?: return false
        if (!isBrowserMedia || token != expected) return false
        activeTabId?.let { BrowserSessionManager.instance.switchTab(it) }
        _openBrowserRequest.value = SystemClock.uptimeMillis()
        return true
    }

    @Volatile
    private var customViewHandler: ((android.view.View, WebChromeClient.CustomViewCallback) -> Unit)? = null
    @Volatile
    private var hideCustomViewHandler: (() -> Unit)? = null

    fun updateCallbacks(
        onCustomView: ((android.view.View, WebChromeClient.CustomViewCallback) -> Unit)?,
        onHideCustomView: (() -> Unit)?
    ) {
        customViewHandler = onCustomView
        hideCustomViewHandler = onHideCustomView
    }

    class KeepAliveWebView(context: Context) : WebView(context) {
        override fun onWindowVisibilityChanged(visibility: Int) {
            // Prevent Chromium from auto-pausing playback when scrolled offscreen or when app is minimized
            super.onWindowVisibilityChanged(android.view.View.VISIBLE)
        }

        override fun onVisibilityChanged(changedView: android.view.View, visibility: Int) {
            super.onVisibilityChanged(changedView, android.view.View.VISIBLE)
        }

        override fun dispatchWindowVisibilityChanged(visibility: Int) {
            super.dispatchWindowVisibilityChanged(android.view.View.VISIBLE)
        }
    }

    @Volatile
    private var parkHolder: FrameLayout? = null

    private fun getOrCreateParkHolder(activity: Activity): FrameLayout {
        val existing = parkHolder
        if (existing != null && existing.parent != null) {
            return existing
        }
        val decorView = activity.window.decorView as? ViewGroup ?: (activity.findViewById(android.R.id.content) as? ViewGroup)
        val holder = FrameLayout(activity).apply {
            layoutParams = ViewGroup.LayoutParams(1, 1)
            visibility = android.view.View.VISIBLE
            alpha = 0f
        }
        decorView?.addView(holder)
        parkHolder = holder
        return holder
    }

    /**
     * Park the active WebView in a tiny invisible container attached to the Window
     * so that Chromium never considers it detached when scrolled offscreen.
     */
    fun parkActivePlayer(context: Context) {
        val wv = activeWebView ?: return
        val activity = (context as? Activity)
            ?: (wv.context as? Activity)
            ?: ((context as? android.content.ContextWrapper)?.baseContext as? Activity)
        if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
            try {
                (wv.parent as? ViewGroup)?.removeView(wv)
                val holder = getOrCreateParkHolder(activity)
                if (wv.parent != holder) {
                    holder.addView(wv)
                }
            } catch (e: Exception) {
                Log.d(TAG, "Failed to park active player: ${e.message}")
            }
        }
    }

    /**
     * Obtains or creates a cached WebView for seamless playback without getting destroyed by LazyColumn scrolling.
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun getOrCreatePlayer(
        context: Context,
        video: MarkdownBlock.YouTubeVideo,
        onCustomView: ((android.view.View, WebChromeClient.CustomViewCallback) -> Unit)? = null,
        onHideCustomView: (() -> Unit)? = null
    ): WebView {
        customViewHandler = onCustomView
        hideCustomViewHandler = onHideCustomView

        val current = activeWebView
        if (current != null && activeVideoId == video.videoId) {
            (current.parent as? ViewGroup)?.removeView(current)
            return current
        }

        // Clean up any previously playing video
        release()

        customViewHandler = onCustomView
        hideCustomViewHandler = onHideCustomView

        val appContext = context.applicationContext
        activeVideoId = video.videoId
        activeTitle = video.title?.takeIf { it.isNotBlank() } ?: "YouTube Video"
        activeThumbnailUrl = video.customThumbnailUrl?.takeIf { it.isNotBlank() }
            ?: "https://img.youtube.com/vi/${video.videoId}/hqdefault.jpg"

        initMediaSession(appContext)
        loadThumbnailAsync(appContext, activeThumbnailUrl)

        val webView = KeepAliveWebView(appContext).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(android.graphics.Color.BLACK)
            isNestedScrollingEnabled = false
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                loadWithOverviewMode = true
                useWideViewPort = true
                allowFileAccess = true
                allowContentAccess = true
            }

            android.webkit.CookieManager.getInstance().setAcceptCookie(true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            }

            setOnTouchListener { v, event ->
                when (event.action) {
                    android.view.MotionEvent.ACTION_DOWN,
                    android.view.MotionEvent.ACTION_MOVE -> {
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    android.view.MotionEvent.ACTION_UP,
                    android.view.MotionEvent.ACTION_CANCEL -> {
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                    }
                }
                false
            }

            webChromeClient = object : WebChromeClient() {
                override fun onShowCustomView(view: android.view.View, callback: CustomViewCallback) {
                    customViewHandler?.invoke(view, callback)
                }

                override fun onHideCustomView() {
                    hideCustomViewHandler?.invoke()
                }
            }

            addJavascriptInterface(
                YouTubeMediaJsInterface(
                    onStateChange = { state, currentTimeMs, durationMs ->
                        handlePlayerState(appContext, state, currentTimeMs, durationMs)
                    },
                    onTimeUpdate = { currentTimeMs, durationMs ->
                        handleTimeUpdate(appContext, currentTimeMs, durationMs)
                    }
                ),
                "AndroidMedia"
            )

            val embedHtml = buildYouTubeHtml(video.videoId)
            tag = embedHtml
            loadDataWithBaseURL("https://www.youtube-nocookie.com", embedHtml, "text/html", "UTF-8", null)
        }

        activeWebView = webView
        syncPlaybackState()
        return webView
    }

    private fun buildYouTubeHtml(videoId: String): String {
        return """
        <!DOCTYPE html>
        <html>
        <head>
          <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
          <style>
            * { margin: 0; padding: 0; box-sizing: border-box; background: #000; }
            html, body { width: 100%; height: 100%; overflow: hidden; background: #000; }
            #player { width: 100%; height: 100%; border: none; }
          </style>
        </head>
        <body>
          <div id="player"></div>
          <script>
            // Override Page Visibility & Focus APIs to prevent YouTube from auto-pausing on scroll or background
            try {
              Object.defineProperty(document, 'hidden', { get: function() { return false; } });
              Object.defineProperty(document, 'visibilityState', { get: function() { return 'visible'; } });
              Object.defineProperty(document, 'webkitHidden', { get: function() { return false; } });
              Object.defineProperty(document, 'webkitVisibilityState', { get: function() { return 'visible'; } });
            } catch(e) {}

            ['visibilitychange', 'webkitvisibilitychange', 'blur', 'focusout', 'pagehide'].forEach(function(evt) {
              window.addEventListener(evt, function(e) { e.stopImmediatePropagation(); }, true);
              document.addEventListener(evt, function(e) { e.stopImmediatePropagation(); }, true);
            });

            var tag = document.createElement('script');
            tag.src = "https://www.youtube.com/iframe_api";
            var firstScriptTag = document.getElementsByTagName('script')[0];
            firstScriptTag.parentNode.insertBefore(tag, firstScriptTag);

            var player;
            function onYouTubeIframeAPIReady() {
              player = new YT.Player('player', {
                videoId: '$videoId',
                playerVars: {
                  'autoplay': 1,
                  'playsinline': 1,
                  'rel': 0,
                  'modestbranding': 1,
                  'fs': 1,
                  'enablejsapi': 1,
                  'origin': 'https://www.youtube-nocookie.com'
                },
                events: {
                  'onReady': onPlayerReady,
                  'onStateChange': onPlayerStateChange
                }
              });
            }

            var timeInterval;
            function onPlayerReady(event) {
              try {
                var duration = player.getDuration();
                if (window.AndroidMedia) {
                  window.AndroidMedia.onPlayerReady(duration);
                }
              } catch(e) {}
            }

            function onPlayerStateChange(event) {
              try {
                var state = event.data;
                var currentTime = player.getCurrentTime();
                var duration = player.getDuration();
                if (window.AndroidMedia) {
                  window.AndroidMedia.onPlayerStateChange(state, currentTime, duration);
                }
                if (state === 1) {
                  startProgressTracker();
                } else {
                  stopProgressTracker();
                }
              } catch(e) {}
            }

            function startProgressTracker() {
              stopProgressTracker();
              timeInterval = setInterval(function() {
                try {
                  if (player && window.AndroidMedia) {
                    window.AndroidMedia.onTimeUpdate(player.getCurrentTime(), player.getDuration());
                  }
                } catch(e) {}
              }, 1000);
            }

            function stopProgressTracker() {
              if (timeInterval) {
                clearInterval(timeInterval);
                timeInterval = null;
              }
            }
          </script>
        </body>
        </html>
        """.trimIndent()
    }

    private fun initMediaSession(context: Context) {
        appContext = context.applicationContext
        if (mediaSession != null) return

        ensureChannelCreated(context)
        registerReceiver(context)

        mediaSession = MediaSession(context, "AuraAIMediaSession").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { runOnMainThread { play() } }
                override fun onPause() { runOnMainThread { pause() } }
                override fun onSkipToNext() { runOnMainThread { next() } }
                override fun onSkipToPrevious() { runOnMainThread { previous() } }
                override fun onSeekTo(pos: Long) { runOnMainThread { seekTo(pos) } }
                override fun onStop() { runOnMainThread { release() } }
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    val ke = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                    }
                    if (ke?.action == KeyEvent.ACTION_DOWN) {
                        when (ke.keyCode) {
                            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> {
                                if (isPlaying) pause() else play(); return true
                            }
                            KeyEvent.KEYCODE_MEDIA_PLAY -> { play(); return true }
                            KeyEvent.KEYCODE_MEDIA_PAUSE -> { pause(); return true }
                            KeyEvent.KEYCODE_MEDIA_NEXT -> { next(); return true }
                            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { previous(); return true }
                            KeyEvent.KEYCODE_MEDIA_STOP -> { release(); return true }
                        }
                    }
                    return super.onMediaButtonEvent(mediaButtonIntent)
                }
            }, mainHandler)
            isActive = true
        }
    }

    private fun registerReceiver(context: Context) {
        if (!isReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(ACTION_YT_PLAY)
                addAction(ACTION_YT_PAUSE)
                addAction(ACTION_YT_NEXT)
                addAction(ACTION_YT_PREV)
                addAction(ACTION_YT_STOP)
                addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.applicationContext.registerReceiver(mediaActionReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.applicationContext.registerReceiver(mediaActionReceiver, filter)
            }
            isReceiverRegistered = true
        }
    }

    @Volatile
    private var isBrowserMedia: Boolean = false
    @Volatile
    private var trackSwitchGraceUntilMs: Long = 0L

    private fun remainingGraceMs(): Long {
        val rem = trackSwitchGraceUntilMs - SystemClock.elapsedRealtime()
        return if (rem > 0L) rem else 0L
    }

    private fun wakeBrowserWebView(wv: WebView, graceMs: Long = 15_000L) {
        trackSwitchGraceUntilMs = maxOf(trackSwitchGraceUntilMs, SystemClock.elapsedRealtime() + graceMs)
        appContext?.let { MediaPlaybackService.pulseWakeLock(it, graceMs) }
        runCatching {
            wv.onResume()
            wv.resumeTimers()
        }
    }

    fun play() {
        runOnMainThread {
            val wv = activeWebView ?: return@runOnMainThread
            if (isBrowserMedia) {
                wakeBrowserWebView(wv)
                wv.evaluateJavascript(
                    "(function(){if(window.__auraMediaControl){window.__auraMediaControl('play');return;}var v=document.querySelector('#movie_player video,video,audio');if(v){if(v.ended)v.currentTime=0;v.play();}})();",
                    null
                )
            } else {
                appContext?.let { MediaPlaybackService.pulseWakeLock(it) }
                runCatching { wv.onResume(); wv.resumeTimers() }
                wv.evaluateJavascript("if (player && player.playVideo) { player.playVideo(); }", null)
            }
        }
    }

    fun pause() {
        runOnMainThread {
            val wv = activeWebView ?: return@runOnMainThread
            if (isBrowserMedia) {
                wv.evaluateJavascript(
                    "(function(){if(window.__auraMediaControl){window.__auraMediaControl('pause');return;}document.querySelectorAll('video,audio').forEach(function(m){try{m.pause();}catch(e){}});})();",
                    null
                )
            } else {
                wv.evaluateJavascript("if (player && player.pauseVideo) { player.pauseVideo(); }", null)
            }
        }
    }

    fun next() {
        runOnMainThread {
            val wv = activeWebView ?: return@runOnMainThread
            if (!isBrowserMedia) return@runOnMainThread
            // Keep WakeLock + WifiLock alive across transient pause/ended events while loading next track on locked screen
            wakeBrowserWebView(wv, graceMs = 18_000L)
            wv.evaluateJavascript(
                "(function(){if(window.__auraMediaControl){return window.__auraMediaControl('next');}var mp=document.getElementById('movie_player');if(mp&&typeof mp.nextVideo==='function'){mp.nextVideo();return 'ok:next_video';}var b=document.querySelector('.ytp-next-button,.next-button,button[aria-label*=\"Next\" i]');if(b){b.click();return 'ok:clicked_next';}return 'none';})();"
            ) { res -> Log.d(TAG, "Browser next() result=$res") }
        }
    }

    fun previous() {
        runOnMainThread {
            val wv = activeWebView ?: return@runOnMainThread
            if (!isBrowserMedia) return@runOnMainThread
            wakeBrowserWebView(wv, graceMs = 18_000L)
            wv.evaluateJavascript(
                "(function(){if(window.__auraMediaControl){return window.__auraMediaControl('previous');}var mp=document.getElementById('movie_player');if(mp&&typeof mp.previousVideo==='function'){mp.previousVideo();return 'ok:prev_video';}var b=document.querySelector('.ytp-prev-button,.previous-button,button[aria-label*=\"Previous\" i]');if(b){b.click();return 'ok:clicked_prev';}return 'none';})();"
            ) { res -> Log.d(TAG, "Browser previous() result=$res") }
        }
    }

    fun seekTo(positionMs: Long) {
        runOnMainThread {
            val wv = activeWebView ?: return@runOnMainThread
            val clamped = positionMs.coerceAtLeast(0L)
            val sec = clamped / 1000.0
            activePositionMs = clamped
            if (isBrowserMedia) {
                wakeBrowserWebView(wv)
                wv.evaluateJavascript(
                    "(function(){if(window.__auraMediaControl){window.__auraMediaControl('seek',$sec);return;}var v=document.querySelector('#movie_player video,video,audio');if(v)v.currentTime=$sec;})();",
                    null
                )
            } else {
                wv.evaluateJavascript("if (player && player.seekTo) { player.seekTo($sec, true); }", null)
            }
            updateMediaSessionState(if (isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, activePositionMs)
            syncPlaybackState()
        }
    }

    fun onBrowserMediaState(
        context: Context,
        webView: WebView,
        state: Int,
        title: String,
        url: String,
        currentTimeMs: Long,
        durationMs: Long,
        tabId: String? = null,
        artist: String = "",
        artworkUrl: String = ""
    ) {
        runOnMainThread {
            val previousWebView = activeWebView
            if (previousWebView != null && previousWebView !== webView) {
                if (state != 1) return@runOnMainThread
                if (isBrowserMedia) {
                    runCatching {
                        previousWebView.evaluateJavascript("if(window.__auraMediaControl)window.__auraMediaControl('pause');", null)
                    }
                }
            }

            val appCtx = context.applicationContext
            appContext = appCtx
            isBrowserMedia = true
            activeWebView = webView
            activeTabId = tabId
            activeUrl = url
            if (openBrowserToken == null) openBrowserToken = UUID.randomUUID().toString()

            applyBrowserMetadata(appCtx, title, artist, artworkUrl, url)
            initMediaSession(appCtx)
            handlePlayerState(appCtx, state, currentTimeMs, durationMs)
        }
    }

    fun onBrowserTimeUpdate(
        currentTimeMs: Long,
        durationMs: Long,
        webView: WebView? = null,
        title: String = "",
        artist: String = "",
        artworkUrl: String = "",
        url: String = ""
    ) {
        runOnMainThread {
            if (!isBrowserMedia) return@runOnMainThread
            if (webView != null && activeWebView !== webView) return@runOnMainThread
            val ctx = appContext ?: activeWebView?.context?.applicationContext ?: return@runOnMainThread
            val metaChanged = if (url.isNotBlank() || title.isNotBlank() || artworkUrl.isNotBlank()) {
                applyBrowserMetadata(ctx, title, artist, artworkUrl, url.ifBlank { activeUrl.orEmpty() })
            } else false
            handleTimeUpdate(ctx, currentTimeMs, durationMs)
            if (metaChanged) updateNotification(ctx)
        }
    }

    fun onBrowserWebViewClosed(webView: WebView) {
        runOnMainThread {
            if (isBrowserMedia && activeWebView === webView) {
                activeWebView = null
                release()
            }
        }
    }

    fun onBrowserPageNavigatedAway(webView: WebView, newUrl: String?) {
        runOnMainThread {
            if (!isBrowserMedia || activeWebView !== webView) return@runOnMainThread
            val target = newUrl?.trim().orEmpty()
            if (target.isBlank() || target == "about:blank") {
                release(); return@runOnMainThread
            }
            val oldFam = hostFamily(activeUrl)
            val newFam = hostFamily(target)
            if (oldFam.isNotBlank() && newFam.isNotBlank() && oldFam != newFam) release()
        }
    }

    private fun hostFamily(url: String?): String {
        if (url.isNullOrBlank()) return ""
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull().orEmpty()
        if (host.isBlank()) return ""
        if (host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com")) return "youtube.com"
        return host.removePrefix("www.").removePrefix("m.")
    }

    private fun applyBrowserMetadata(
        context: Context,
        title: String,
        artist: String,
        artworkUrl: String,
        url: String
    ): Boolean {
        val ytVideoId = extractYouTubeVideoId(url)
        val newVideoId = ytVideoId ?: "browser_media"
        var cleanTitle = title.trim()
        for (suffix in listOf(" - YouTube Music", " - YouTube")) {
            if (cleanTitle.endsWith(suffix) && cleanTitle.length > suffix.length) {
                cleanTitle = cleanTitle.removeSuffix(suffix).trim()
            }
        }
        val newTitle = cleanTitle.takeIf { it.isNotBlank() && it != "New Tab" && it != "YouTube" }
            ?: activeTitle.takeIf { it.isNotBlank() && activeVideoId == newVideoId }
            ?: "Browser Media"
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull().orEmpty()
        val newArtist = artist.trim().ifBlank {
            when {
                host == "music.youtube.com" -> "YouTube Music"
                host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com") -> "YouTube"
                host.isNotBlank() -> host.removePrefix("www.").removePrefix("m.")
                else -> "Browser"
            }
        }
        val newThumb = artworkUrl.trim().takeIf { it.isNotBlank() }
            ?: ytVideoId?.let { "https://img.youtube.com/vi/$it/hqdefault.jpg" }
        val thumbChanged = newThumb != activeThumbnailUrl
        val changed = newVideoId != activeVideoId || newTitle != activeTitle || newArtist != activeArtist || thumbChanged
        activeVideoId = newVideoId
        activeTitle = newTitle
        activeArtist = newArtist
        activeUrl = url
        activeThumbnailUrl = newThumb
        if (thumbChanged) {
            thumbnailBitmap = null
            thumbnailGeneration++
            if (!newThumb.isNullOrBlank()) loadThumbnailAsync(context, newThumb)
        }
        return changed
    }

    private fun extractYouTubeVideoId(url: String): String? {
        if (url.isBlank()) return null
        val reg = Regex("(?:v=|youtu\\.be/|embed/|shorts/)([a-zA-Z0-9_-]{11})")
        return reg.find(url)?.groupValues?.getOrNull(1)
    }

    private fun handlePlayerState(context: Context, state: Int, currentTimeMs: Long, durationMs: Long) {
        activePositionMs = currentTimeMs
        if (durationMs > 0) activeDurationMs = durationMs

        when (state) {
            1 -> { // PLAYING
                isPlaying = true
                trackSwitchGraceUntilMs = 0L
                updateMediaSessionState(PlaybackState.STATE_PLAYING, activePositionMs)
                updateNotification(context)
            }
            2 -> { // PAUSED
                isPlaying = false
                updateMediaSessionState(PlaybackState.STATE_PAUSED, activePositionMs)
                updateNotification(context, graceMs = remainingGraceMs())
            }
            0 -> { // ENDED
                isPlaying = false
                updateMediaSessionState(PlaybackState.STATE_PAUSED, activePositionMs)
                updateNotification(context, graceMs = maxOf(10_000L, remainingGraceMs()))
            }
            3 -> { // BUFFERING
                updateMediaSessionState(PlaybackState.STATE_BUFFERING, activePositionMs)
                val grace = remainingGraceMs()
                if (grace > 0L) updateNotification(context, graceMs = grace)
            }
        }
        syncPlaybackState()
    }

    private fun handleTimeUpdate(context: Context, currentTimeMs: Long, durationMs: Long) {
        activePositionMs = currentTimeMs
        if (durationMs > 0) activeDurationMs = durationMs
        val now = SystemClock.elapsedRealtime()
        if (isPlaying && now - lastTimeSyncElapsedMs >= 1000L) {
            lastTimeSyncElapsedMs = now
            updateMediaSessionState(PlaybackState.STATE_PLAYING, activePositionMs)
        }
        syncPlaybackState()
    }

    private fun updateMediaSessionState(state: Int, positionMs: Long) {
        val session = mediaSession ?: return

        val playbackSpeed = if (state == PlaybackState.STATE_PLAYING) 1.0f else 0.0f
        val actions = PlaybackState.ACTION_PLAY or
            PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_SEEK_TO or
            PlaybackState.ACTION_STOP or
            (if (isBrowserMedia) PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS else 0L)
        val playbackState = PlaybackState.Builder()
            .setActions(actions)
            .setState(state, positionMs, playbackSpeed)
            .build()
        session.setPlaybackState(playbackState)

        val metadataBuilder = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, activeTitle)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, activeArtist)
            .putString(MediaMetadata.METADATA_KEY_ALBUM, if (isBrowserMedia) "Aura AI Browser" else "Aura AI")
            .putLong(MediaMetadata.METADATA_KEY_DURATION, activeDurationMs)

        thumbnailBitmap?.let {
            metadataBuilder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it)
            metadataBuilder.putBitmap(MediaMetadata.METADATA_KEY_ART, it)
        }
        session.setMetadata(metadataBuilder.build())
    }

    internal fun buildCurrentNotification(context: Context): Notification? {
        val session = mediaSession ?: return null

        val contentIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                if (isBrowserMedia && openBrowserToken != null) {
                    putExtra(EXTRA_OPEN_BROWSER_TOKEN, openBrowserToken)
                }
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        fun bcast(action: String, code: Int): PendingIntent = PendingIntent.getBroadcast(
            context, code,
            Intent(action).setPackage(context.packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val playPauseIcon = if (isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        val playPauseTitle = if (isPlaying) "Pause" else "Play"
        val playPauseIntent = bcast(if (isPlaying) ACTION_YT_PAUSE else ACTION_YT_PLAY, 1)
        val stopIntent = bcast(ACTION_YT_STOP, 2)

        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(activeTitle)
            .setContentText(activeArtist)
            .setSubText("Aura AI")
            .setContentIntent(contentIntent)
            .setDeleteIntent(stopIntent)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(isPlaying)

        if (isBrowserMedia) {
            builder
                .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(context, android.R.drawable.ic_media_previous), "Previous", bcast(ACTION_YT_PREV, 3)).build())
                .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(context, playPauseIcon), playPauseTitle, playPauseIntent).build())
                .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(context, android.R.drawable.ic_media_next), "Next", bcast(ACTION_YT_NEXT, 4)).build())
                .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(context, android.R.drawable.ic_menu_close_clear_cancel), "Close", stopIntent).build())
                .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1, 2))
        } else {
            builder
                .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(context, playPauseIcon), playPauseTitle, playPauseIntent).build())
                .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(context, android.R.drawable.ic_menu_close_clear_cancel), "Close", stopIntent).build())
                .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1))
        }

        thumbnailBitmap?.let { builder.setLargeIcon(it) }
        return builder.build()
    }

    private fun updateNotification(context: Context, graceMs: Long = 0L) {
        val notification = buildCurrentNotification(context) ?: return
        MediaPlaybackService.startOrUpdate(context, notification, keepAwake = isPlaying, graceMs = graceMs)
    }

    private fun hideNotification(context: Context) {
        MediaPlaybackService.stop(context)
    }

    private fun loadThumbnailAsync(context: Context, url: String?) {
        if (url.isNullOrBlank()) return
        scope.launch(Dispatchers.IO) {
            try {
                val loader = context.imageLoader
                val request = ImageRequest.Builder(context)
                    .data(url)
                    .diskCachePolicy(coil.request.CachePolicy.DISABLED)
                    .allowHardware(false)
                    .build()
                val result = loader.execute(request)
                val drawable = result.drawable
                if (drawable is BitmapDrawable) {
                    thumbnailBitmap = drawable.bitmap
                    withContext(Dispatchers.Main) {
                        updateMediaSessionState(
                            if (isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                            activePositionMs
                        )
                        updateNotification(context)
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "Thumbnail download for notification skipped: ${e.message}")
            }
        }
    }

    private fun ensureChannelCreated(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "YouTube Playback",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows playback controls for videos in chat"
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    fun release() {
        runOnMainThread {
            val ctx = appContext ?: activeWebView?.context
            if (ctx != null) {
                hideNotification(ctx)
                if (isReceiverRegistered) {
                    try {
                        ctx.applicationContext.unregisterReceiver(mediaActionReceiver)
                    } catch (_: Exception) {}
                    isReceiverRegistered = false
                }
            }

            mediaSession?.let {
                it.isActive = false
                it.release()
            }
            mediaSession = null

            if (isBrowserMedia) {
                try {
                    activeWebView?.evaluateJavascript("var v = document.querySelector('video'); if (v) { v.pause(); }", null)
                } catch (_: Exception) {}
            } else {
                parkHolder?.let {
                    (it.parent as? ViewGroup)?.removeView(it)
                }
                parkHolder = null

                activeWebView?.let { wv ->
                    (wv.parent as? ViewGroup)?.removeView(wv)
                    try { wv.destroy() } catch (_: Exception) {}
                }
            }
            isBrowserMedia = false
            activeWebView = null
            activeTabId = null
            activeVideoId = null
            activeTitle = "YouTube Video"
            activeArtist = "YouTube"
            activeUrl = null
            activeThumbnailUrl = null
            openBrowserToken = null
            thumbnailBitmap = null
            isPlaying = false
            activePositionMs = 0L
            activeDurationMs = 0L
            syncPlaybackState()
        }
    }

    class YouTubeMediaJsInterface(
        private val onStateChange: (state: Int, currentTimeMs: Long, durationMs: Long) -> Unit,
        private val onTimeUpdate: (currentTimeMs: Long, durationMs: Long) -> Unit
    ) {
        @JavascriptInterface
        fun onPlayerReady(durationSec: Double) {
            onStateChange(2, 0L, (durationSec * 1000).toLong())
        }

        @JavascriptInterface
        fun onPlayerStateChange(state: Int, currentTimeSec: Double, durationSec: Double) {
            onStateChange(state, (currentTimeSec * 1000).toLong(), (durationSec * 1000).toLong())
        }

        @JavascriptInterface
        fun onTimeUpdate(currentTimeSec: Double, durationSec: Double) {
            onTimeUpdate((currentTimeSec * 1000).toLong(), (durationSec * 1000).toLong())
        }
    }
}
