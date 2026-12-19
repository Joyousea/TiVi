package com.example.player

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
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
    }

    enum class UserAgentMode {
        DESKTOP,
        MOBILE
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val loadGeneration = AtomicLong(0L)

    @Volatile
    private var activeSessionId: Long = 0L

    @Volatile
    private var currentUrl: String = ""

    @Volatile
    private var currentSource: StreamSource? = null

    @Volatile
    private var userAgentMode: UserAgentMode = UserAgentMode.DESKTOP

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
            userAgentString = resolveUserAgent(customUa = "")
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
                mainHandler.post {
                    if (session != activeSessionId || generation != loadGeneration.get()) return@post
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

    fun load(sessionId: Long, source: StreamSource) {
        mainHandler.post {
            activeSessionId = sessionId
            val generation = loadGeneration.incrementAndGet()
            firstFrameNotifiedForSession = false
            currentSource = source
            currentUrl = source.url

            cancelPageTimeout()
            webView.onResume()
            webView.resumeTimers()
            webView.visibility = View.VISIBLE
            updateWebViewFocusability()

            webView.settings.userAgentString = resolveUserAgent(source.userAgent)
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

    fun setUserAgentMode(mode: UserAgentMode, reloadIfActive: Boolean = true) {
        if (userAgentMode == mode) return
        userAgentMode = mode
        mainHandler.post {
            val customUa = currentSource?.userAgent.orEmpty()
            webView.settings.userAgentString = resolveUserAgent(customUa)
            if (reloadIfActive && currentUrl.isNotBlank() && currentUrl != ABOUT_BLANK) {
                webView.reload()
            }
        }
    }

    fun getUserAgentMode(): UserAgentMode = userAgentMode

    fun setRawMode(enabled: Boolean, reloadCurrent: Boolean = true) {
        if (isRawMode == enabled) return
        isRawMode = enabled
        mainHandler.post {
            updateWebViewFocusability()
            if (reloadCurrent && currentUrl.isNotBlank() && currentUrl != ABOUT_BLANK) {
                webView.reload()
            }
        }
    }

    fun setMuted(muted: Boolean) {
        mainHandler.post {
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
        mainHandler.post {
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
        mainHandler.post {
            loadGeneration.incrementAndGet()
            cancelPageTimeout()
            currentUrl = ""
            currentSource = null
            firstFrameNotifiedForSession = false

            webView.evaluateJavascript(STOP_ALL_MEDIA_JS, null)
            webView.stopLoading()
            webView.loadUrl(ABOUT_BLANK)
            webView.onPause()
            webView.visibility = View.GONE
        }
    }

    fun destroy() {
        hardStop()
        scriptsObserverJob?.cancel()
        scope.cancel()
        mainHandler.post {
            webView.removeJavascriptInterface(JS_BRIDGE_NAME)
            webView.destroy()
        }
    }

    private fun hotReloadScriptsOnCurrentPage() {
        val session = activeSessionId
        val url = currentUrl
        if (url.isBlank() || url == ABOUT_BLANK) return
        webView.evaluateJavascript(
            """
                window.__TIVIAUTO_INJECTED__ = false;
                if (window.__TIVIAUTO_TIMER__) {
                    clearInterval(window.__TIVIAUTO_TIMER__);
                    window.__TIVIAUTO_TIMER__ = null;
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
        val host = runCatching { android.net.Uri.parse(url).host.orEmpty() }.getOrDefault("")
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

    private inner class TiviJsBridge {
        @JavascriptInterface
        fun onVideoDetected() {
            val session = activeSessionId
            mainHandler.post {
                notifyFirstFrameOnce(session)
            }
        }
    }

    companion object {
        private const val ABOUT_BLANK = "about:blank"
        private const val JS_BRIDGE_NAME = "TiviAutoBridge"
        private const val PAGE_LOAD_TIMEOUT_MS = 15_000L

        const val DESKTOP_CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        const val MOBILE_CHROME_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        private val STOP_ALL_MEDIA_JS = """
            (function() {
                window.__TIVIAUTO_INJECTED__ = false;
                if (window.__TIVIAUTO_TIMER__) {
                    clearInterval(window.__TIVIAUTO_TIMER__);
                    window.__TIVIAUTO_TIMER__ = null;
                }
                function stopDoc(doc) {
                    if (!doc) return;
                    var medias = doc.querySelectorAll('video, audio');
                    for (var i = 0; i < medias.length; i++) {
                        try {
                            medias[i].pause();
                            medias[i].muted = true;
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
                if (window.__TIVIAUTO_INJECTED__) return;
                window.__TIVIAUTO_INJECTED__ = true;

                var notified = false;
                function forceVideoFullscreen(video, hostFrame) {
                    if (!video) return false;
                    try {
                        if (hostFrame) {
                            hostFrame.style.cssText = 'position:fixed !important; inset:0 !important; width:100vw !important; height:100vh !important; z-index:2147483647 !important; border:none !important; background:#000 !important;';
                        }
                        if (document.documentElement) {
                            document.documentElement.style.overflow = 'hidden';
                            document.documentElement.style.background = '#000';
                        }
                        if (document.body) {
                            document.body.style.overflow = 'hidden';
                            document.body.style.background = '#000';
                        }
                        video.style.cssText = 'position:fixed !important; inset:0 !important; width:100vw !important; height:100vh !important; z-index:2147483647 !important; object-fit:contain !important; background:#000 !important;';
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
                        if (!notified && (video.readyState >= 2 || !video.paused)) {
                            notified = true;
                            if (window.$JS_BRIDGE_NAME && typeof window.$JS_BRIDGE_NAME.onVideoDetected === 'function') {
                                window.$JS_BRIDGE_NAME.onVideoDetected();
                            }
                        }
                        return true;
                    } catch (err) {
                        return false;
                    }
                }

                function scanDocument(doc, hostFrame) {
                    if (!doc) return false;
                    var videos = doc.querySelectorAll('video');
                    for (var i = 0; i < videos.length; i++) {
                        if (forceVideoFullscreen(videos[i], hostFrame)) {
                            return true;
                        }
                    }
                    var frames = doc.querySelectorAll('iframe');
                    for (var j = 0; j < frames.length; j++) {
                        try {
                            var innerDoc = frames[j].contentDocument || (frames[j].contentWindow && frames[j].contentWindow.document);
                            if (scanDocument(innerDoc, frames[j])) {
                                return true;
                            }
                        } catch (crossOriginErr) {}
                    }
                    return false;
                }

                scanDocument(document, null);
                if (window.__TIVIAUTO_TIMER__) {
                    clearInterval(window.__TIVIAUTO_TIMER__);
                }
                window.__TIVIAUTO_TIMER__ = setInterval(function() {
                    scanDocument(document, null);
                }, 600);
            })();
        """.trimIndent()
    }
}
