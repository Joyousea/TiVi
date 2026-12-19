package com.example.player

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.example.data.Repository
import com.example.model.StreamSource
import com.example.model.UserScript
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class WebViewController(
    private val webView: WebView,
    private val repository: Repository,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onFirstFrameRendered(sessionId: Long)
        fun onStreamError(sessionId: Long, reason: String)
        fun onLoadingStateChanged(sessionId: Long, isLoading: Boolean)
        fun onScriptEvaluated(sessionId: Long, scriptName: String?, rawMode: Boolean)
        fun onStreamUrlSniffed(
            sessionId: Long,
            streamUrl: String,
            headers: Map<String, String> = emptyMap()
        ) {}
    }

    enum class UserAgentMode {
        DESKTOP,
        MOBILE
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val loadGeneration = AtomicLong(0L)
    private val sniffedStreamForSession = AtomicBoolean(false)

    @Volatile
    private var activeSessionId: Long = 0L

    @Volatile
    private var currentUrl: String = ""

    @Volatile
    private var currentSource: StreamSource? = null

    @Volatile
    private var userAgentMode: UserAgentMode = UserAgentMode.DESKTOP

    @Volatile
    private var activeUserAgent: String = DESKTOP_CHROME_UA

    @Volatile
    private var sniffingEnabled: Boolean = true

    @Volatile
    private var ignoredSniffUrls: Set<String> = emptySet()

    @Volatile
    var isRawMode: Boolean = false
        private set

    @Volatile
    private var firstFrameNotifiedForSession: Boolean = false

    @Volatile
    private var latestScripts: List<UserScript> = emptyList()

    private var scriptsObserverJob: Job? = null
    private var pageTimeoutRunnable: Runnable? = null

    init {
        configureWebView()
        observeScriptsHotReload()
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun configureWebView() {
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        webView.setBackgroundColor(0xFF000000.toInt())
        webView.isHorizontalScrollBarEnabled = false
        webView.isVerticalScrollBarEnabled = false

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        val defaultUa = resolveUserAgent(customUa = "")
        activeUserAgent = defaultUa

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = false
            allowContentAccess = false
            userAgentString = defaultUa
        }

        webView.addJavascriptInterface(TiviJsBridge(), JS_BRIDGE_NAME)
        webView.webChromeClient = object : WebChromeClient() {}
        webView.webViewClient = object : WebViewClient() {

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url?.toString().orEmpty()
                return !(url.startsWith("http://", ignoreCase = true) ||
                    url.startsWith("https://", ignoreCase = true) ||
                    url == ABOUT_BLANK)
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val targetUrl = request?.url?.toString().orEmpty()
                if (targetUrl.isNotBlank()) {
                    trySniffStreamUrl(
                        rawUrl = targetUrl,
                        requestHeaders = request?.requestHeaders.orEmpty()
                    )
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                val targetUrl = url.orEmpty()
                if (targetUrl == ABOUT_BLANK) return
                val session = activeSessionId
                callbacks.onLoadingStateChanged(session, true)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val targetUrl = url.orEmpty()
                if (targetUrl.isBlank() || targetUrl == ABOUT_BLANK) return
                val session = activeSessionId
                val generation = loadGeneration.get()
                runOnMainImmediate {
                    if (session != activeSessionId || generation != loadGeneration.get()) return@runOnMainImmediate
                    currentUrl = targetUrl
                    injectAppropriateScripts(session, targetUrl)
                    if (isRawMode) {
                        notifyFirstFrameOnce(session)
                    }
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    val session = activeSessionId
                    val url = request.url?.toString().orEmpty()
                    if (url == ABOUT_BLANK) return
                    cancelPageTimeout()
                    callbacks.onStreamError(
                        session,
                        error?.description?.toString()?.ifBlank { null } ?: "网页加载失败"
                    )
                }
            }
        }
    }

    private fun observeScriptsHotReload() {
        scriptsObserverJob?.cancel()
        scriptsObserverJob = scope.launch {
            latestScripts = repository.getScriptsSnapshot()
            repository.scripts.collectLatest { updatedScripts ->
                val changed = latestScripts != updatedScripts
                latestScripts = updatedScripts
                if (changed && currentUrl.isNotBlank() && currentUrl != ABOUT_BLANK && !isRawMode) {
                    if (webView.visibility == View.VISIBLE) {
                        hotReloadScriptsOnCurrentPage()
                    }
                }
            }
        }
    }

    fun load(
        sessionId: Long,
        source: StreamSource,
        enableStreamSniffing: Boolean = true,
        ignoredUrls: Set<String> = emptySet()
    ) {
        activeSessionId = sessionId
        val generation = loadGeneration.incrementAndGet()
        sniffedStreamForSession.set(false)
        sniffingEnabled = enableStreamSniffing
        ignoredSniffUrls = ignoredUrls.toSet()
        firstFrameNotifiedForSession = false
        currentSource = source
        currentUrl = source.url

        runOnMainImmediate {
            if (sessionId != activeSessionId || generation != loadGeneration.get()) return@runOnMainImmediate
            cancelPageTimeout()
            webView.onResume()
            webView.resumeTimers()
            webView.visibility = View.VISIBLE
            updateWebViewFocusability()

            val resolvedUa = resolveUserAgent(source.userAgent)
            activeUserAgent = resolvedUa
            webView.settings.userAgentString = resolvedUa
            callbacks.onLoadingStateChanged(sessionId, true)

            schedulePageTimeout(sessionId, generation)

            val headers = HashMap<String, String>()
            if (source.referer.isNotBlank()) {
                headers["Referer"] = source.referer
            }
            if (headers.isEmpty()) {
                webView.loadUrl(source.url)
            } else {
                webView.loadUrl(source.url, headers)
            }
        }
    }

    fun setSniffingEnabled(enabled: Boolean) {
        sniffingEnabled = enabled
    }

    fun setIgnoredSniffUrls(urls: Set<String>) {
        ignoredSniffUrls = urls.toSet()
    }

    fun setUserAgentMode(mode: UserAgentMode, reloadIfActive: Boolean = true) {
        if (userAgentMode == mode) return
        userAgentMode = mode
        runOnMainImmediate {
            val customUa = currentSource?.userAgent.orEmpty()
            val resolvedUa = resolveUserAgent(customUa)
            activeUserAgent = resolvedUa
            webView.settings.userAgentString = resolvedUa
            if (reloadIfActive && currentUrl.isNotBlank() && currentUrl != ABOUT_BLANK) {
                sniffedStreamForSession.set(false)
                webView.reload()
            }
        }
    }

    fun getUserAgentMode(): UserAgentMode = userAgentMode

    fun setRawMode(enabled: Boolean, reloadCurrent: Boolean = true) {
        if (isRawMode == enabled) return
        isRawMode = enabled
        runOnMainImmediate {
            updateWebViewFocusability()
            if (reloadCurrent && currentUrl.isNotBlank() && currentUrl != ABOUT_BLANK) {
                sniffedStreamForSession.set(false)
                webView.reload()
            }
        }
    }

    fun setMuted(muted: Boolean) {
        runOnMainImmediate {
            val js = """
                (function() {
                    var muteState = ${if (muted) "true" else "false"};
                    function applyMute(doc) {
                        if (!doc) return;
                        var nodes = doc.querySelectorAll('video, audio');
                        for (var i = 0; i < nodes.length; i++) {
                            nodes[i].muted = muteState;
                            if (!muteState) { nodes[i].volume = 1.0; }
                        }
                        var frames = doc.querySelectorAll('iframe');
                        for (var j = 0; j < frames.length; j++) {
                            try { applyMute(frames[j].contentDocument); } catch (e) {}
                        }
                    }
                    applyMute(document);
                })();
            """.trimIndent()
            webView.evaluateJavascript(js, null)
        }
    }

    fun setPaused(paused: Boolean) {
        runOnMainImmediate {
            val js = """
                (function() {
                    var shouldPause = ${if (paused) "true" else "false"};
                    function toggleMedia(doc) {
                        if (!doc) return;
                        var nodes = doc.querySelectorAll('video, audio');
                        for (var i = 0; i < nodes.length; i++) {
                            try {
                                if (shouldPause) { nodes[i].pause(); } else { nodes[i].play(); }
                            } catch (e) {}
                        }
                        var frames = doc.querySelectorAll('iframe');
                        for (var j = 0; j < frames.length; j++) {
                            try { toggleMedia(frames[j].contentDocument); } catch (e) {}
                        }
                    }
                    toggleMedia(document);
                })();
            """.trimIndent()
            webView.evaluateJavascript(js, null)
        }
    }

    fun hardStop() {
        loadGeneration.incrementAndGet()
        sniffedStreamForSession.set(false)
        firstFrameNotifiedForSession = false
        currentUrl = ""
        currentSource = null
        cancelPageTimeout()

        runOnMainImmediate {
            cancelPageTimeout()
            runCatching { webView.evaluateJavascript(STOP_ALL_MEDIA_JS, null) }
            runCatching { webView.stopLoading() }
            runCatching { webView.loadUrl(ABOUT_BLANK) }
            runCatching { webView.onPause() }
            runCatching { webView.pauseTimers() }
            webView.visibility = View.GONE
        }
    }

    fun destroy() {
        hardStop()
        scriptsObserverJob?.cancel()
        scope.cancel()
        runOnMainImmediate {
            runCatching { webView.removeJavascriptInterface(JS_BRIDGE_NAME) }
            runCatching { webView.destroy() }
        }
    }

    fun trySniffStreamUrl(
        rawUrl: String,
        requestHeaders: Map<String, String> = emptyMap()
    ): Boolean {
        if (!sniffingEnabled || isRawMode) return false
        val session = activeSessionId
        val generation = loadGeneration.get()
        if (session <= 0L) return false

        val normalizedUrl = rawUrl.trim()
        if (normalizedUrl.isEmpty() || normalizedUrl == ABOUT_BLANK) return false
        if (ignoredSniffUrls.contains(normalizedUrl)) return false
        if (!isSniffableStreamUrl(normalizedUrl)) return false
        if (!sniffedStreamForSession.compareAndSet(false, true)) return false

        val headers = buildSniffedHeaders(
            requestHeaders = requestHeaders,
            pageUrl = currentUrl,
            fallbackUserAgent = activeUserAgent,
            fallbackReferer = currentSource?.referer.orEmpty()
        )

        runOnMainImmediate {
            if (session != activeSessionId ||
                generation != loadGeneration.get() ||
                isRawMode ||
                !sniffingEnabled
            ) {
                sniffedStreamForSession.set(false)
                return@runOnMainImmediate
            }
            cancelPageTimeout()
            callbacks.onStreamUrlSniffed(session, normalizedUrl, headers)
        }
        return true
    }

    private fun hotReloadScriptsOnCurrentPage() {
        val session = activeSessionId
        val url = currentUrl
        if (url.isBlank() || url == ABOUT_BLANK) return
        webView.evaluateJavascript(
            """
                window.__TIVIAUTO_RESIZE_ACTIVE__ = false;
                window.__TIVIAUTO_INJECTED__ = false;
                window.__TVAUTO_SITE_INJECTED__ = false;
                if (window.__TIVIAUTO_RESIZE_TIMER__) {
                    clearInterval(window.__TIVIAUTO_RESIZE_TIMER__);
                    window.__TIVIAUTO_RESIZE_TIMER__ = null;
                }
                if (window.__TVAUTO_SITE_TIMER__) {
                    clearInterval(window.__TVAUTO_SITE_TIMER__);
                    window.__TVAUTO_SITE_TIMER__ = null;
                }
            """.trimIndent(),
            null
        )
        injectAppropriateScripts(session, url)
    }

    private fun injectAppropriateScripts(sessionId: Long, url: String) {
        if (isRawMode) {
            callbacks.onScriptEvaluated(sessionId, scriptName = null, rawMode = true)
            return
        }

        val matchedScripts = findMatchingUserScripts(url, latestScripts)
        if (matchedScripts.isNotEmpty()) {
            for (script in matchedScripts) {
                val wrapped = """
                    (function() {
                        try {
                            ${script.jsCode}
                        } catch (err) {
                            console.error('TiviAuto UserScript error:', err);
                        }
                    })();
                """.trimIndent()
                webView.evaluateJavascript(wrapped, null)
            }
            notifyFirstFrameOnce(sessionId)
            callbacks.onScriptEvaluated(
                sessionId,
                scriptName = matchedScripts.joinToString(", ") { it.name },
                rawMode = false
            )
        } else {
            webView.evaluateJavascript(UNIVERSAL_FULLSCREEN_HIJACK_JS, null)
            callbacks.onScriptEvaluated(sessionId, scriptName = "通用全屏劫持", rawMode = false)
        }
    }

    private fun findMatchingUserScripts(url: String, scripts: List<UserScript>): List<UserScript> {
        if (url.isBlank()) return emptyList()
        val host = runCatching { Uri.parse(url).host.orEmpty() }.getOrDefault("")
        return scripts.filter { script ->
            if (!script.enabled) return@filter false
            val pattern = script.matchPattern.trim()
            if (pattern.isEmpty()) return@filter false
            when {
                pattern == "*" -> true
                url.equals(pattern, ignoreCase = true) -> true
                host.isNotBlank() && host.equals(pattern, ignoreCase = true) -> true
                host.isNotBlank() && host.endsWith(".$pattern", ignoreCase = true) -> true
                pattern.contains('*') -> {
                    val regexStr = Regex.escape(pattern).replace("\\*", ".*")
                    Regex(regexStr, RegexOption.IGNORE_CASE).containsMatchIn(url)
                }
                else -> url.contains(pattern, ignoreCase = true)
            }
        }
    }

    private fun resolveUserAgent(customUa: String): String {
        if (customUa.isNotBlank()) return customUa.trim()
        return when (userAgentMode) {
            UserAgentMode.DESKTOP -> DESKTOP_CHROME_UA
            UserAgentMode.MOBILE -> MOBILE_CHROME_UA
        }
    }

    private fun updateWebViewFocusability() {
        webView.isFocusable = isRawMode
        webView.isFocusableInTouchMode = isRawMode
    }

    private fun schedulePageTimeout(sessionId: Long, generation: Long) {
        cancelPageTimeout()
        val runnable = Runnable {
            if (sessionId == activeSessionId &&
                generation == loadGeneration.get() &&
                !firstFrameNotifiedForSession &&
                !isRawMode
            ) {
                callbacks.onStreamError(sessionId, "网页视频劫持超时")
            }
        }
        pageTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, PAGE_LOAD_TIMEOUT_MS)
    }

    private fun cancelPageTimeout() {
        pageTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        pageTimeoutRunnable = null
    }

    private fun notifyFirstFrameOnce(sessionId: Long) {
        if (sessionId != activeSessionId || firstFrameNotifiedForSession) return
        firstFrameNotifiedForSession = true
        cancelPageTimeout()
        callbacks.onLoadingStateChanged(sessionId, false)
        callbacks.onFirstFrameRendered(sessionId)
    }

    private fun runOnMainImmediate(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }

    private inner class TiviJsBridge {
        @JavascriptInterface
        fun onVideoDetected() {
            val session = activeSessionId
            val generation = loadGeneration.get()
            mainHandler.post {
                if (session == activeSessionId && generation == loadGeneration.get()) {
                    notifyFirstFrameOnce(session)
                }
            }
        }
    }

    companion object {
        private const val ABOUT_BLANK = "about:blank"
        private const val JS_BRIDGE_NAME = "TiviAutoBridge"
        const val PAGE_LOAD_TIMEOUT_MS = 15_000L

        const val DESKTOP_CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        const val MOBILE_CHROME_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        private val STREAM_EXT_PATH_REGEX = Regex("""\.(m3u8|flv)$""", RegexOption.IGNORE_CASE)
        private val STREAM_EXT_QUERY_REGEX =
            Regex("""(?:^|&)(?:format|type|ext|output|stream_type)=(m3u8|flv)(?:&|$)""", RegexOption.IGNORE_CASE)

        private val STATIC_NON_STREAM_EXTS = listOf(
            ".ts", ".m4s", ".jpg", ".jpeg", ".png", ".gif", ".webp",
            ".svg", ".css", ".js", ".mjs", ".woff", ".woff2", ".ttf",
            ".ico", ".vtt", ".srt", ".json", ".xml", ".html", ".htm"
        )

        private val AD_HOST_KEYWORDS = listOf(
            "doubleclick", "googlesyndication", "googleadservices", "google-analytics",
            "adservice", "adserver", "adsystem", "adsrvr", "adnxs", "admob",
            "taboola", "outbrain", "moatads", "scorecardresearch", "criteo"
        )

        private val AD_OR_SEGMENT_PATH_REGEX = Regex(
            """(?:^|[/_\-.])(ads?|adv|advert|adserver|adservice|adsystem|adslot|adunit|adurl|preroll|midroll|postroll|commercial|guanggao|beacon|telemetry|tracking|tracker|vast|vpaid|splash|promo|stats?|log)(?:$|[/_\-.])""",
            RegexOption.IGNORE_CASE
        )

        fun isSniffableStreamUrl(rawUrl: String): Boolean {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return false

            val lower = trimmed.lowercase()
            if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false

            val withoutFragment = lower.substringBefore('#')
            val withoutQuery = withoutFragment.substringBefore('?')
            val query = withoutFragment.substringAfter('?', "")

            val schemeIdx = withoutQuery.indexOf("://")
            if (schemeIdx < 0) return false
            val afterScheme = withoutQuery.substring(schemeIdx + 3)
            val host = afterScheme.substringBefore('/').substringBefore(':')
            val path = if (afterScheme.contains('/')) "/" + afterScheme.substringAfter('/') else "/"

            if (host.isBlank()) return false
            if (AD_HOST_KEYWORDS.any { host.contains(it) }) return false
            if (STATIC_NON_STREAM_EXTS.any { path.endsWith(it) }) return false

            val isStreamExtension = STREAM_EXT_PATH_REGEX.containsMatchIn(path) ||
                STREAM_EXT_QUERY_REGEX.containsMatchIn(query)
            if (!isStreamExtension) return false

            if (AD_OR_SEGMENT_PATH_REGEX.containsMatchIn(path)) return false
            if (query.isNotBlank() &&
                (query.contains("ad_type=") ||
                    query.contains("adslot=") ||
                    query.contains("adunit=") ||
                    query.contains("preroll") ||
                    query.contains("midroll") ||
                    query.contains("guanggao"))
            ) {
                return false
            }

            return true
        }

        fun buildSniffedHeaders(
            requestHeaders: Map<String, String>,
            pageUrl: String,
            fallbackUserAgent: String,
            fallbackReferer: String
        ): Map<String, String> {
            val result = LinkedHashMap<String, String>()
            var ua = ""
            var referer = ""
            var origin = ""

            for ((key, value) in requestHeaders) {
                val cleanValue = value.trim()
                if (cleanValue.isEmpty()) continue
                when {
                    key.equals("User-Agent", ignoreCase = true) -> ua = cleanValue
                    key.equals("Referer", ignoreCase = true) -> referer = cleanValue
                    key.equals("Origin", ignoreCase = true) -> origin = cleanValue
                }
            }

            val resolvedUa = ua.ifBlank { fallbackUserAgent.trim().ifBlank { DESKTOP_CHROME_UA } }
            val resolvedReferer = referer.ifBlank {
                fallbackReferer.trim().ifBlank {
                    if (pageUrl.startsWith("http://", ignoreCase = true) ||
                        pageUrl.startsWith("https://", ignoreCase = true)
                    ) {
                        pageUrl
                    } else {
                        ""
                    }
                }
            }

            result["User-Agent"] = resolvedUa
            if (resolvedReferer.isNotBlank()) {
                result["Referer"] = resolvedReferer
            }
            if (origin.isNotBlank()) {
                result["Origin"] = origin
            }
            return result
        }

        private val STOP_ALL_MEDIA_JS = """
            (function() {
                window.__TIVIAUTO_RESIZE_ACTIVE__ = false;
                window.__TIVIAUTO_INJECTED__ = false;
                window.__TVAUTO_SITE_INJECTED__ = false;
                if (window.__TIVIAUTO_RESIZE_TIMER__) {
                    clearInterval(window.__TIVIAUTO_RESIZE_TIMER__);
                    window.__TIVIAUTO_RESIZE_TIMER__ = null;
                }
                if (window.__TVAUTO_SITE_TIMER__) {
                    clearInterval(window.__TVAUTO_SITE_TIMER__);
                    window.__TVAUTO_SITE_TIMER__ = null;
                }
                function stopDoc(doc) {
                    if (!doc) return;
                    var medias = doc.querySelectorAll('video, audio');
                    for (var i = 0; i < medias.length; i++) {
                        try {
                            medias[i].muted = true;
                            medias[i].volume = 0;
                            medias[i].pause();
                            medias[i].removeAttribute('src');
                            medias[i].load();
                        } catch (e) {}
                    }
                    var frames = doc.querySelectorAll('iframe');
                    for (var j = 0; j < frames.length; j++) {
                        try { stopDoc(frames[j].contentDocument); } catch (e) {}
                    }
                }
                stopDoc(document);
            })();
        """.trimIndent()

        private val UNIVERSAL_FULLSCREEN_HIJACK_JS = """
            (function() {
                if (window.__TIVIAUTO_INJECTED__ || window.__TIVIAUTO_RESIZE_ACTIVE__) return;
                window.__TIVIAUTO_INJECTED__ = true;
                window.__TIVIAUTO_RESIZE_ACTIVE__ = true;

                var HIJACK_TIMEOUT_MS = 15000;
                var CLICK_THROTTLE_MS = 2500;
                var startTime = Date.now();
                var pageUrl = (window.location.href || '').toLowerCase();
                var isDouyu = pageUrl.indexOf('douyu') !== -1;
                var isHuya = pageUrl.indexOf('huya') !== -1;
                var isDirectM3u = pageUrl.indexOf('.m3u8') !== -1 || pageUrl.indexOf('.m3u') !== -1;
                var needScaleHalf = !(isDouyu || isHuya || isDirectM3u);

                var PLAY_BTN_SELECTORS = [
                    '.play-btn',
                    '.btn-play',
                    '.play-icon',
                    '.tv-play-btn',
                    '.player-play-btn',
                    '#playBtn',
                    '#play-btn',
                    '.vjs-big-play-button',
                    '.prism-big-play-btn',
                    '.xgplayer-start',
                    '.dplayer-play-icon',
                    '.art-state',
                    '.jw-icon-playback',
                    '.bilibili-player-video-btn-start',
                    '.txp_btn_play',
                    '.cntv-play-btn',
                    '.video-play-btn',
                    '.poster-play',
                    '.icon-play',
                    '[data-action="play"]',
                    '[aria-label*="播放"]',
                    '[aria-label*="Play" i]',
                    '[title*="播放"]'
                ];

                var notified = false;
                var attempts = 0;

                function notifyNativeFrameReady() {
                    if (notified) return;
                    notified = true;
                    if (window.$JS_BRIDGE_NAME && typeof window.$JS_BRIDGE_NAME.onVideoDetected === 'function') {
                        window.$JS_BRIDGE_NAME.onVideoDetected();
                    }
                }

                function isElementVisible(el, doc) {
                    if (!el || !el.getBoundingClientRect) return false;
                    try {
                        var win = doc.defaultView || window;
                        var style = win.getComputedStyle ? win.getComputedStyle(el) : null;
                        if (style && (style.display === 'none' || style.visibility === 'hidden' || parseFloat(style.opacity || '1') === 0)) {
                            return false;
                        }
                        var rect = el.getBoundingClientRect();
                        return rect.width > 0 && rect.height > 0;
                    } catch (e) {
                        return false;
                    }
                }

                function dispatchSimulatedClick(el, doc) {
                    if (!el) return false;
                    var now = Date.now();
                    var lastTs = parseInt(el.getAttribute('data-tiviauto-click-ts') || '0', 10);
                    if (now - lastTs < CLICK_THROTTLE_MS) return false;
                    el.setAttribute('data-tiviauto-click-ts', String(now));
                    try {
                        var win = doc.defaultView || window;
                        var rect = el.getBoundingClientRect ? el.getBoundingClientRect() : { left: 0, top: 0, width: 10, height: 10 };
                        var cx = rect.left + rect.width / 2;
                        var cy = rect.top + rect.height / 2;
                        var opts = { bubbles: true, cancelable: true, view: win, clientX: cx, clientY: cy };
                        if (typeof win.PointerEvent === 'function') {
                            el.dispatchEvent(new win.PointerEvent('pointerdown', opts));
                            el.dispatchEvent(new win.PointerEvent('pointerup', opts));
                        }
                        el.dispatchEvent(new win.MouseEvent('mousedown', opts));
                        el.dispatchEvent(new win.MouseEvent('mouseup', opts));
                        if (typeof el.click === 'function') {
                            el.click();
                        } else {
                            el.dispatchEvent(new win.MouseEvent('click', opts));
                        }
                        return true;
                    } catch (e) {
                        try {
                            if (typeof el.click === 'function') el.click();
                            return true;
                        } catch (e2) {
                            return false;
                        }
                    }
                }

                function triggerPlayButtons(doc, hasPlayingVideo) {
                    if (!doc || hasPlayingVideo) return;
                    var clicked = false;
                    for (var s = 0; s < PLAY_BTN_SELECTORS.length; s++) {
                        try {
                            var btns = doc.querySelectorAll(PLAY_BTN_SELECTORS[s]);
                            for (var b = 0; b < btns.length; b++) {
                                if (isElementVisible(btns[b], doc) && dispatchSimulatedClick(btns[b], doc)) {
                                    clicked = true;
                                    break;
                                }
                            }
                        } catch (e) {}
                        if (clicked) break;
                    }
                    if (!clicked) {
                        try {
                            var playerBox = doc.querySelector('#player');
                            if (playerBox && isElementVisible(playerBox, doc)) {
                                var innerVideo = playerBox.querySelector('video');
                                if (!innerVideo || innerVideo.paused) {
                                    dispatchSimulatedClick(playerBox, doc);
                                }
                            }
                        } catch (e) {}
                    }
                }

                function clearAncestorOcclusion(node, doc) {
                    var el = node;
                    while (el) {
                        try {
                            if (el.style) {
                                el.style.setProperty('overflow', 'visible', 'important');
                                if (el !== doc.body && el !== doc.documentElement) {
                                    el.style.setProperty('z-index', '2147483647', 'important');
                                }
                            }
                        } catch (e) {}
                        el = el.parentElement;
                    }
                }

                function applyVideoFullscreen(video, doc, hostFrame) {
                    if (!video) return false;
                    try {
                        if (!video.getAttribute('data-tiviauto-bound')) {
                            var onReady = function() {
                                if (video.readyState >= 2 || !video.paused) {
                                    notifyNativeFrameReady();
                                }
                            };
                            video.addEventListener('playing', onReady);
                            video.addEventListener('canplay', onReady);
                            video.addEventListener('loadeddata', onReady);
                            video.addEventListener('seeked', onReady);
                            video.setAttribute('data-tiviauto-bound', 'true');
                        }

                        if (hostFrame && hostFrame.style) {
                            hostFrame.style.cssText = 'position:fixed !important; inset:0 !important; width:100vw !important; height:100vh !important; border:0 !important; margin:0 !important; padding:0 !important; z-index:2147483647 !important; background:#000 !important;';
                        }

                        if (doc.documentElement && doc.documentElement.style) {
                            doc.documentElement.style.setProperty('overflow', 'hidden', 'important');
                            doc.documentElement.style.setProperty('background', '#000', 'important');
                            doc.documentElement.style.setProperty('margin', '0', 'important');
                            doc.documentElement.style.setProperty('padding', '0', 'important');
                        }

                        if (doc.body && doc.body.style) {
                            doc.body.style.setProperty('overflow', 'hidden', 'important');
                            doc.body.style.setProperty('background', '#000', 'important');
                            doc.body.style.setProperty('margin', '0', 'important');
                            doc.body.style.setProperty('padding', '0', 'important');
                            doc.body.style.transformOrigin = 'top left';
                            if (!hostFrame && needScaleHalf) {
                                doc.body.style.transform = 'scale(0.5)';
                            } else {
                                doc.body.style.transform = '';
                            }
                        }

                        if (!hostFrame && needScaleHalf) {
                            video.style.cssText = 'position:fixed !important; top:0 !important; left:0 !important; width:200vw !important; height:200vh !important; object-fit:contain !important; z-index:2147483647 !important; background:#000 !important;';
                        } else {
                            video.style.cssText = 'position:fixed !important; top:0 !important; left:0 !important; inset:0 !important; width:100vw !important; height:100vh !important; object-fit:contain !important; z-index:2147483647 !important; background:#000 !important;';
                        }

                        clearAncestorOcclusion(video, doc);

                        video.muted = false;
                        video.volume = 1.0;
                        video.removeAttribute('muted');
                        var playPromise = video.play();
                        if (playPromise && typeof playPromise.catch === 'function') {
                            playPromise.catch(function() {
                                try {
                                    video.muted = true;
                                    video.play();
                                } catch (e2) {}
                            });
                        }

                        if (video.readyState >= 2 || !video.paused) {
                            notifyNativeFrameReady();
                        }
                        return true;
                    } catch (err) {
                        return false;
                    }
                }

                function scanDocument(doc, hostFrame) {
                    if (!doc) return null;
                    var videos = doc.querySelectorAll('video');
                    var foundVideo = null;
                    for (var i = 0; i < videos.length; i++) {
                        if (applyVideoFullscreen(videos[i], doc, hostFrame)) {
                            foundVideo = videos[i];
                            break;
                        }
                    }

                    var isPlaying = !!(foundVideo && !foundVideo.paused && foundVideo.readyState >= 2);
                    if (!isPlaying) {
                        triggerPlayButtons(doc, false);
                    }
                    if (foundVideo) return foundVideo;

                    var frames = doc.querySelectorAll('iframe');
                    for (var j = 0; j < frames.length; j++) {
                        try {
                            var innerDoc = frames[j].contentDocument || (frames[j].contentWindow && frames[j].contentWindow.document);
                            var found = scanDocument(innerDoc, frames[j]);
                            if (found) return found;
                        } catch (crossOriginErr) {}
                    }
                    return null;
                }

                function runTick() {
                    var activeVideo = scanDocument(document, null);
                    attempts++;
                    var elapsed = Date.now() - startTime;
                    if ((activeVideo && !activeVideo.paused && activeVideo.readyState >= 3) || elapsed >= HIJACK_TIMEOUT_MS || attempts > 30) {
                        if (window.__TIVIAUTO_RESIZE_TIMER__) {
                            clearInterval(window.__TIVIAUTO_RESIZE_TIMER__);
                            window.__TIVIAUTO_RESIZE_TIMER__ = null;
                        }
                    }
                }

                runTick();
                if (window.__TIVIAUTO_RESIZE_TIMER__) {
                    clearInterval(window.__TIVIAUTO_RESIZE_TIMER__);
                }
                window.__TIVIAUTO_RESIZE_TIMER__ = setInterval(runTick, 500);
            })();
        """.trimIndent()
    }
}
