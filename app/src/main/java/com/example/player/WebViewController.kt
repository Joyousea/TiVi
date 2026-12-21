package com.example.player

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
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
import java.io.ByteArrayInputStream
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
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
        fun onStreamUrlSniffed(sessionId: Long, streamUrl: String, headers: Map<String, String> = emptyMap()) {}
    }

    enum class UserAgentMode { DESKTOP, MOBILE }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs = webView.context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val loadGeneration = AtomicLong(0L)
    private val visualCallbackSeq = AtomicLong(0L)

    @Volatile private var activeSessionId: Long = 0L
    @Volatile private var currentUrl: String = ""
    @Volatile private var currentSource: StreamSource? = null
    @Volatile private var userAgentMode: UserAgentMode = UserAgentMode.DESKTOP
    @Volatile private var activeUserAgent: String = DESKTOP_CHROME_UA
    @Volatile var isRawMode: Boolean = false
        private set
    @Volatile private var webCompatRenderEnabled: Boolean = prefs.getBoolean(KEY_WEB_COMPAT_RENDER, false)
    @Volatile private var isWebEnginePaused: Boolean = false
    @Volatile private var firstFrameNotifiedForSession: Boolean = false
    @Volatile private var sniffingEnabled: Boolean = true
    @Volatile private var ignoredSniffUrls: Set<String> = emptySet()
    @Volatile private var activeVideoObjectFit: String = "contain"
    @Volatile private var latestScripts: List<UserScript> = emptyList()

    private val sniffEmittedForSession = AtomicBoolean(false)
    private val reportedSniffUrls: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())

    private var scriptsObserverJob: Job? = null
    private var pageTimeoutRunnable: Runnable? = null

    init {
        runCatching { configureWebView() }
        observeScriptsHotReload()
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun configureWebView() {
        applyWebLayerType()
        webView.alpha = 1f
        webView.setBackgroundColor(Color.BLACK)
        webView.isHorizontalScrollBarEnabled = false
        webView.isVerticalScrollBarEnabled = false
        runCatching {
            CookieManager.getInstance().apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(webView, true)
            }
        }
        activeUserAgent = resolveUserAgent("")
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
            textZoom = 100
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = false
            allowContentAccess = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                // Disable offscreenPreRaster to avoid Chromium tile-cache tearing/stale mosaic during live video decoding.
                offscreenPreRaster = false
            }
            userAgentString = activeUserAgent
        }
        runCatching { webView.addJavascriptInterface(TiviJsBridge(), JS_BRIDGE_NAME) }
        webView.webChromeClient = object : WebChromeClient() {
            override fun getDefaultVideoPoster(): Bitmap {
                return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply {
                    eraseColor(0xFF000000.toInt())
                }
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                val allowed = request.resources.filter {
                    it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID
                }.toTypedArray()
                if (allowed.isNotEmpty()) request.grant(allowed) else request.deny()
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                if (request != null && !request.isForMainFrame) {
                    val uri = request.url
                    if (uri != null) {
                        if (!isRawMode && shouldBlockNonEssentialResource(uri)) {
                            return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                        }
                        if (sniffingEnabled && !isRawMode) {
                            val reqUrl = uri.toString()
                            if (isSniffableStreamUrl(reqUrl)) {
                                trySniffStreamUrl(reqUrl, request.requestHeaders ?: emptyMap())
                            }
                        }
                    }
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString().orEmpty()
                return !(url.startsWith("http://", true) || url.startsWith("https://", true) || url == ABOUT_BLANK)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                val targetUrl = url.orEmpty()
                if (targetUrl != ABOUT_BLANK) {
                    callbacks.onLoadingStateChanged(activeSessionId, true)
                }
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                super.onPageCommitVisible(view, url)
                val targetUrl = url.orEmpty()
                if (targetUrl.isBlank() || targetUrl == ABOUT_BLANK) return
                val session = activeSessionId
                val generation = loadGeneration.get()
                runOnMainImmediate {
                    if (session != activeSessionId || generation != loadGeneration.get()) return@runOnMainImmediate
                    currentUrl = targetUrl
                    if (!isRawMode) {
                        runCatching { webView.evaluateJavascript(EARLY_CAPTURE_BOOTSTRAP_JS, null) }
                        injectAppropriateScripts(session, targetUrl)
                    }
                }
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
                    if (!isRawMode) {
                        runCatching { webView.evaluateJavascript(EARLY_CAPTURE_BOOTSTRAP_JS, null) }
                    }
                    injectAppropriateScripts(session, targetUrl)
                    if (isRawMode) notifyFirstFrameOnce(session)
                }
            }

            override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
                super.onReceivedHttpError(view, request, errorResponse)
                val status = errorResponse?.statusCode ?: return
                if (request?.isForMainFrame == true &&
                    status >= 400 &&
                    request.url?.toString().orEmpty() != ABOUT_BLANK &&
                    !isRawMode
                ) {
                    cancelPageTimeout()
                    callbacks.onStreamError(activeSessionId, "HTTP $status 网页不可用")
                }
            }

            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                handler?.cancel()
                if (!isRawMode && currentUrl.isNotBlank() && currentUrl != ABOUT_BLANK) {
                    cancelPageTimeout()
                    callbacks.onStreamError(activeSessionId, "网页证书异常")
                }
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true && request.url?.toString().orEmpty() != ABOUT_BLANK) {
                    cancelPageTimeout()
                    callbacks.onStreamError(activeSessionId, error?.description?.toString()?.ifBlank { null } ?: "网页加载失败")
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                cancelPageTimeout()
                callbacks.onStreamError(activeSessionId, "网页渲染进程异常，正在切线")
                return true
            }
        }
    }

    private fun observeScriptsHotReload() {
        scriptsObserverJob?.cancel()
        scriptsObserverJob = scope.launch {
            latestScripts = repository.getScriptsSnapshot()
            repository.scripts.collectLatest { updated ->
                val changed = latestScripts != updated
                latestScripts = updated
                if (changed && currentUrl.isNotBlank() && currentUrl != ABOUT_BLANK && !isRawMode && webView.visibility == View.VISIBLE) {
                    hotReloadScriptsOnCurrentPage()
                }
            }
        }
    }

    fun load(sessionId: Long, source: StreamSource, enableStreamSniffing: Boolean = true, ignoredUrls: Set<String> = emptySet()) {
        activeSessionId = sessionId
        val generation = loadGeneration.incrementAndGet()
        firstFrameNotifiedForSession = false
        sniffingEnabled = enableStreamSniffing && !isNonSniffablePage(source.url)
        ignoredSniffUrls = ignoredUrls.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        sniffEmittedForSession.set(false)
        reportedSniffUrls.clear()
        currentSource = source
        currentUrl = source.url
        runOnMainImmediate {
            if (sessionId != activeSessionId || generation != loadGeneration.get()) return@runOnMainImmediate
            cancelPageTimeout()
            if (isWebEnginePaused) {
                webView.onResume()
                webView.resumeTimers()
                isWebEnginePaused = false
            }
            // Keep alpha at 1f at all times so HWUI never creates an implicit saveLayer on WebView; the opaque loading curtain hides init frames cleanly.
            webView.alpha = 1f
            webView.visibility = View.VISIBLE
            updateWebViewFocusability()
            activeUserAgent = resolveUserAgent(source.userAgent)
            webView.settings.userAgentString = activeUserAgent
            callbacks.onLoadingStateChanged(sessionId, true)
            schedulePageTimeout(sessionId, generation)
            if (source.referer.isNotBlank()) webView.loadUrl(source.url, mapOf("Referer" to source.referer))
            else webView.loadUrl(source.url)
        }
    }

    fun setSniffingEnabled(enabled: Boolean) {
        sniffingEnabled = enabled
    }

    fun setIgnoredSniffUrls(urls: Set<String>) {
        ignoredSniffUrls = urls.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    fun trySniffStreamUrl(rawUrl: String, requestHeaders: Map<String, String> = emptyMap()): Boolean {
        if (!sniffingEnabled || isRawMode) return false
        val session = activeSessionId
        if (session == 0L) return false
        val generation = loadGeneration.get()
        val pageUrl = currentUrl
        if (pageUrl.isBlank() || pageUrl == ABOUT_BLANK || isNonSniffablePage(pageUrl)) return false

        val normalizedUrl = normalizeCandidateUrl(rawUrl)
        if (normalizedUrl.isBlank()) return false
        if (ignoredSniffUrls.contains(normalizedUrl)) return false
        if (!isSniffableStreamUrl(normalizedUrl)) return false
        if (!reportedSniffUrls.add(normalizedUrl)) return false
        if (!sniffEmittedForSession.compareAndSet(false, true)) return false

        val headers = LinkedHashMap(
            buildSniffedHeaders(
                requestHeaders = requestHeaders,
                pageUrl = pageUrl,
                fallbackUserAgent = activeUserAgent,
                fallbackReferer = currentSource?.referer.orEmpty()
            )
        )
        val hasCookie = headers.keys.any { it.equals("Cookie", true) }
        if (!hasCookie) {
            val cookie = runCatching {
                CookieManager.getInstance().getCookie(normalizedUrl)
                    ?: CookieManager.getInstance().getCookie(pageUrl)
            }.getOrNull()?.trim().orEmpty()
            if (cookie.isNotBlank()) {
                headers["Cookie"] = cookie
            }
        }

        mainHandler.post {
            if (session == activeSessionId && generation == loadGeneration.get() && sniffingEnabled && !isRawMode) {
                callbacks.onStreamUrlSniffed(session, normalizedUrl, headers)
            }
        }
        return true
    }

    fun setUserAgentMode(mode: UserAgentMode, reloadIfActive: Boolean = true) {
        if (userAgentMode == mode) return
        userAgentMode = mode
        runOnMainImmediate {
            activeUserAgent = resolveUserAgent(currentSource?.userAgent.orEmpty())
            webView.settings.userAgentString = activeUserAgent
            if (reloadIfActive && currentUrl.isNotBlank() && currentUrl != ABOUT_BLANK) webView.reload()
        }
    }

    fun getUserAgentMode(): UserAgentMode = userAgentMode

    fun setRawMode(enabled: Boolean, reloadCurrent: Boolean = true) {
        if (isRawMode == enabled) return
        isRawMode = enabled
        runOnMainImmediate {
            webView.alpha = 1f
            updateWebViewFocusability()
            if (enabled) {
                runCatching { webView.evaluateJavascript(RESTORE_VIEWPORT_AND_FLAT_CSS_JS, null) }
            }
            if (reloadCurrent && currentUrl.isNotBlank() && currentUrl != ABOUT_BLANK) webView.reload()
        }
    }

    fun isWebRenderCompatEnabled(): Boolean = webCompatRenderEnabled

    fun getWebRenderModeLabel(): String = if (webCompatRenderEnabled) WEB_RENDER_LABEL_COMPAT else WEB_RENDER_LABEL_STANDARD

    fun toggleWebRenderCompatMode(): String {
        webCompatRenderEnabled = !webCompatRenderEnabled
        prefs.edit().putBoolean(KEY_WEB_COMPAT_RENDER, webCompatRenderEnabled).apply()
        val label = getWebRenderModeLabel()
        runOnMainImmediate {
            applyWebLayerType()
            if (currentUrl.isNotBlank() && currentUrl != ABOUT_BLANK && webView.visibility == View.VISIBLE) {
                webView.reload()
            }
        }
        return label
    }

    private fun applyWebLayerType() {
        val layerType = if (webCompatRenderEnabled) View.LAYER_TYPE_SOFTWARE else View.LAYER_TYPE_NONE
        runCatching { webView.setLayerType(layerType, null) }
    }

    fun runWhenVisualFrameCommitted(onCommitted: () -> Unit) {
        runOnMainImmediate {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && webView.visibility == View.VISIBLE) {
                val fired = AtomicBoolean(false)
                val complete = Runnable {
                    if (fired.compareAndSet(false, true)) onCommitted()
                }
                mainHandler.postDelayed(complete, VISUAL_STATE_FALLBACK_MS)
                runCatching {
                    webView.postVisualStateCallback(
                        visualCallbackSeq.incrementAndGet(),
                        object : WebView.VisualStateCallback() {
                            override fun onComplete(requestId: Long) {
                                mainHandler.removeCallbacks(complete)
                                complete.run()
                            }
                        }
                    )
                }.onFailure {
                    mainHandler.removeCallbacks(complete)
                    complete.run()
                }
            } else {
                onCommitted()
            }
        }
    }

    fun setMuted(muted: Boolean) {
        runOnMainImmediate {
            val s = if (muted) "true" else "false"
            webView.evaluateJavascript("(function(){function f(d){if(!d)return;d.querySelectorAll('video,audio').forEach(function(m){m.muted=$s;if(!$s)m.volume=1.0;});d.querySelectorAll('iframe').forEach(function(r){try{f(r.contentDocument);}catch(e){}});}f(document);})();", null)
        }
    }

    fun setPaused(paused: Boolean) {
        runOnMainImmediate {
            val act = if (paused) "m.pause()" else "m.play()"
            webView.evaluateJavascript("(function(){function f(d){if(!d)return;d.querySelectorAll('video,audio').forEach(function(m){try{$act;}catch(e){}});d.querySelectorAll('iframe').forEach(function(r){try{f(r.contentDocument);}catch(e){}});}f(document);})();", null)
        }
    }

    fun setVideoObjectFit(cssObjectFit: String) {
        val safeFit = when (cssObjectFit.lowercase()) {
            "fill", "cover", "contain" -> cssObjectFit.lowercase()
            else -> "contain"
        }
        activeVideoObjectFit = safeFit
        runOnMainImmediate {
            if (currentUrl.isNotBlank() && currentUrl != ABOUT_BLANK && !isRawMode) {
                runCatching {
                    webView.evaluateJavascript(
                        "(function(){window.__TVAUTO_OBJECT_FIT__='$safeFit';document.querySelectorAll('video').forEach(function(v){if(v.style)v.style.setProperty('object-fit','$safeFit','important');});})();",
                        null
                    )
                }
            }
        }
    }

    fun refreshVideoLayout() {
        runOnMainImmediate {
            webView.requestLayout()
            if (currentUrl.isNotBlank() && currentUrl != ABOUT_BLANK && !isRawMode) {
                val fit = activeVideoObjectFit
                runCatching {
                    webView.evaluateJavascript(
                        "(function(){window.__TVAUTO_OBJECT_FIT__='$fit';document.querySelectorAll('video').forEach(function(v){if(v.getAttribute('data-tvauto-fs')==='1'&&v.style){v.style.setProperty('top','0','important');v.style.setProperty('left','0','important');v.style.setProperty('right','0','important');v.style.setProperty('bottom','0','important');v.style.setProperty('width','100%','important');v.style.setProperty('height','100%','important');v.style.setProperty('object-fit','$fit','important');}});})();",
                        null
                    )
                }
            }
        }
    }

    fun hardStop(pauseEngine: Boolean = true) {
        loadGeneration.incrementAndGet()
        firstFrameNotifiedForSession = false
        sniffEmittedForSession.set(false)
        reportedSniffUrls.clear()
        currentUrl = ""
        currentSource = null
        cancelPageTimeout()
        runOnMainImmediate {
            cancelPageTimeout()
            webView.alpha = 1f
            webView.visibility = View.GONE
            runCatching { webView.evaluateJavascript(STOP_ALL_MEDIA_JS, null) }
            runCatching { webView.stopLoading() }
            runCatching { webView.loadUrl(ABOUT_BLANK) }
            if (pauseEngine && !isWebEnginePaused) {
                runCatching { webView.onPause() }
                runCatching { webView.pauseTimers() }
                isWebEnginePaused = true
            }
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

    private fun hotReloadScriptsOnCurrentPage() {
        val session = activeSessionId
        val url = currentUrl
        if (url.isBlank() || url == ABOUT_BLANK) return
        webView.evaluateJavascript(RESET_SCRIPT_LOCKS_JS, null)
        injectAppropriateScripts(session, url)
    }

    private fun injectAppropriateScripts(sessionId: Long, url: String) {
        if (isRawMode) {
            runCatching { webView.evaluateJavascript(RESTORE_VIEWPORT_AND_FLAT_CSS_JS, null) }
            callbacks.onScriptEvaluated(sessionId, scriptName = null, rawMode = true)
            return
        }
        val fit = activeVideoObjectFit
        runCatching { webView.evaluateJavascript("window.__TVAUTO_OBJECT_FIT__='$fit';$VIEWPORT_AND_FLAT_CSS_BOOTSTRAP_JS", null) }
        val matched = findMatchingUserScripts(url, latestScripts)
        if (matched.isNotEmpty()) {
            for (s in matched) {
                webView.evaluateJavascript("(function(){try{${s.jsCode}}catch(e){console.error('TiviAuto UserScript error:',e);}})();", null)
            }
            callbacks.onScriptEvaluated(sessionId, matched.joinToString(", ") { it.name }, false)
        } else {
            webView.evaluateJavascript(UNIVERSAL_VIDEO_RESIZE_JS, null)
            callbacks.onScriptEvaluated(sessionId, "默认满屏播放", false)
        }
    }

    private fun findMatchingUserScripts(url: String, scripts: List<UserScript>): List<UserScript> {
        if (url.isBlank()) return emptyList()
        val host = runCatching { Uri.parse(url).host.orEmpty() }.getOrDefault("")
        return scripts.filter { s ->
            val p = s.matchPattern.trim()
            s.enabled && p.isNotEmpty() && when {
                p == "*" || url.equals(p, true) -> true
                host.isNotBlank() && (host.equals(p, true) || host.endsWith(".$p", true)) -> true
                p.contains('*') -> Regex(Regex.escape(p).replace("\\*", ".*"), RegexOption.IGNORE_CASE).containsMatchIn(url)
                else -> url.contains(p, true)
            }
        }
    }

    private fun resolveUserAgent(customUa: String): String = when {
        customUa.isNotBlank() -> customUa.trim()
        userAgentMode == UserAgentMode.DESKTOP -> DESKTOP_CHROME_UA
        else -> MOBILE_CHROME_UA
    }

    private fun updateWebViewFocusability() {
        webView.isFocusable = isRawMode
        webView.isFocusableInTouchMode = isRawMode
    }

    private fun schedulePageTimeout(sessionId: Long, generation: Long) {
        cancelPageTimeout()
        val runnable = Runnable {
            if (sessionId == activeSessionId && generation == loadGeneration.get() && !firstFrameNotifiedForSession && !isRawMode) {
                callbacks.onStreamError(sessionId, "网页视频加载超时")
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
        runOnMainImmediate { webView.alpha = 1f }
        callbacks.onLoadingStateChanged(sessionId, false)
        callbacks.onFirstFrameRendered(sessionId)
    }

    private fun runOnMainImmediate(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else mainHandler.post(action)
    }

    private inner class TiviJsBridge {
        @JavascriptInterface
        fun onVideoDetected() {
            val session = activeSessionId
            val generation = loadGeneration.get()
            mainHandler.post {
                if (session == activeSessionId && generation == loadGeneration.get()) notifyFirstFrameOnce(session)
            }
        }

        @JavascriptInterface
        fun onStreamSniffed(rawUrl: String?) {
            if (rawUrl.isNullOrBlank()) return
            trySniffStreamUrl(rawUrl, emptyMap())
        }
    }

    companion object {
        private const val PREFS_NAME = "tiviauto_player_prefs"
        private const val KEY_WEB_COMPAT_RENDER = "web_compat_software_layer"
        private const val VISUAL_STATE_FALLBACK_MS = 220L
        const val WEB_RENDER_LABEL_STANDARD = "网页渲染：标准"
        const val WEB_RENDER_LABEL_COMPAT = "网页渲染：防花屏"
        private const val ABOUT_BLANK = "about:blank"
        private const val JS_BRIDGE_NAME = "TiviAutoBridge"
        const val PAGE_LOAD_TIMEOUT_MS = 12_000L
        const val DESKTOP_CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        const val MOBILE_CHROME_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        private val STREAM_EXT_PATH_REGEX = Regex("""\.(m3u8|flv|mpd)$""", RegexOption.IGNORE_CASE)
        private val STREAM_EXT_QUERY_REGEX = Regex("""(?:^|&)(?:format|type|ext|output|stream_type)=(m3u8|flv|hls|mpd)(?:&|$)""", RegexOption.IGNORE_CASE)
        private val STATIC_NON_STREAM_EXTS = listOf(".ts", ".m4s", ".jpg", ".jpeg", ".png", ".gif", ".webp", ".svg", ".css", ".js", ".mjs", ".woff", ".woff2", ".ttf", ".ico", ".vtt", ".srt", ".json", ".xml", ".html", ".htm")
        private val PROTECTED_WEB_EXTS = listOf(".m3u8", ".ts", ".mp4", ".flv", ".mpd", ".js", ".mjs", ".css", ".json")
        private val NON_SNIFFABLE_HOSTS = listOf("youtube.com", "youtu.be", "googlevideo.com", "youtube-nocookie.com")
        private val AD_HOST_KEYWORDS = listOf(
            "doubleclick", "googlesyndication", "googleadservices", "google-analytics",
            "pagead", "adservice", "adserver", "adsystem", "adsrvr", "adnxs", "admob",
            "taboola", "outbrain", "moatads", "scorecardresearch", "criteo",
            "amazon-adsystem", "pos.baidu.com", "cpro.baidu.com", "tanx.com",
            "allyes.com", "mediav.com", "admaster.com.cn", "miaozhen.com", "cnzz.com", "51.la"
        )
        private val AD_OR_SEGMENT_PATH_REGEX = Regex("""(?:^|[/_\-.])(ads?|adv|advert|adserver|adservice|adsystem|adslot|adunit|adurl|preroll|midroll|postroll|commercial|guanggao|beacon|telemetry|tracking|tracker|vast|vpaid|splash|promo|stats?|log)(?:$|[/_\-.])""", RegexOption.IGNORE_CASE)

        private fun shouldBlockNonEssentialResource(uri: Uri): Boolean {
            val scheme = uri.scheme?.lowercase().orEmpty()
            if (scheme != "http" && scheme != "https") return false
            val path = uri.path?.lowercase().orEmpty()
            if (PROTECTED_WEB_EXTS.any { path.endsWith(it) }) return false
            val host = uri.host?.lowercase().orEmpty()
            if (host.isBlank()) return false
            return AD_HOST_KEYWORDS.any { host.contains(it) }
        }

        fun isNonSniffablePage(rawUrl: String): Boolean {
            val lower = rawUrl.trim().lowercase()
            return NON_SNIFFABLE_HOSTS.any { lower.contains(it) }
        }

        fun normalizeCandidateUrl(rawUrl: String): String {
            var s = rawUrl.trim()
                .replace("\\u0026", "&", ignoreCase = true)
                .replace("\\/", "/")
                .replace("&amp;", "&", ignoreCase = true)
            if (s.startsWith("//")) s = "https:$s"
            return s.trim('"', '\'', ' ', '\t', '\r', '\n')
        }

        fun isSniffableStreamUrl(rawUrl: String): Boolean {
            val normalized = normalizeCandidateUrl(rawUrl)
            val lower = normalized.lowercase()
            if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
            val withoutFragment = lower.substringBefore('#')
            val withoutQuery = withoutFragment.substringBefore('?')
            val query = withoutFragment.substringAfter('?', "")
            val afterScheme = withoutQuery.substringAfter("://", "")
            val host = afterScheme.substringBefore('/').substringBefore(':')
            val path = if (afterScheme.contains('/')) "/" + afterScheme.substringAfter('/') else "/"
            if (host.isBlank() ||
                NON_SNIFFABLE_HOSTS.any { host.contains(it) } ||
                AD_HOST_KEYWORDS.any { host.contains(it) } ||
                STATIC_NON_STREAM_EXTS.any { path.endsWith(it) }
            ) return false
            if (!STREAM_EXT_PATH_REGEX.containsMatchIn(path) && !STREAM_EXT_QUERY_REGEX.containsMatchIn(query)) return false
            if (AD_OR_SEGMENT_PATH_REGEX.containsMatchIn(path)) return false
            return listOf("ad_type=", "adslot=", "adunit=", "preroll", "midroll", "guanggao", "widevine", "drm=").none { query.contains(it) }
        }

        fun buildSniffedHeaders(
            requestHeaders: Map<String, String>,
            pageUrl: String,
            fallbackUserAgent: String,
            fallbackReferer: String
        ): Map<String, String> {
            val result = LinkedHashMap<String, String>()
            val ua = requestHeaders.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value?.trim().orEmpty()
            val ref = requestHeaders.entries.firstOrNull { it.key.equals("Referer", true) }?.value?.trim().orEmpty()
            val origin = requestHeaders.entries.firstOrNull { it.key.equals("Origin", true) }?.value?.trim().orEmpty()
            val cookie = requestHeaders.entries.firstOrNull { it.key.equals("Cookie", true) }?.value?.trim().orEmpty()
            result["User-Agent"] = ua.ifBlank { fallbackUserAgent.trim().ifBlank { DESKTOP_CHROME_UA } }
            val resolvedRef = ref.ifBlank {
                fallbackReferer.trim().ifBlank {
                    if (pageUrl.startsWith("http://", true) || pageUrl.startsWith("https://", true)) pageUrl else ""
                }
            }
            if (resolvedRef.isNotBlank()) result["Referer"] = resolvedRef
            if (origin.isNotBlank()) result["Origin"] = origin
            if (cookie.isNotBlank()) result["Cookie"] = cookie
            return result
        }

        private const val RESET_SCRIPT_LOCKS_JS =
            "window.__TIVIAUTO_RESIZE_ACTIVE__=false;window.__TIVIAUTO_INJECTED__=false;window.__TVAUTO_SITE_INJECTED__=false;" +
                "if(window.__TIVIAUTO_RESIZE_TIMER__){clearTimeout(window.__TIVIAUTO_RESIZE_TIMER__);clearInterval(window.__TIVIAUTO_RESIZE_TIMER__);window.__TIVIAUTO_RESIZE_TIMER__=null;}" +
                "if(window.__TVAUTO_SITE_TIMER__){clearTimeout(window.__TVAUTO_SITE_TIMER__);clearInterval(window.__TVAUTO_SITE_TIMER__);window.__TVAUTO_SITE_TIMER__=null;}" +
                "if(window.__TIVIAUTO_OBSERVER__){try{window.__TIVIAUTO_OBSERVER__.disconnect();}catch(e){}window.__TIVIAUTO_OBSERVER__=null;}"

        private const val VIEWPORT_AND_FLAT_CSS_BOOTSTRAP_JS =
            "(function(){" +
                "try{var vp=document.querySelector('meta[name=\"viewport\"]');" +
                "if(!vp){vp=document.createElement('meta');vp.name='viewport';vp.setAttribute('data-tvauto-created-vp','1');(document.head||document.documentElement).appendChild(vp);}" +
                "else if(!vp.hasAttribute('data-tvauto-orig-vp')){vp.setAttribute('data-tvauto-orig-vp',vp.getAttribute('content')||'');}" +
                "vp.setAttribute('content','width=device-width,initial-scale=1.0,maximum-scale=1.0,user-scalable=no');}catch(e){}" +
                "try{var sid='__tvauto_flat_video_style';if(!document.getElementById(sid)){" +
                "var st=document.createElement('style');st.id=sid;" +
                "st.textContent='html,body{margin:0!important;padding:0!important;width:100%!important;height:100%!important;overflow:hidden!important;background:#000!important;}video{box-sizing:border-box!important;border:0!important;outline:0!important;border-radius:0!important;clip-path:none!important;filter:none!important;-webkit-filter:none!important;backdrop-filter:none!important;-webkit-backdrop-filter:none!important;mix-blend-mode:normal!important;transition:none!important;animation:none!important;will-change:auto!important;image-rendering:auto!important;}';" +
                "(document.head||document.documentElement).appendChild(st);}}catch(e){}" +
                "})();"

        private const val RESTORE_VIEWPORT_AND_FLAT_CSS_JS =
            "(function(){" +
                "try{var st=document.getElementById('__tvauto_flat_video_style');if(st&&st.parentNode)st.parentNode.removeChild(st);}catch(e){}" +
                "try{var vp=document.querySelector('meta[name=\"viewport\"]');if(vp){" +
                "if(vp.getAttribute('data-tvauto-created-vp')==='1'&&vp.parentNode){vp.parentNode.removeChild(vp);}" +
                "else if(vp.hasAttribute('data-tvauto-orig-vp')){vp.setAttribute('content',vp.getAttribute('data-tvauto-orig-vp')||'');vp.removeAttribute('data-tvauto-orig-vp');}}}catch(e){}" +
                "})();"

        private val STOP_ALL_MEDIA_JS = "(function(){$RESET_SCRIPT_LOCKS_JS function s(d){if(!d)return;d.querySelectorAll('video,audio').forEach(function(m){try{m.muted=true;m.volume=0;m.pause();m.removeAttribute('src');m.load();}catch(e){}});d.querySelectorAll('iframe').forEach(function(f){try{s(f.contentDocument);}catch(e){}});}s(document);})();"

        // Early JS capture hook injected at page start & commit-visible to sniff fetch/XHR/media URLs & JSON configs before onPageFinished
        private val EARLY_CAPTURE_BOOTSTRAP_JS = """
            (function(){
                if(window.__TIVIAUTO_CAPTURE_HOOKED__)return;
                window.__TIVIAUTO_CAPTURE_HOOKED__=true;
                var STREAM_RE=/https?:\/\/[^\s"'<>\\]+\.(?:m3u8|flv|mpd)(?:\?[^\s"'<>\\]*)?/i;
                var ESC_RE=/https?:\\\/\\\/[^\s"'<>]+\.(?:m3u8|flv|mpd)(?:\?[^\s"'<>]*)?/i;
                function report(u){
                    if(!u||typeof u!=='string')return;
                    var clean=u.replace(/\\\//g,'/').replace(/\\u0026/gi,'&').trim();
                    if(/^https?:\/\//i.test(clean)&&/\.(m3u8|flv|mpd)(\?|#|$)|[?&](format|type|ext|output|stream_type)=(m3u8|flv|hls|mpd)/i.test(clean)){
                        try{if(window.$JS_BRIDGE_NAME&&typeof window.$JS_BRIDGE_NAME.onStreamSniffed==='function')window.$JS_BRIDGE_NAME.onStreamSniffed(clean);}catch(e){}
                    }
                }
                function scanText(txt){
                    if(!txt||typeof txt!=='string'||txt.length>200000)return;
                    var m=STREAM_RE.exec(txt);if(m&&m[0]){report(m[0]);return;}
                    var em=ESC_RE.exec(txt);if(em&&em[0])report(em[0]);
                }
                try{
                    if(window.fetch){
                        var origFetch=window.fetch;
                        window.fetch=function(input,init){
                            try{var u=typeof input==='string'?input:(input&&input.url);report(u);}catch(e){}
                            return origFetch.apply(this,arguments).then(function(resp){
                                try{
                                    var ct=(resp.headers&&resp.headers.get('content-type'))||'';
                                    if(ct.indexOf('json')>=0||ct.indexOf('mpegurl')>=0||ct.indexOf('text')>=0){
                                        resp.clone().text().then(scanText).catch(function(){});
                                    }
                                }catch(e){}
                                return resp;
                            });
                        };
                    }
                }catch(e){}
                try{
                    if(window.XMLHttpRequest){
                        var origOpen=XMLHttpRequest.prototype.open;
                        var origSend=XMLHttpRequest.prototype.send;
                        XMLHttpRequest.prototype.open=function(method,url){
                            try{this.__tvauto_url=url;report(url);}catch(e){}
                            return origOpen.apply(this,arguments);
                        };
                        XMLHttpRequest.prototype.send=function(){
                            try{
                                this.addEventListener('load',function(){
                                    try{if(this.responseType===''||this.responseType==='text')scanText(this.responseText);}catch(e){}
                                });
                            }catch(e){}
                            return origSend.apply(this,arguments);
                        };
                    }
                }catch(e){}
                try{
                    var desc=Object.getOwnPropertyDescriptor(HTMLMediaElement.prototype,'src');
                    if(desc&&desc.set){
                        Object.defineProperty(HTMLMediaElement.prototype,'src',{
                            configurable:true,
                            get:desc.get,
                            set:function(val){try{report(String(val));}catch(e){}return desc.set.call(this,val);}
                        });
                    }
                }catch(e){}
                try{
                    document.querySelectorAll('script:not([src])').forEach(function(sc){
                        if(sc.textContent&&sc.textContent.indexOf('m3u8')>=0)scanText(sc.textContent);
                    });
                }catch(e){}
            })();
        """.trimIndent()

        // High-frequency initial polling (120ms for first 3s, 400ms to 8s, then 800ms) + MutationObserver + stream reporting
        private val UNIVERSAL_VIDEO_RESIZE_JS = """
            (function(){
                if(window.__TIVIAUTO_INJECTED__||window.__TIVIAUTO_RESIZE_ACTIVE__)return;
                window.__TIVIAUTO_INJECTED__=true;window.__TIVIAUTO_RESIZE_ACTIVE__=true;
                var startTs=Date.now(),notified=false,stopped=false;
                var PLAY_BTNS=['.play-btn','.btn-play','.vjs-big-play-button','.prism-big-play-btn','.xgplayer-start','.dplayer-play-icon','.txp_btn_play','.cntv-play-btn','.ytp-large-play-button','[data-action="play"]','[aria-label*="播放"]','[aria-label*="Play" i]'];
                function stopTimer(){
                    stopped=true;
                    if(window.__TIVIAUTO_RESIZE_TIMER__){clearTimeout(window.__TIVIAUTO_RESIZE_TIMER__);window.__TIVIAUTO_RESIZE_TIMER__=null;}
                    if(window.__TIVIAUTO_OBSERVER__){try{window.__TIVIAUTO_OBSERVER__.disconnect();}catch(e){}window.__TIVIAUTO_OBSERVER__=null;}
                }
                function reportVideoSrc(v){
                    try{
                        var u=v.currentSrc||v.src||'';
                        if(!u){var s=v.querySelector('source[src]');if(s)u=s.getAttribute('src')||'';}
                        if(u&&/^https?:\/\//i.test(u)&&window.$JS_BRIDGE_NAME&&typeof window.$JS_BRIDGE_NAME.onStreamSniffed==='function'){
                            window.$JS_BRIDGE_NAME.onStreamSniffed(u);
                        }
                    }catch(e){}
                }
                function unmuteAndPlay(v){
                    try{
                        if(v.muted||v.volume<1.0){v.muted=false;v.volume=1.0;v.removeAttribute('muted');}
                        if(v.paused){
                            var p=v.play();
                            if(p&&typeof p.catch==='function'){
                                p.catch(function(){try{v.muted=true;var p2=v.play();if(p2&&typeof p2.catch==='function')p2.catch(function(){});}catch(e){}});
                            }
                        }
                    }catch(e){}
                }
                function notifyReady(v){
                    if(v)reportVideoSrc(v);
                    if(!notified){
                        notified=true;
                        stopTimer();
                        var emit=function(){
                            if(window.$JS_BRIDGE_NAME&&typeof window.$JS_BRIDGE_NAME.onVideoDetected==='function')window.$JS_BRIDGE_NAME.onVideoDetected();
                        };
                        if(v&&typeof v.requestVideoFrameCallback==='function'){
                            try{v.requestVideoFrameCallback(function(){setTimeout(emit,60);});}catch(e){setTimeout(emit,120);}
                            setTimeout(emit,650);
                        }else{
                            setTimeout(emit,120);
                        }
                    }
                    if(v)unmuteAndPlay(v);
                }
                function hasDecodedVideoFrame(v){
                    return v && v.readyState >= 2 && (v.videoWidth || 0) >= 64 && (v.videoHeight || 0) >= 64;
                }
                function findBestVideo(d,hostFrame){
                    var best=null;if(!d)return null;
                    d.querySelectorAll('video').forEach(function(v){
                        var r=v.getBoundingClientRect(),area=(r.width*r.height)||((v.videoWidth||0)*(v.videoHeight||0))||1;
                        if(!best||area>best.area)best={video:v,doc:d,frame:hostFrame,area:area};
                    });
                    d.querySelectorAll('iframe').forEach(function(f){
                        try{var idoc=f.contentDocument||(f.contentWindow&&f.contentWindow.document),found=findBestVideo(idoc,f);if(found&&(!best||found.area>best.area))best=found;}catch(e){}
                    });
                    return best;
                }
                function stretchCrossOriginIframe(d){
                    var frames=d.querySelectorAll('iframe[src*="youtube"],iframe[src*="youtu.be"],iframe[src*="live"],iframe[src*="player"],iframe[src*="video"],iframe[src*="embed"]');
                    for(var i=0;i<frames.length;i++){
                        var f=frames[i],src=(f.getAttribute('src')||'').toLowerCase();
                        if(src.indexOf('brochure')>=0||src.indexOf('banner')>=0)continue;
                        if(f.getAttribute('data-tvauto-fs')!=='1'&&f.style){
                            f.style.cssText='position:fixed!important;top:0!important;left:0!important;right:0!important;bottom:0!important;width:100%!important;height:100%!important;border:0!important;margin:0!important;padding:0!important;z-index:2147483647!important;background:#000!important;transform:none!important;filter:none!important;border-radius:0!important;';
                            clearOcclusion(f,d);
                            f.setAttribute('data-tvauto-fs','1');
                        }
                        notifyReady(null);
                        return true;
                    }
                    return false;
                }
                function clearOcclusion(node,d){
                    var win=(d&&d.defaultView)||window;
                    for(var el=node&&node.parentElement;el&&el!==d.body&&el!==d.documentElement;el=el.parentElement){
                        try{
                            if(!el.style)continue;
                            var cs=win.getComputedStyle?win.getComputedStyle(el):null;
                            if(!cs)continue;
                            if(cs.overflow&&cs.overflow!=='visible')el.style.setProperty('overflow','visible','important');
                            if(cs.transform&&cs.transform!=='none')el.style.setProperty('transform','none','important');
                            if(cs.clipPath&&cs.clipPath!=='none')el.style.setProperty('clip-path','none','important');
                            if(cs.filter&&cs.filter!=='none')el.style.setProperty('filter','none','important');
                            if(cs.backdropFilter&&cs.backdropFilter!=='none')el.style.setProperty('backdrop-filter','none','important');
                            if(cs.perspective&&cs.perspective!=='none')el.style.setProperty('perspective','none','important');
                            if(cs.contain&&cs.contain!=='none')el.style.setProperty('contain','none','important');
                            if(cs.willChange&&cs.willChange!=='auto')el.style.setProperty('will-change','auto','important');
                            if(cs.zIndex&&cs.zIndex!=='auto')el.style.setProperty('z-index','auto','important');
                        }catch(e){}
                    }
                }
                function forceFullscreenStyle(target){
                    var v=target.video,d=target.doc,f=target.frame;
                    var fit=window.__TVAUTO_OBJECT_FIT__||'contain';
                    if(v.getAttribute('data-tvauto-fs')!=='1'){
                        if(f&&f.style&&f.getAttribute('data-tvauto-fs')!=='1'){
                            f.style.cssText='position:fixed!important;top:0!important;left:0!important;right:0!important;bottom:0!important;width:100%!important;height:100%!important;border:0!important;margin:0!important;padding:0!important;z-index:2147483646!important;background:#000!important;transform:none!important;filter:none!important;';
                            f.setAttribute('data-tvauto-fs','1');
                        }
                        [d.documentElement,d.body].forEach(function(root){if(root&&root.style){root.style.setProperty('overflow','hidden','important');root.style.setProperty('background','#000','important');root.style.setProperty('margin','0','important');root.style.setProperty('padding','0','important');root.style.setProperty('width','100%','important');root.style.setProperty('height','100%','important');}});
                        v.style.cssText='position:fixed!important;top:0!important;left:0!important;right:0!important;bottom:0!important;width:100%!important;height:100%!important;max-width:100%!important;max-height:100%!important;margin:0!important;padding:0!important;box-sizing:border-box!important;border:0!important;outline:0!important;border-radius:0!important;clip-path:none!important;transform:none!important;filter:none!important;backdrop-filter:none!important;mix-blend-mode:normal!important;transition:none!important;animation:none!important;opacity:1!important;visibility:visible!important;display:block!important;object-fit:'+fit+'!important;z-index:2147483647!important;background:#000!important;will-change:auto!important;image-rendering:auto!important;';
                        clearOcclusion(v,d);v.setAttribute('data-tvauto-fs','1');
                    }
                }
                function applyFullscreen(target){
                    var v=target.video;
                    reportVideoSrc(v);
                    if(!v.getAttribute('data-tvauto-bound')){
                        v.setAttribute('data-tvauto-bound','1');v.setAttribute('playsinline','true');v.setAttribute('webkit-playsinline','true');v.setAttribute('disableRemotePlayback','true');
                        v.addEventListener('loadeddata',function(){if(hasDecodedVideoFrame(v)){forceFullscreenStyle(target);notifyReady(v);}});
                        v.addEventListener('playing',function(){if(hasDecodedVideoFrame(v)){forceFullscreenStyle(target);notifyReady(v);}});
                        v.addEventListener('canplay',function(){if(hasDecodedVideoFrame(v)){forceFullscreenStyle(target);notifyReady(v);}});
                        v.addEventListener('resize',function(){if(hasDecodedVideoFrame(v)){forceFullscreenStyle(target);notifyReady(v);}});
                    }
                    forceFullscreenStyle(target);
                    if(hasDecodedVideoFrame(v)){notifyReady(v);return true;}
                    if(v.paused){try{v.muted=true;var p=v.play();if(p&&typeof p.catch==='function')p.catch(function(){});}catch(e){}}
                    return false;
                }
                function tryClickPlay(d){
                    for(var i=0;i<PLAY_BTNS.length;i++){
                        var btn=d.querySelector(PLAY_BTNS[i]);
                        if(btn&&btn.offsetParent!==null){
                            var ts=parseInt(btn.getAttribute('data-tvauto-ts')||'0',10);
                            if(Date.now()-ts>2000){btn.setAttribute('data-tvauto-ts',String(Date.now()));try{btn.click();}catch(e){}}
                            return;
                        }
                    }
                }
                function scheduleNext(){
                    if(stopped)return;
                    var elapsed=Date.now()-startTs;
                    if(elapsed>=18000){stopTimer();return;}
                    var delay=elapsed<3000?120:(elapsed<8000?400:800);
                    window.__TIVIAUTO_RESIZE_TIMER__=setTimeout(tick,delay);
                }
                function tick(){
                    if(stopped)return;
                    var best=findBestVideo(document,null),ready=best?applyFullscreen(best):false;
                    if(!ready&&!best&&Date.now()-startTs>1500){
                        ready=stretchCrossOriginIframe(document);
                    }
                    if(!ready){
                        tryClickPlay(document);
                        scheduleNext();
                    }
                }
                try{
                    if(window.MutationObserver&&document.documentElement){
                        var obs=new MutationObserver(function(muts){
                            if(stopped)return;
                            for(var i=0;i<muts.length;i++){
                                var added=muts[i].addedNodes;
                                for(var j=0;j<added.length;j++){
                                    var n=added[j];
                                    if(n&&n.nodeType===1&&(n.tagName==='VIDEO'||n.tagName==='IFRAME'||(n.querySelector&&n.querySelector('video,iframe')))){
                                        tick();return;
                                    }
                                }
                            }
                        });
                        obs.observe(document.documentElement,{childList:true,subtree:true});
                        window.__TIVIAUTO_OBSERVER__=obs;
                    }
                }catch(e){}
                tick();
            })();
        """.trimIndent()
    }
}
