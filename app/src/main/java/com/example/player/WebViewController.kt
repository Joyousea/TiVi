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
import android.view.ViewGroup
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
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebViewRenderProcess
import androidx.webkit.WebViewRenderProcessClient
import com.example.data.Repository
import com.example.model.StreamSource
import com.example.model.UserScript
import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream
import java.util.Collections
import java.util.Locale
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
        fun onFirstFrameRenderedWithMetrics(sessionId: Long, ttffMs: Long) {
            onFirstFrameRendered(sessionId)
        }
        fun onStreamError(sessionId: Long, reason: String)
        fun onLoadingStateChanged(sessionId: Long, isLoading: Boolean)
        fun onScriptEvaluated(sessionId: Long, scriptName: String?, rawMode: Boolean)
        fun onStreamUrlSniffed(sessionId: Long, streamUrl: String, headers: Map<String, String> = emptyMap()) {}
    }

    enum class UserAgentMode { DESKTOP, MOBILE }
    enum class WebRenderMode(val label: String, val shortLabel: String, val layerType: Int) {
        NONE("网页渲染：直连无层", "网页：直连无层", View.LAYER_TYPE_NONE),
        HARDWARE("网页渲染：硬件层", "网页：硬件层", View.LAYER_TYPE_HARDWARE),
        SOFTWARE("网页渲染：软渲染", "网页：软渲染", View.LAYER_TYPE_SOFTWARE);

        fun next(): WebRenderMode = when (this) {
            NONE -> HARDWARE
            HARDWARE -> SOFTWARE
            SOFTWARE -> NONE
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs = webView.context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val scopeErrorHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e("WebViewController", "Uncaught coroutine error", throwable)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + scopeErrorHandler)
    private val loadGeneration = AtomicLong(0L)
    private val visualCallbackSeq = AtomicLong(0L)

    @Volatile private var activeSessionId: Long = 0L
    @Volatile private var currentUrl: String = ""
    @Volatile private var currentSource: StreamSource? = null
    @Volatile private var userAgentMode: UserAgentMode = UserAgentMode.DESKTOP
    @Volatile private var activeUserAgent: String = DESKTOP_CHROME_UA
    @Volatile var isRawMode: Boolean = false
        private set
    @Volatile private var webRenderMode: WebRenderMode = loadInitialWebRenderMode(prefs)
    @Volatile private var isWebEnginePaused: Boolean = false
    @Volatile private var isBlankAndIdle: Boolean = true
    @Volatile private var loadStartTimeMs: Long = 0L
    @Volatile private var firstFrameNotifiedForSession: Boolean = false
    @Volatile private var awaitingPageStart: Boolean = false
    @Volatile private var retriedYoutubeVideosFallbackForSession: Boolean = false
    @Volatile private var sniffingEnabled: Boolean = false
    @Volatile private var ignoredSniffUrls: Set<String> = emptySet()
    @Volatile private var activeVideoObjectFit: String = "contain"
    @Volatile private var activeYouTubeQuality: String = "hd720"
    @Volatile private var activeYouTubeQualityExplicit: Boolean = false
    @Volatile private var latestScripts: List<UserScript> = emptyList()
    @Volatile private var isEmbeddedHtmlMode: Boolean = false
    @Volatile private var systemDefaultUa: String = ""
    @Volatile private var isDestroyed: Boolean = false
    @Volatile var isRenderProcessDead: Boolean = false
        private set

    private val sniffEmittedForSession = AtomicBoolean(false)
    private val reportedSniffUrls: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
    private val blankVideoPosterBitmap: Bitmap by lazy {
        Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply {
            eraseColor(0xFF000000.toInt())
        }
    }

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
        webView.visibility = View.GONE
        webView.setBackgroundColor(Color.BLACK)
        webView.isHorizontalScrollBarEnabled = false
        webView.isVerticalScrollBarEnabled = false
        runCatching {
            CookieManager.getInstance().apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(webView, true)
            }
        }
        systemDefaultUa = runCatching { WebSettings.getDefaultUserAgent(webView.context) }.getOrDefault("")
        activeUserAgent = resolveUserAgent("")
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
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
            userAgentString = activeUserAgent
            if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                WebSettingsCompat.setAlgorithmicDarkeningAllowed(this, false)
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.SAFE_BROWSING_ENABLE)) {
                WebSettingsCompat.setSafeBrowsingEnabled(this, true)
            }
        }
        runCatching {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_VIEW_RENDERER_CLIENT_BASIC_USAGE)) {
                WebViewCompat.setWebViewRenderProcessClient(
                    webView,
                    object : WebViewRenderProcessClient() {
                        override fun onRenderProcessUnresponsive(view: WebView, renderer: WebViewRenderProcess?) {
                            if (isDestroyed || isRenderProcessDead) return
                            // Gracefully terminate hung renderer so we fail over instead of triggering ANR
                            val terminated = runCatching { renderer?.terminate() ?: false }.getOrDefault(false)
                            if (terminated) {
                                isRenderProcessDead = true
                                runOnMainImmediate {
                                    if (isDestroyed) return@runOnMainImmediate
                                    cancelPageTimeout()
                                    runCatching { webView.visibility = View.GONE }
                                    callbacks.onStreamError(activeSessionId, "网页渲染器无响应，正在切线")
                                }
                            }
                        }

                        override fun onRenderProcessResponsive(view: WebView, renderer: WebViewRenderProcess?) = Unit
                    }
                )
            }
        }
        runCatching { webView.addJavascriptInterface(TiviJsBridge(), JS_BRIDGE_NAME) }
        webView.webChromeClient = object : WebChromeClient() {
            override fun getDefaultVideoPoster(): Bitmap = this@WebViewController.blankVideoPosterBitmap

            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                runCatching {
                    val allowed = request.resources.filter {
                        it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID
                    }.toTypedArray()
                    if (allowed.isNotEmpty()) request.grant(allowed) else request.deny()
                }
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                return runCatching {
                    if (request != null && !request.isForMainFrame && !isDestroyed && !isRenderProcessDead) {
                        val uri = request.url
                        if (uri != null) {
                            if (!isRawMode && !isEmbeddedHtmlMode) {
                                val blockStatus = getBlockedResourceResponse(uri, currentUrl)
                                if (blockStatus != null) return@runCatching blockStatus
                            }
                            if (sniffingEnabled && !isRawMode) {
                                val reqUrl = uri.toString()
                                if (isSniffableStreamUrl(reqUrl)) {
                                    trySniffStreamUrl(reqUrl, request.requestHeaders ?: emptyMap())
                                }
                            }
                        }
                    }
                    super.shouldInterceptRequest(view, request)
                }.getOrElse { super.shouldInterceptRequest(view, request) }
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString().orEmpty()
                return !(url.startsWith("http://", true) || url.startsWith("https://", true) || url == ABOUT_BLANK)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (isDestroyed) return
                val targetUrl = url.orEmpty()
                if (targetUrl != ABOUT_BLANK) {
                    if (!isRawMode && YouTubeStreamResolver.isYouTubeSignInRedirect(targetUrl)) {
                        cancelPageTimeout()
                        callbacks.onStreamError(activeSessionId, "YouTube 需验证登录（当前网络受限）")
                        return
                    }
                    awaitingPageStart = false
                    callbacks.onLoadingStateChanged(activeSessionId, true)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (isDestroyed) return
                val targetUrl = url.orEmpty()
                if (targetUrl.isBlank() || targetUrl == ABOUT_BLANK) return
                if (awaitingPageStart && targetUrl != currentSource?.url) return
                val session = activeSessionId
                val generation = loadGeneration.get()
                runOnMainImmediate {
                    if (isDestroyed || session != activeSessionId || generation != loadGeneration.get()) return@runOnMainImmediate
                    currentUrl = targetUrl
                    if (YouTubeStreamResolver.isYouTubeUrl(targetUrl)) {
                        runCatching { CookieManager.getInstance().flush() }
                    }
                    if (!isEmbeddedHtmlMode) {
                        // Inject scripts only after page load completes (matches the proven no-artifact baseline; avoids racing player init).
                        injectAppropriateScripts(session, targetUrl)
                    }
                    if (isRawMode) notifyFirstFrameOnce(session)
                }
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (isDestroyed) return
                val targetUrl = url.orEmpty()
                if (isRawMode || isEmbeddedHtmlMode || targetUrl.isBlank() || targetUrl == ABOUT_BLANK) return
                val previous = currentUrl
                if (targetUrl == previous) return
                if (shouldReinjectOnHistoryChange(previous, targetUrl)) {
                    val session = activeSessionId
                    val generation = loadGeneration.get()
                    runOnMainImmediate {
                        if (isDestroyed || session != activeSessionId || generation != loadGeneration.get() || isRawMode) return@runOnMainImmediate
                        currentUrl = targetUrl
                        runCatching { view?.evaluateJavascript(RESET_SCRIPT_LOCKS_JS, null) }
                        injectAppropriateScripts(session, targetUrl)
                    }
                }
            }

            override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
                super.onReceivedHttpError(view, request, errorResponse)
                if (isDestroyed) return
                val status = errorResponse?.statusCode ?: return
                val failedUrl = request?.url?.toString().orEmpty()
                if (request?.isForMainFrame == true &&
                    activeSessionId != 0L &&
                    !firstFrameNotifiedForSession &&
                    status >= 400 &&
                    failedUrl != ABOUT_BLANK &&
                    !isRawMode &&
                    !(awaitingPageStart && failedUrl != currentSource?.url)
                ) {
                    if (status == 404 && !retriedYoutubeVideosFallbackForSession) {
                        val fallbackUrl = resolveYoutubeLiveFallbackUrl(failedUrl)
                        if (fallbackUrl != null) {
                            retriedYoutubeVideosFallbackForSession = true
                            currentUrl = fallbackUrl
                            runCatching { view?.loadUrl(fallbackUrl) }
                            return
                        }
                    }
                    cancelPageTimeout()
                    callbacks.onStreamError(activeSessionId, "HTTP $status 网页不可用")
                }
            }

            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                handler?.cancel()
                if (isDestroyed) return
                val currentHost = runCatching { Uri.parse(currentUrl).host?.lowercase(Locale.ROOT) }.getOrNull().orEmpty()
                val errorHost = runCatching { Uri.parse(error?.url.orEmpty()).host?.lowercase(Locale.ROOT) }.getOrNull().orEmpty()
                val isFirstPartySslError = errorHost.isEmpty() || (currentHost.isNotEmpty() && errorHost == currentHost)
                if (isFirstPartySslError &&
                    activeSessionId != 0L &&
                    !isRawMode &&
                    currentUrl.isNotBlank() &&
                    currentUrl != ABOUT_BLANK
                ) {
                    cancelPageTimeout()
                    callbacks.onStreamError(activeSessionId, "网页证书异常")
                }
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                super.onReceivedError(view, request, error)
                if (isDestroyed) return
                val failedUrl = request?.url?.toString().orEmpty()
                val errDesc = error?.description?.toString().orEmpty()
                if (request?.isForMainFrame == true &&
                    failedUrl != ABOUT_BLANK &&
                    !isAbortedNavigationError(errDesc) &&
                    !(awaitingPageStart && failedUrl != currentSource?.url)
                ) {
                    cancelPageTimeout()
                    callbacks.onStreamError(activeSessionId, errDesc.ifBlank { null } ?: "网页加载失败")
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                if (isDestroyed) return true
                isRenderProcessDead = true
                runOnMainImmediate {
                    if (isDestroyed) return@runOnMainImmediate
                    cancelPageTimeout()
                    runCatching { webView.visibility = View.GONE }
                    callbacks.onStreamError(activeSessionId, "网页渲染进程异常，正在切线")
                }
                return true
            }
        }
    }

    private fun observeScriptsHotReload() {
        scriptsObserverJob?.cancel()
        scriptsObserverJob = scope.launch {
            latestScripts = runCatching { repository.getScriptsSnapshot() }.getOrDefault(emptyList())
            repository.scripts.collectLatest { updated ->
                val changed = latestScripts != updated
                latestScripts = updated
                if (changed && !isDestroyed && !isRenderProcessDead &&
                    currentUrl.isNotBlank() && currentUrl != ABOUT_BLANK && !isRawMode &&
                    runCatching { webView.visibility == View.VISIBLE }.getOrDefault(false)
                ) {
                    hotReloadScriptsOnCurrentPage()
                }
            }
        }
    }

    fun load(
        sessionId: Long,
        source: StreamSource,
        enableStreamSniffing: Boolean = false,
        ignoredUrls: Set<String> = emptySet(),
        preferredUaMode: UserAgentMode? = null
    ) {
        if (isDestroyed) return
        if (isRenderProcessDead) {
            callbacks.onStreamError(sessionId, "网页渲染进程已失效，请切线或重启")
            return
        }
        activeSessionId = sessionId
        val generation = loadGeneration.incrementAndGet()
        isBlankAndIdle = false
        isEmbeddedHtmlMode = false
        loadStartTimeMs = System.currentTimeMillis()
        firstFrameNotifiedForSession = false
        awaitingPageStart = true
        retriedYoutubeVideosFallbackForSession = false
        sniffingEnabled = enableStreamSniffing && !isNonSniffablePage(source.url)
        ignoredSniffUrls = ignoredUrls.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        sniffEmittedForSession.set(false)
        reportedSniffUrls.clear()
        currentSource = source
        currentUrl = source.url
        if (preferredUaMode != null) {
            userAgentMode = preferredUaMode
        }
        runOnMainImmediate {
            if (isDestroyed || sessionId != activeSessionId || generation != loadGeneration.get()) return@runOnMainImmediate
            cancelPageTimeout()
            if (isWebEnginePaused) {
                runCatching { webView.onResume() }
                isWebEnginePaused = false
            }
            // Keep alpha at 1f at all times so HWUI never creates an implicit saveLayer on WebView; the opaque loading curtain hides init frames cleanly.
            runCatching {
                webView.alpha = 1f
                webView.visibility = View.VISIBLE
                webView.requestLayout()
                updateWebViewFocusability()
                activeUserAgent = resolveUserAgent(source.userAgent)
                webView.settings.userAgentString = activeUserAgent
                callbacks.onLoadingStateChanged(sessionId, true)
                schedulePageTimeout(sessionId, generation)
                val isSameHostYoutube = source.referer.contains("youtube.com", true) &&
                    (source.url.contains("://www.youtube.com/", true) || source.url.contains("://m.youtube.com/", true))
                if (source.referer.isNotBlank() && !isSameHostYoutube) {
                    webView.loadUrl(source.url, mapOf("Referer" to source.referer))
                } else {
                    webView.loadUrl(source.url)
                }
            }.onFailure { err ->
                Log.e("WebViewController", "WebView load failed", err)
                cancelPageTimeout()
                callbacks.onStreamError(sessionId, "网页组件异常：${err.message?.take(48) ?: "加载失败"}")
            }
        }
    }

    /**
     * Loads a self-contained HTML wrapper (e.g. youtube-nocookie.com iframe embed) using
     * loadDataWithBaseURL so Chromium sends a valid Referer and never throws Error 153.
     */
    fun loadHtmlWithBaseUrl(
        sessionId: Long,
        baseUrl: String,
        html: String,
        source: StreamSource,
        preferredUaMode: UserAgentMode = UserAgentMode.MOBILE
    ) {
        if (isDestroyed) return
        if (isRenderProcessDead) {
            callbacks.onStreamError(sessionId, "网页渲染进程已失效，请切线或重启")
            return
        }
        activeSessionId = sessionId
        val generation = loadGeneration.incrementAndGet()
        isBlankAndIdle = false
        isEmbeddedHtmlMode = true
        loadStartTimeMs = System.currentTimeMillis()
        firstFrameNotifiedForSession = false
        awaitingPageStart = false
        retriedYoutubeVideosFallbackForSession = false
        sniffingEnabled = false
        sniffEmittedForSession.set(false)
        reportedSniffUrls.clear()
        currentSource = source
        currentUrl = baseUrl
        userAgentMode = preferredUaMode
        runOnMainImmediate {
            if (isDestroyed || sessionId != activeSessionId || generation != loadGeneration.get()) return@runOnMainImmediate
            cancelPageTimeout()
            if (isWebEnginePaused) {
                runCatching { webView.onResume() }
                isWebEnginePaused = false
            }
            runCatching {
                webView.alpha = 1f
                webView.visibility = View.VISIBLE
                webView.requestLayout()
                updateWebViewFocusability()
                activeUserAgent = resolveUserAgent(source.userAgent)
                webView.settings.userAgentString = activeUserAgent
                callbacks.onLoadingStateChanged(sessionId, true)
                schedulePageTimeout(sessionId, generation)
                webView.loadDataWithBaseURL(baseUrl, html, "text/html", "utf-8", null)
            }.onFailure { err ->
                Log.e("WebViewController", "WebView loadHtmlWithBaseUrl failed", err)
                cancelPageTimeout()
                callbacks.onStreamError(sessionId, "网页嵌入异常：${err.message?.take(48) ?: "加载失败"}")
            }
        }
    }

    fun hasYouTubeLoginCookie(): Boolean = runCatching {
        val cookie = CookieManager.getInstance().getCookie("https://www.youtube.com").orEmpty()
        !YouTubeStreamResolver.extractSapisidFromCookie(cookie).isNullOrBlank()
    }.getOrDefault(false)

    fun flushCookies() {
        runCatching { CookieManager.getInstance().flush() }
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
        if (isDestroyed || isRenderProcessDead) return
        runOnMainImmediate {
            if (isDestroyed || isRenderProcessDead) return@runOnMainImmediate
            activeUserAgent = resolveUserAgent(currentSource?.userAgent.orEmpty())
            runCatching { webView.settings.userAgentString = activeUserAgent }
            if (reloadIfActive && currentUrl.isNotBlank() && currentUrl != ABOUT_BLANK) {
                runCatching { webView.reload() }
            }
        }
    }

    fun getUserAgentMode(): UserAgentMode = userAgentMode

    fun setRawMode(enabled: Boolean, reloadCurrent: Boolean = true) {
        if (isRawMode == enabled) return
        isRawMode = enabled
        if (isDestroyed || isRenderProcessDead) return
        runOnMainImmediate {
            if (isDestroyed || isRenderProcessDead) return@runOnMainImmediate
            if (!enabled) runCatching { CookieManager.getInstance().flush() }
            runCatching { webView.alpha = 1f }
            updateWebViewFocusability()
            if (reloadCurrent && currentUrl.isNotBlank() && currentUrl != ABOUT_BLANK) {
                runCatching { webView.reload() }
            }
        }
    }

    fun isWebRenderCompatEnabled(): Boolean = webRenderMode == WebRenderMode.SOFTWARE

    fun getWebRenderModeLabel(): String = webRenderMode.label

    fun getShortWebRenderModeLabel(): String = webRenderMode.shortLabel

    fun cycleWebRenderMode(): String {
        webRenderMode = webRenderMode.next()
        prefs.edit().putString(KEY_WEB_RENDER_MODE, webRenderMode.name).apply()
        val label = webRenderMode.label
        if (isDestroyed || isRenderProcessDead) return label
        runOnMainImmediate {
            if (isDestroyed || isRenderProcessDead) return@runOnMainImmediate
            applyWebLayerType()
            if (currentUrl.isNotBlank() && currentUrl != ABOUT_BLANK && webView.visibility == View.VISIBLE) {
                runCatching { webView.reload() }
            }
        }
        return label
    }

    private fun applyWebLayerType() {
        runCatching { webView.setLayerType(webRenderMode.layerType, null) }
    }

    fun getWebViewVersionName(): String? = runCatching {
        WebViewCompat.getCurrentWebViewPackage(webView.context)?.versionName
    }.getOrNull()

    fun runWhenVisualFrameCommitted(onCommitted: () -> Unit) {
        runOnMainImmediate {
            if (webView.visibility == View.VISIBLE &&
                !isRenderProcessDead &&
                WebViewFeature.isFeatureSupported(WebViewFeature.VISUAL_STATE_CALLBACK)
            ) {
                val fired = AtomicBoolean(false)
                val complete = Runnable {
                    if (fired.compareAndSet(false, true)) onCommitted()
                }
                mainHandler.postDelayed(complete, VISUAL_STATE_FALLBACK_MS)
                runCatching {
                    WebViewCompat.postVisualStateCallback(
                        webView,
                        visualCallbackSeq.incrementAndGet(),
                        object : WebViewCompat.VisualStateCallback {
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
        if (isDestroyed || isRenderProcessDead) return
        runOnMainImmediate {
            if (isDestroyed || isRenderProcessDead) return@runOnMainImmediate
            val s = if (muted) "true" else "false"
            runCatching {
                webView.evaluateJavascript("(function(){function f(d){if(!d)return;d.querySelectorAll('video,audio').forEach(function(m){m.muted=$s;if(!$s)m.volume=1.0;});d.querySelectorAll('iframe').forEach(function(r){try{f(r.contentDocument);}catch(e){}});}f(document);})();", null)
            }
        }
    }

    fun setPaused(paused: Boolean) {
        if (isDestroyed || isRenderProcessDead) return
        runOnMainImmediate {
            if (isDestroyed || isRenderProcessDead) return@runOnMainImmediate
            val flag = if (paused) "true" else "false"
            val act = if (paused) "m.pause()" else "m.play()"
            runCatching {
                webView.evaluateJavascript("(function(){window.__TVAUTO_USER_PAUSED__=$flag;function f(d){if(!d)return;d.querySelectorAll('video,audio').forEach(function(m){try{$act;}catch(e){}});d.querySelectorAll('iframe').forEach(function(r){try{f(r.contentDocument);}catch(e){}});}f(document);})();", null)
            }
        }
    }

    fun setVideoObjectFit(cssObjectFit: String) {
        val safeFit = when (cssObjectFit.lowercase()) {
            "fill", "cover", "contain" -> cssObjectFit.lowercase()
            else -> "contain"
        }
        activeVideoObjectFit = safeFit
        if (isDestroyed || isRenderProcessDead) return
        runOnMainImmediate {
            if (isDestroyed || isRenderProcessDead) return@runOnMainImmediate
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

    /** Updates desired YouTube quality (e.g. hd720, hd1080, large, medium) and applies live if playing. */
    fun setYouTubeQuality(ytQuality: String, isExplicit: Boolean) {
        val safeQ = when (ytQuality.lowercase()) {
            "hd1080", "hd720", "large", "medium", "small" -> ytQuality.lowercase()
            else -> "hd720"
        }
        activeYouTubeQuality = safeQ
        activeYouTubeQualityExplicit = isExplicit
        if (isDestroyed || isRenderProcessDead) return
        runOnMainImmediate {
            if (isDestroyed || isRenderProcessDead) return@runOnMainImmediate
            if (currentUrl.isNotBlank() && currentUrl != ABOUT_BLANK && !isRawMode &&
                YouTubeStreamResolver.isYouTubeUrl(currentUrl)
            ) {
                val explicitJs = if (isExplicit) "true" else "false"
                val js = "(function(){window.__TVAUTO_YT_QUALITY__='$safeQ';window.__TVAUTO_YT_QUALITY_EXPLICIT__=$explicitJs;" +
                    "try{var mp=document.getElementById('movie_player');if(mp){" +
                    "if(typeof mp.setPlaybackQualityRange==='function'){mp.setPlaybackQualityRange($explicitJs?'$safeQ':'medium','$safeQ');}" +
                    "if(typeof mp.setPlaybackQuality==='function'){mp.setPlaybackQuality('$safeQ');}" +
                    "}}catch(e){}})();"
                runCatching { webView.evaluateJavascript(js, null) }
            }
        }
    }

    fun refreshVideoLayout() {
        if (isDestroyed || isRenderProcessDead) return
        runOnMainImmediate {
            if (isDestroyed || isRenderProcessDead) return@runOnMainImmediate
            runCatching { webView.requestLayout() }
            if (currentUrl.isNotBlank() && currentUrl != ABOUT_BLANK && !isRawMode) {
                val fit = activeVideoObjectFit
                runCatching {
                    webView.evaluateJavascript(
                        "(function(){window.__TVAUTO_OBJECT_FIT__='$fit';" +
                            "document.querySelectorAll('video').forEach(function(v){" +
                            "if(v.style){" +
                            "v.style.setProperty('position','fixed','important');" +
                            "v.style.setProperty('top','0','important');" +
                            "v.style.setProperty('left','0','important');" +
                            "v.style.setProperty('right','0','important');" +
                            "v.style.setProperty('bottom','0','important');" +
                            "v.style.setProperty('width','100vw','important');" +
                            "v.style.setProperty('height','100vh','important');" +
                            "v.style.setProperty('max-width','100vw','important');" +
                            "v.style.setProperty('max-height','100vh','important');" +
                            "v.style.setProperty('min-width','100vw','important');" +
                            "v.style.setProperty('min-height','100vh','important');" +
                            "v.style.setProperty('margin','0','important');" +
                            "v.style.setProperty('padding','0','important');" +
                            "v.style.setProperty('transform','translateZ(0)','important');" +
                            "v.style.setProperty('background','transparent','important');" +
                            "v.style.setProperty('object-fit','$fit','important');" +
                            "}" +
                            "for(var el=v.parentElement;el&&el!==document.body&&el!==document.documentElement;el=el.parentElement){" +
                            "try{if(!el.style)continue;" +
                            "el.style.setProperty('overflow','visible','important');" +
                            "el.style.setProperty('transform','none','important');" +
                            "el.style.setProperty('contain','none','important');" +
                            "el.style.setProperty('perspective','none','important');" +
                            "el.style.setProperty('will-change','auto','important');" +
                            "el.style.setProperty('filter','none','important');" +
                            "el.style.setProperty('clip-path','none','important');" +
                            "el.style.setProperty('max-height','none','important');" +
                            "el.style.setProperty('max-width','none','important');" +
                            "}catch(e){}}" +
                            "});})();",
                        null
                    )
                }
            }
        }
    }

    fun hardStop(pauseEngine: Boolean = true, clearBlank: Boolean = true) {
        if (isDestroyed) return
        val wasAlreadyIdle = isBlankAndIdle && (!pauseEngine || isWebEnginePaused)
        loadGeneration.incrementAndGet()
        firstFrameNotifiedForSession = false
        awaitingPageStart = false
        isEmbeddedHtmlMode = false
        retriedYoutubeVideosFallbackForSession = false
        sniffEmittedForSession.set(false)
        reportedSniffUrls.clear()
        currentUrl = ""
        currentSource = null
        loadStartTimeMs = 0L
        cancelPageTimeout()
        if (wasAlreadyIdle) {
            if (clearBlank && webView.visibility != View.GONE) {
                runOnMainImmediate { webView.visibility = View.GONE }
            }
            return
        }
        runOnMainImmediate {
            if (isDestroyed) return@runOnMainImmediate
            cancelPageTimeout()
            runCatching { webView.alpha = 1f }
            if (clearBlank) runCatching { webView.visibility = View.GONE }
            if (isRenderProcessDead) {
                if (clearBlank) isBlankAndIdle = true
                return@runOnMainImmediate
            }
            runCatching { webView.evaluateJavascript(STOP_ALL_MEDIA_JS, null) }
            runCatching { webView.stopLoading() }
            if (clearBlank) {
                runCatching { webView.loadUrl(ABOUT_BLANK) }
                isBlankAndIdle = true
            }
            if (pauseEngine && !isWebEnginePaused) {
                // Only pause THIS WebView; never call pauseTimers(), which freezes all WebView JS timers process-wide.
                runCatching { webView.onPause() }
                isWebEnginePaused = true
            }
        }
    }

    fun destroy() {
        if (isDestroyed) return
        isDestroyed = true
        loadGeneration.incrementAndGet()
        activeSessionId = 0L
        cancelPageTimeout()
        mainHandler.removeCallbacksAndMessages(null)
        scriptsObserverJob?.cancel()
        scope.cancel()
        val cleanup = {
            if (!isRenderProcessDead) {
                runCatching { webView.evaluateJavascript(STOP_ALL_MEDIA_JS, null) }
                runCatching { webView.stopLoading() }
                runCatching { webView.onPause() }
            }
            runCatching { webView.removeJavascriptInterface(JS_BRIDGE_NAME) }
            runCatching { (webView.parent as? ViewGroup)?.removeView(webView) }
            runCatching { webView.destroy() }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) cleanup() else mainHandler.post { cleanup() }
    }

    private fun hotReloadScriptsOnCurrentPage() {
        if (isDestroyed || isRenderProcessDead) return
        val session = activeSessionId
        val url = currentUrl
        if (url.isBlank() || url == ABOUT_BLANK) return
        runCatching { webView.evaluateJavascript(RESET_SCRIPT_LOCKS_JS, null) }
        injectAppropriateScripts(session, url)
    }

    private fun injectAppropriateScripts(sessionId: Long, url: String) {
        if (isDestroyed || isRenderProcessDead) return
        if (isRawMode) {
            callbacks.onScriptEvaluated(sessionId, scriptName = null, rawMode = true)
            return
        }
        val fit = activeVideoObjectFit
        val ytQ = activeYouTubeQuality
        val ytExplicit = if (activeYouTubeQualityExplicit) "true" else "false"
        runCatching {
            webView.evaluateJavascript(
                "window.__TVAUTO_OBJECT_FIT__='$fit';window.__TVAUTO_YT_QUALITY__='$ytQ';window.__TVAUTO_YT_QUALITY_EXPLICIT__=$ytExplicit;",
                null
            )
        }
        val matched = findMatchingUserScripts(url, latestScripts)
        if (matched.isNotEmpty()) {
            for (s in matched) {
                runCatching {
                    webView.evaluateJavascript("(function(){try{${s.jsCode}}catch(e){console.error('TiviAuto UserScript error:',e);}})();", null)
                }
            }
            if (!YouTubeStreamResolver.isYouTubeUrl(url)) {
                runCatching { webView.evaluateJavascript(VIDEO_ERROR_WATCHDOG_JS, null) }
            }
            callbacks.onScriptEvaluated(sessionId, matched.joinToString(", ") { it.name }, false)
        } else {
            runCatching { webView.evaluateJavascript(UNIVERSAL_VIDEO_RESIZE_JS, null) }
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
                p.contains('*') -> runCatching {
                    Regex(Regex.escape(p).replace("\\*", ".*"), RegexOption.IGNORE_CASE).containsMatchIn(url)
                }.getOrDefault(false)
                else -> url.contains(p, true)
            }
        }
    }

    private fun resolveUserAgent(customUa: String): String = when {
        customUa.isNotBlank() -> customUa.trim()
        userAgentMode == UserAgentMode.DESKTOP -> alignDesktopUserAgent(systemDefaultUa)
        else -> alignMobileUserAgent(systemDefaultUa)
    }

    private fun updateWebViewFocusability() {
        webView.isFocusable = isRawMode
        webView.isFocusableInTouchMode = isRawMode
    }

    private fun schedulePageTimeout(sessionId: Long, generation: Long) {
        cancelPageTimeout()
        val timeoutMs = if (YouTubeStreamResolver.isYouTubeUrl(currentUrl)) {
            YOUTUBE_PAGE_LOAD_TIMEOUT_MS
        } else {
            PAGE_LOAD_TIMEOUT_MS
        }
        val runnable = Runnable {
            if (sessionId == activeSessionId && generation == loadGeneration.get() && !firstFrameNotifiedForSession && !isRawMode) {
                callbacks.onStreamError(sessionId, "网页视频加载超时")
            }
        }
        pageTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, timeoutMs)
    }

    private fun cancelPageTimeout() {
        pageTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        pageTimeoutRunnable = null
    }

    private fun notifyFirstFrameOnce(sessionId: Long) {
        if (sessionId != activeSessionId || firstFrameNotifiedForSession) return
        firstFrameNotifiedForSession = true
        val ttffMs = if (loadStartTimeMs > 0L) {
            (System.currentTimeMillis() - loadStartTimeMs).coerceAtLeast(1L)
        } else {
            0L
        }
        cancelPageTimeout()
        runOnMainImmediate { webView.alpha = 1f }
        callbacks.onLoadingStateChanged(sessionId, false)
        callbacks.onFirstFrameRenderedWithMetrics(sessionId, ttffMs)
    }

    private fun runOnMainImmediate(action: () -> Unit) {
        if (isDestroyed) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (!isDestroyed) action()
        } else {
            mainHandler.post { if (!isDestroyed) action() }
        }
    }

    private inner class TiviJsBridge {
        @JavascriptInterface
        fun onVideoDetected() {
            if (isDestroyed) return
            val session = activeSessionId
            val generation = loadGeneration.get()
            mainHandler.post {
                if (!isDestroyed && session == activeSessionId && generation == loadGeneration.get()) notifyFirstFrameOnce(session)
            }
        }

        @JavascriptInterface
        fun onStreamSniffed(rawUrl: String?) {
            if (isDestroyed || rawUrl.isNullOrBlank()) return
            trySniffStreamUrl(rawUrl, emptyMap())
        }

        @JavascriptInterface
        fun onStreamError(reason: String?) {
            if (isDestroyed) return
            val session = activeSessionId
            val generation = loadGeneration.get()
            val msg = reason?.trim()?.takeIf { it.isNotBlank() } ?: "网页视频不可用"
            mainHandler.post {
                if (!isDestroyed && session == activeSessionId && generation == loadGeneration.get() && !firstFrameNotifiedForSession && !isRawMode) {
                    cancelPageTimeout()
                    callbacks.onStreamError(session, msg)
                }
            }
        }

        @JavascriptInterface
        fun onPlaybackStalled(reason: String?) {
            if (isDestroyed) return
            val session = activeSessionId
            val generation = loadGeneration.get()
            val msg = reason?.trim()?.takeIf { it.isNotBlank() } ?: "画面卡顿，正在切换线路"
            mainHandler.post {
                if (!isDestroyed && session == activeSessionId && generation == loadGeneration.get() && !isRawMode) {
                    cancelPageTimeout()
                    callbacks.onStreamError(session, msg)
                }
            }
        }
    }

    companion object {
        private const val PREFS_NAME = "tiviauto_player_prefs"
        private const val KEY_WEB_RENDER_MODE = "web_render_layer_mode_v2"
        private const val VISUAL_STATE_FALLBACK_MS = 150L
        private const val ABOUT_BLANK = "about:blank"

        private fun loadInitialWebRenderMode(prefs: android.content.SharedPreferences): WebRenderMode {
            val saved = prefs.getString(KEY_WEB_RENDER_MODE, null)
            // Default to LAYER_TYPE_NONE so Chromium composites video directly with zero extra HWUI FBO copy (eliminates stutter & 花屏)
            return WebRenderMode.values().firstOrNull { it.name == saved } ?: WebRenderMode.NONE
        }
        private const val JS_BRIDGE_NAME = "TiviAutoBridge"
        const val PAGE_LOAD_TIMEOUT_MS = 10_500L
        const val YOUTUBE_PAGE_LOAD_TIMEOUT_MS = 14_000L
        const val DESKTOP_CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        const val MOBILE_CHROME_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        private val CHROME_VERSION_REGEX = Regex("""Chrome/(\d+(?:\.\d+){0,3})""")

        /**
         * Strips Android WebView markers ("; wv" and "Version/x.x ") from the real system UA
         * so User-Agent matches Chromium's real Sec-CH-UA client hints on physical devices.
         */
        fun alignMobileUserAgent(systemUa: String): String {
            val raw = systemUa.trim()
            if (raw.isBlank() || !raw.contains("Chrome/", ignoreCase = true)) {
                return MOBILE_CHROME_UA
            }
            return raw
                .replace("; wv", "")
                .replace(Regex("""\sVersion/\d+(?:\.\d+)*"""), "")
                .replace(Regex("""\s{2,}"""), " ")
                .trim()
        }

        /**
         * Keeps the real device Chromium major version inside the desktop UA so YouTube's
         * Sec-CH-UA / JS-engine checks don't flag a mismatched hardcoded browser version.
         */
        fun alignDesktopUserAgent(systemUa: String): String {
            val version = CHROME_VERSION_REGEX.find(systemUa)?.groupValues?.getOrNull(1)
            if (version.isNullOrBlank()) return DESKTOP_CHROME_UA
            val major = version.substringBefore('.')
            return "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$major.0.0.0 Safari/537.36"
        }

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
            "allyes.com", "mediav.com", "admaster.com.cn", "miaozhen.com", "cnzz.com", "51.la",
            "popin.cc", "dable.io", "innity.com", "onead.com.tw", "clickforce.com.tw",
            "holmesmind.com", "avivid.ai", "likr.com.tw", "bridgewell.com",
            "hotjar.com", "clarity.ms"
        )
        private val AD_OR_SEGMENT_PATH_REGEX = Regex("""(?:^|[/_\-.])(ads?|adv|advert|adserver|adservice|adsystem|adslot|adunit|adurl|preroll|midroll|postroll|commercial|guanggao|beacon|telemetry|tracking|tracker|vast|vpaid|splash|promo|stats?|log)(?:$|[/_\-.])""", RegexOption.IGNORE_CASE)

        private fun getBlockedResourceResponse(uri: Uri, activePageUrl: String = ""): WebResourceResponse? {
            val scheme = uri.scheme?.lowercase().orEmpty()
            if (scheme != "http" && scheme != "https") return null
            val path = uri.path?.lowercase().orEmpty()
            if (PROTECTED_WEB_EXTS.any { path.endsWith(it) }) return null
            val host = uri.host?.lowercase().orEmpty()
            if (host.isBlank()) return null
            if (isYoutubeBloatPath(host, path)) {
                // Return safe empty 200 response; Chromium WebView can stall/error on 204 responses carrying an InputStream
                return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
            }
            if (shouldBlockAdHost(activePageUrl, host)) {
                return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
            }
            return null
        }

        /** Never block Google ad/measurement domains inside YouTube pages so anti-bot checks stay clean. */
        fun shouldBlockAdHost(activePageUrl: String, host: String): Boolean {
            if (activePageUrl.isNotBlank() && YouTubeStreamResolver.isYouTubeUrl(activePageUrl)) {
                return false
            }
            val lowerHost = host.lowercase()
            return AD_HOST_KEYWORDS.any { lowerHost.contains(it) }
        }

        fun isAbortedNavigationError(description: String): Boolean {
            return description.contains("ERR_ABORTED", ignoreCase = true)
        }

        fun isYoutubeBloatPath(host: String, path: String): Boolean {
            val lowerHost = host.lowercase()
            val lowerPath = path.lowercase()
            val isYtHost = lowerHost.contains("youtube.com") || lowerHost.contains("youtube-nocookie.com")
            return isYtHost && YOUTUBE_BLOAT_PATHS.any { lowerPath.startsWith(it) }
        }

        fun extractYouTubeVideoId(rawUrl: String): String {
            val lower = rawUrl.lowercase()
            if (lower.contains("youtu.be/")) {
                return rawUrl.substringAfter("youtu.be/", "")
                    .substringBefore('?')
                    .substringBefore('&')
                    .substringBefore('#')
                    .trim('/')
            }
            if (lower.contains("v=")) {
                return rawUrl.substringAfter("v=", "")
                    .substringBefore('&')
                    .substringBefore('#')
            }
            return ""
        }

        fun shouldReinjectOnHistoryChange(previousUrl: String, targetUrl: String): Boolean {
            if (targetUrl.isBlank() || targetUrl == previousUrl) return false
            val targetLower = targetUrl.lowercase()
            val prevLower = previousUrl.lowercase()
            val isTargetYt = targetLower.contains("youtube.com/") || targetLower.contains("youtu.be/")
            val isPrevYt = prevLower.contains("youtube.com/") || prevLower.contains("youtu.be/")

            val isTargetWatch = isTargetYt && (targetLower.contains("/watch") || targetLower.contains("youtu.be/"))
            val isPrevWatch = isPrevYt && (prevLower.contains("/watch") || prevLower.contains("youtu.be/"))
            if (isTargetWatch) {
                if (!isPrevWatch) return true
                val nextId = extractYouTubeVideoId(targetUrl)
                val prevId = extractYouTubeVideoId(previousUrl)
                if (nextId.isNotBlank() && nextId != prevId) return true
            }
            val isYtTabNav = isTargetYt &&
                (targetLower.contains("/live") || targetLower.contains("/videos") ||
                    targetLower.contains("/streams") || targetLower.contains("/playlist")) &&
                !isPrevWatch
            if (isYtTabNav) return true
            return targetLower.contains("/live") && !prevLower.contains("/live")
        }

        fun resolveYoutubeLiveFallbackUrl(rawUrl: String): String? {
            val trimmed = rawUrl.trim()
            val lower = trimmed.lowercase()
            if (!lower.contains("youtube.com/")) return null
            val withoutQuery = trimmed.substringBefore('?').substringBefore('#')
            val liveTail = Regex("""/live/?$""", RegexOption.IGNORE_CASE)
            return if (liveTail.containsMatchIn(withoutQuery)) {
                withoutQuery.replace(liveTail, "/videos")
            } else {
                null
            }
        }

        private val YOUTUBE_BLOAT_PATHS = listOf(
            "/live_chat",
            "/youtubei/v1/live_chat/"
        )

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
            "window.__TIVIAUTO_RESIZE_ACTIVE__=false;window.__TIVIAUTO_INJECTED__=false;window.__TVAUTO_SITE_INJECTED__=false;window.__TVAUTO_USER_PAUSED__=false;window.__TVAUTO_ERR_WATCH__=false;" +
                "if(window.__TIVIAUTO_RESIZE_TIMER__){clearTimeout(window.__TIVIAUTO_RESIZE_TIMER__);clearInterval(window.__TIVIAUTO_RESIZE_TIMER__);window.__TIVIAUTO_RESIZE_TIMER__=null;}" +
                "if(window.__TVAUTO_SITE_TIMER__){clearTimeout(window.__TVAUTO_SITE_TIMER__);clearInterval(window.__TVAUTO_SITE_TIMER__);window.__TVAUTO_SITE_TIMER__=null;}" +
                "if(window.__TVAUTO_YT_KEEPALIVE__){clearInterval(window.__TVAUTO_YT_KEEPALIVE__);window.__TVAUTO_YT_KEEPALIVE__=null;}" +
                "if(window.__TIVIAUTO_OBSERVER__){try{window.__TIVIAUTO_OBSERVER__.disconnect();}catch(e){}window.__TIVIAUTO_OBSERVER__=null;}"

        private val VIDEO_ERROR_WATCHDOG_JS = """
            (function(){
                if(window.__TVAUTO_ERR_WATCH__)return;
                window.__TVAUTO_ERR_WATCH__=true;
                document.addEventListener('error',function(ev){
                    try{
                        var el=ev&&ev.target;
                        if(!el||el.tagName!=='VIDEO'||!el.error)return;
                        var src=el.currentSrc||el.getAttribute('src')||'';
                        if(!src)return;
                        setTimeout(function(){
                            try{
                                if(!window.__TVAUTO_ERR_WATCH__)return;
                                var ready=(el.readyState>=2&&(el.videoWidth||0)>=64&&(el.videoHeight||0)>=64);
                                if(el.error&&!ready&&window.$JS_BRIDGE_NAME&&typeof window.$JS_BRIDGE_NAME.onStreamError==='function'){
                                    var c=el.error.code||0;
                                    var msg=(c===3||c===4)?'网页视频格式不支持，正在切线':'网页视频播放失败，正在切线';
                                    window.$JS_BRIDGE_NAME.onStreamError(msg);
                                }
                            }catch(e){}
                        },1500);
                    }catch(e){}
                },true);
            })();
        """.trimIndent()

        private val STOP_ALL_MEDIA_JS = "(function(){$RESET_SCRIPT_LOCKS_JS function s(d){if(!d)return;d.querySelectorAll('video,audio').forEach(function(m){try{m.muted=true;m.volume=0;m.pause();m.srcObject=null;m.querySelectorAll('source').forEach(function(sc){sc.remove();});m.removeAttribute('src');}catch(e){}});d.querySelectorAll('iframe').forEach(function(f){try{s(f.contentDocument);}catch(e){}});}s(document);})();"

        // Clean baseline fullscreen hijacking (no fetch/XHR/video.src monkey-patching and no forced viewport overrides)
        private val UNIVERSAL_VIDEO_RESIZE_JS = """
            (function(){
                if(window.__TIVIAUTO_INJECTED__||window.__TIVIAUTO_RESIZE_ACTIVE__)return;
                window.__TIVIAUTO_INJECTED__=true;window.__TIVIAUTO_RESIZE_ACTIVE__=true;
                var startTs=Date.now(),notified=false,stopped=false,muteFallback=false,unmuteTried=false;
                var PLAY_BTNS=['.play-btn','.btn-play','.vjs-big-play-button','.prism-big-play-btn','.xgplayer-start','.dplayer-play-icon','.txp_btn_play','.cntv-play-btn','.ytp-large-play-button','[data-action="play"]','[aria-label*="播放"]','[aria-label*="Play" i]'];
                function stopTimer(){
                    stopped=true;
                    if(window.__TIVIAUTO_RESIZE_TIMER__){clearTimeout(window.__TIVIAUTO_RESIZE_TIMER__);window.__TIVIAUTO_RESIZE_TIMER__=null;}
                    if(window.__TIVIAUTO_OBSERVER__){try{window.__TIVIAUTO_OBSERVER__.disconnect();}catch(e){}window.__TIVIAUTO_OBSERVER__=null;}
                }
                function unmuteAndPlay(v){
                    try{
                        if(!muteFallback&&!unmuteTried){
                            unmuteTried=true;
                            if(v.muted||v.volume<1.0){v.muted=false;v.volume=1.0;v.removeAttribute('muted');}
                        }
                        if(v.paused){
                            var p=v.play();
                            if(p&&typeof p.catch==='function'){
                                p.catch(function(){muteFallback=true;try{v.muted=true;var p2=v.play();if(p2&&typeof p2.catch==='function')p2.catch(function(){});}catch(e){}});
                            }
                        }
                    }catch(e){}
                }
                function notifyReady(v){
                    if(!notified){
                        notified=true;
                        stopTimer();
                        if(window.$JS_BRIDGE_NAME&&typeof window.$JS_BRIDGE_NAME.onVideoDetected==='function'){
                            window.$JS_BRIDGE_NAME.onVideoDetected();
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
                            f.style.cssText='position:fixed!important;top:0!important;left:0!important;right:0!important;bottom:0!important;width:100vw!important;height:100vh!important;border:0!important;z-index:2147483647!important;background:#000!important;';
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
                            if(!cs||cs.overflow!=='visible')el.style.setProperty('overflow','visible','important');
                            if(cs&&cs.transform&&cs.transform!=='none')el.style.setProperty('transform','none','important');
                            if(cs&&cs.clipPath&&cs.clipPath!=='none')el.style.setProperty('clip-path','none','important');
                            if(cs&&cs.contain&&cs.contain!=='none')el.style.setProperty('contain','none','important');
                            if(cs&&cs.perspective&&cs.perspective!=='none')el.style.setProperty('perspective','none','important');
                            if(cs&&cs.willChange&&cs.willChange!=='auto')el.style.setProperty('will-change','auto','important');
                            if(cs&&cs.filter&&cs.filter!=='none')el.style.setProperty('filter','none','important');
                            if(cs&&cs.maxHeight&&cs.maxHeight!=='none')el.style.setProperty('max-height','none','important');
                            if(cs&&cs.maxWidth&&cs.maxWidth!=='none')el.style.setProperty('max-width','none','important');
                            if(cs&&cs.zIndex&&cs.zIndex!=='auto')el.style.setProperty('z-index','auto','important');
                        }catch(e){}
                    }
                }
                function forceFullscreenStyle(target){
                    var v=target.video,d=target.doc,f=target.frame;
                    var fit=window.__TVAUTO_OBJECT_FIT__||'contain';
                    if(v.getAttribute('data-tvauto-fs')!=='1'){
                        if(f&&f.style&&f.getAttribute('data-tvauto-fs')!=='1'){
                            f.style.cssText='position:fixed!important;top:0!important;left:0!important;right:0!important;bottom:0!important;width:100vw!important;height:100vh!important;border:0!important;z-index:2147483646!important;background:#000!important;';
                            f.setAttribute('data-tvauto-fs','1');
                        }
                        [d.documentElement,d.body].forEach(function(root){if(root&&root.style){root.style.setProperty('overflow','hidden','important');root.style.setProperty('background','#000','important');root.style.setProperty('margin','0','important');root.style.setProperty('padding','0','important');}});
                        v.style.cssText='position:fixed!important;top:0!important;left:0!important;right:0!important;bottom:0!important;width:100vw!important;height:100vh!important;object-fit:'+fit+'!important;transform:translateZ(0)!important;z-index:2147483647!important;background:transparent!important;';
                        clearOcclusion(v,d);
                        v.setAttribute('data-tvauto-fs','1');
                    }
                }
                function applyFullscreen(target){
                    var v=target.video;
                    if(!v.getAttribute('data-tvauto-bound')){
                        v.setAttribute('data-tvauto-bound','1');v.setAttribute('playsinline','true');v.setAttribute('webkit-playsinline','true');
                        v.addEventListener('loadeddata',function(){if(hasDecodedVideoFrame(v)){forceFullscreenStyle(target);notifyReady(v);}});
                        v.addEventListener('playing',function(){if(hasDecodedVideoFrame(v)){forceFullscreenStyle(target);notifyReady(v);}});
                        v.addEventListener('canplay',function(){if(hasDecodedVideoFrame(v)){forceFullscreenStyle(target);notifyReady(v);}});
                        v.addEventListener('error',function(){
                            if(notified||stopped)return;
                            var src=v.currentSrc||v.getAttribute('src')||'';
                            if(!src)return;
                            setTimeout(function(){
                                if(notified||stopped)return;
                                if(v.error&&!hasDecodedVideoFrame(v)&&window.$JS_BRIDGE_NAME&&typeof window.$JS_BRIDGE_NAME.onStreamError==='function'){
                                    var code=v.error.code||0;
                                    var msg=(code===3||code===4)?'网页视频格式不支持，正在切线':'网页视频播放失败，正在切线';
                                    window.$JS_BRIDGE_NAME.onStreamError(msg);
                                }
                            },1500);
                        });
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
                    var delay=elapsed<4000?150:800;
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
