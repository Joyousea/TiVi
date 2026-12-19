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
                if (window.__TIVIAUTO_RESIZE_ACTIVE__) return;
                window.__TIVIAUTO_RESIZE_ACTIVE__ = true;

                var pageUrl = (window.location.href || '').toLowerCase();
                var isDouyu = pageUrl.indexOf('douyu') !== -1;
                var isHuya = pageUrl.indexOf('huya') !== -1;
                var isDirectM3u = pageUrl.indexOf('.m3u8') !== -1 || pageUrl.indexOf('.m3u') !== -1;
                var needScaleHalf = !(isDouyu || isHuya || isDirectM3u);

                var notified = false;
                var attempts = 0;

                function notifyNativeFrameReady() {
                    if (notified) return;
                    notified = true;
                    if (window.$JS_BRIDGE_NAME && typeof window.$JS_BRIDGE_NAME.onVideoDetected === 'function') {
                        window.$JS_BRIDGE_NAME.onVideoDetected();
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
                    for (var i = 0; i < videos.length; i++) {
                        if (applyVideoFullscreen(videos[i], doc, hostFrame)) {
                            return videos[i];
                        }
                    }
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
                    if ((activeVideo && !activeVideo.paused && activeVideo.readyState >= 3) || attempts > 30) {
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
