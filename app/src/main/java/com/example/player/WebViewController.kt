package com.example.player

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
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
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val loadGeneration = AtomicLong(0L)

    @Volatile private var activeSessionId: Long = 0L
    @Volatile private var currentUrl: String = ""
    @Volatile private var currentSource: StreamSource? = null
    @Volatile private var userAgentMode: UserAgentMode = UserAgentMode.DESKTOP
    @Volatile private var activeUserAgent: String = DESKTOP_CHROME_UA
    @Volatile var isRawMode: Boolean = false
        private set
    @Volatile private var firstFrameNotifiedForSession: Boolean = false
    @Volatile private var latestScripts: List<UserScript> = emptyList()

    private var scriptsObserverJob: Job? = null
    private var pageTimeoutRunnable: Runnable? = null

    init {
        runCatching { configureWebView() }
        observeScriptsHotReload()
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun configureWebView() {
        runCatching { webView.setLayerType(View.LAYER_TYPE_HARDWARE, null) }
        webView.setBackgroundColor(0xFF000000.toInt())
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
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = false
            allowContentAccess = false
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
                if (!isRawMode && request != null && !request.isForMainFrame) {
                    val uri = request.url
                    if (uri != null && shouldBlockNonEssentialResource(uri)) {
                        return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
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
                if (url.orEmpty() != ABOUT_BLANK) callbacks.onLoadingStateChanged(activeSessionId, true)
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

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true && request.url?.toString().orEmpty() != ABOUT_BLANK) {
                    cancelPageTimeout()
                    callbacks.onStreamError(activeSessionId, error?.description?.toString()?.ifBlank { null } ?: "网页加载失败")
                }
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
        currentSource = source
        currentUrl = source.url
        runOnMainImmediate {
            if (sessionId != activeSessionId || generation != loadGeneration.get()) return@runOnMainImmediate
            cancelPageTimeout()
            webView.onResume()
            webView.resumeTimers()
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

    fun setSniffingEnabled(enabled: Boolean) = Unit
    fun setIgnoredSniffUrls(urls: Set<String>) = Unit
    fun trySniffStreamUrl(rawUrl: String, requestHeaders: Map<String, String> = emptyMap()): Boolean = false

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
            updateWebViewFocusability()
            if (reloadCurrent && currentUrl.isNotBlank() && currentUrl != ABOUT_BLANK) webView.reload()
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

    fun hardStop() {
        loadGeneration.incrementAndGet()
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

    private fun hotReloadScriptsOnCurrentPage() {
        val session = activeSessionId
        val url = currentUrl
        if (url.isBlank() || url == ABOUT_BLANK) return
        webView.evaluateJavascript(RESET_SCRIPT_LOCKS_JS, null)
        injectAppropriateScripts(session, url)
    }

    private fun injectAppropriateScripts(sessionId: Long, url: String) {
        if (isRawMode) {
            callbacks.onScriptEvaluated(sessionId, scriptName = null, rawMode = true)
            return
        }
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
        private val STREAM_EXT_QUERY_REGEX = Regex("""(?:^|&)(?:format|type|ext|output|stream_type)=(m3u8|flv)(?:&|$)""", RegexOption.IGNORE_CASE)
        private val STATIC_NON_STREAM_EXTS = listOf(".ts", ".m4s", ".jpg", ".jpeg", ".png", ".gif", ".webp", ".svg", ".css", ".js", ".mjs", ".woff", ".woff2", ".ttf", ".ico", ".vtt", ".srt", ".json", ".xml", ".html", ".htm")
        private val PROTECTED_WEB_EXTS = listOf(".m3u8", ".ts", ".mp4", ".flv", ".js", ".mjs", ".css", ".json")
        private val AD_HOST_KEYWORDS = listOf("doubleclick", "googlesyndication", "googleadservices", "google-analytics", "adservice", "adserver", "adsystem", "adsrvr", "adnxs", "admob", "taboola", "outbrain", "moatads", "scorecardresearch", "criteo")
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

        fun isSniffableStreamUrl(rawUrl: String): Boolean {
            val lower = rawUrl.trim().lowercase()
            if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
            val withoutFragment = lower.substringBefore('#')
            val withoutQuery = withoutFragment.substringBefore('?')
            val query = withoutFragment.substringAfter('?', "")
            val afterScheme = withoutQuery.substringAfter("://", "")
            val host = afterScheme.substringBefore('/').substringBefore(':')
            val path = if (afterScheme.contains('/')) "/" + afterScheme.substringAfter('/') else "/"
            if (host.isBlank() || AD_HOST_KEYWORDS.any { host.contains(it) } || STATIC_NON_STREAM_EXTS.any { path.endsWith(it) }) return false
            if (!STREAM_EXT_PATH_REGEX.containsMatchIn(path) && !STREAM_EXT_QUERY_REGEX.containsMatchIn(query)) return false
            if (AD_OR_SEGMENT_PATH_REGEX.containsMatchIn(path)) return false
            return listOf("ad_type=", "adslot=", "adunit=", "preroll", "midroll", "guanggao").none { query.contains(it) }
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
            result["User-Agent"] = ua.ifBlank { fallbackUserAgent.trim().ifBlank { DESKTOP_CHROME_UA } }
            val resolvedRef = ref.ifBlank {
                fallbackReferer.trim().ifBlank {
                    if (pageUrl.startsWith("http://", true) || pageUrl.startsWith("https://", true)) pageUrl else ""
                }
            }
            if (resolvedRef.isNotBlank()) result["Referer"] = resolvedRef
            if (origin.isNotBlank()) result["Origin"] = origin
            return result
        }

        private const val RESET_SCRIPT_LOCKS_JS =
            "window.__TIVIAUTO_RESIZE_ACTIVE__=false;window.__TIVIAUTO_INJECTED__=false;window.__TVAUTO_SITE_INJECTED__=false;" +
                "if(window.__TIVIAUTO_RESIZE_TIMER__){clearTimeout(window.__TIVIAUTO_RESIZE_TIMER__);clearInterval(window.__TIVIAUTO_RESIZE_TIMER__);window.__TIVIAUTO_RESIZE_TIMER__=null;}" +
                "if(window.__TVAUTO_SITE_TIMER__){clearTimeout(window.__TVAUTO_SITE_TIMER__);clearInterval(window.__TVAUTO_SITE_TIMER__);window.__TVAUTO_SITE_TIMER__=null;}"

        private val STOP_ALL_MEDIA_JS = "(function(){$RESET_SCRIPT_LOCKS_JS function s(d){if(!d)return;d.querySelectorAll('video,audio').forEach(function(m){try{m.muted=true;m.volume=0;m.pause();m.removeAttribute('src');m.load();}catch(e){}});d.querySelectorAll('iframe').forEach(function(f){try{s(f.contentDocument);}catch(e){}});}s(document);})();"

        // High-frequency initial polling (150ms for first 4s, then 800ms) with instant readyState >= 2 fullscreen & cross-origin iframe fallback
        private val UNIVERSAL_VIDEO_RESIZE_JS = """
            (function(){
                if(window.__TIVIAUTO_INJECTED__||window.__TIVIAUTO_RESIZE_ACTIVE__)return;
                window.__TIVIAUTO_INJECTED__=true;window.__TIVIAUTO_RESIZE_ACTIVE__=true;
                var startTs=Date.now(),notified=false,stopped=false;
                var PLAY_BTNS=['.play-btn','.btn-play','.vjs-big-play-button','.prism-big-play-btn','.xgplayer-start','.dplayer-play-icon','.txp_btn_play','.cntv-play-btn','.ytp-large-play-button','[data-action="play"]','[aria-label*="播放"]','[aria-label*="Play" i]'];
                function stopTimer(){
                    stopped=true;
                    if(window.__TIVIAUTO_RESIZE_TIMER__){clearTimeout(window.__TIVIAUTO_RESIZE_TIMER__);window.__TIVIAUTO_RESIZE_TIMER__=null;}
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
                    if(!notified){
                        notified=true;
                        stopTimer();
                        if(window.$JS_BRIDGE_NAME&&typeof window.$JS_BRIDGE_NAME.onVideoDetected==='function')window.$JS_BRIDGE_NAME.onVideoDetected();
                    }
                    if(v)unmuteAndPlay(v);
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
                        if(f.style){
                            f.style.cssText='position:fixed!important;inset:0!important;width:100vw!important;height:100vh!important;border:0!important;margin:0!important;padding:0!important;z-index:2147483647!important;background:#000!important;';
                        }
                        clearOcclusion(f,d);
                        notifyReady(null);
                        return true;
                    }
                    return false;
                }
                function clearOcclusion(node,d){
                    for(var el=node;el;el=el.parentElement){
                        try{
                            if(el.style){
                                el.style.setProperty('overflow','visible','important');
                                el.style.setProperty('transform','none','important');
                                el.style.setProperty('filter','none','important');
                                el.style.setProperty('perspective','none','important');
                                el.style.setProperty('clip-path','none','important');
                                if(el!==d.body&&el!==d.documentElement)el.style.setProperty('z-index','2147483647','important');
                            }
                        }catch(e){}
                    }
                }
                function forceFullscreenStyle(target){
                    var v=target.video,d=target.doc,f=target.frame;
                    if(v.getAttribute('data-tvauto-fs')!=='1'){
                        if(f&&f.style)f.style.cssText='position:fixed!important;inset:0!important;width:100vw!important;height:100vh!important;border:0!important;margin:0!important;padding:0!important;z-index:2147483647!important;background:#000!important;';
                        [d.documentElement,d.body].forEach(function(root){if(root&&root.style){root.style.setProperty('overflow','hidden','important');root.style.setProperty('background','#000','important');root.style.setProperty('margin','0','important');root.style.setProperty('padding','0','important');}});
                        v.style.cssText='position:fixed!important;top:0!important;left:0!important;inset:0!important;width:100vw!important;height:100vh!important;object-fit:contain!important;z-index:2147483647!important;background:#000!important;';
                        clearOcclusion(v,d);v.setAttribute('data-tvauto-fs','1');
                    }
                }
                function applyFullscreen(target){
                    var v=target.video;
                    if(!v.getAttribute('data-tvauto-bound')){
                        v.setAttribute('data-tvauto-bound','1');v.setAttribute('playsinline','true');v.setAttribute('webkit-playsinline','true');
                        v.addEventListener('loadeddata',function(){if(v.readyState>=2){forceFullscreenStyle(target);notifyReady(v);}});
                        v.addEventListener('playing',function(){forceFullscreenStyle(target);notifyReady(v);});
                        v.addEventListener('canplay',function(){if(v.readyState>=2){forceFullscreenStyle(target);notifyReady(v);}});
                    }
                    forceFullscreenStyle(target);
                    if(v.readyState>=2){notifyReady(v);return true;}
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
                    if(elapsed>=20000){stopTimer();return;}
                    var delay=elapsed<4000?150:800;
                    window.__TIVIAUTO_RESIZE_TIMER__=setTimeout(tick,delay);
                }
                function tick(){
                    if(stopped)return;
                    var best=findBestVideo(document,null),ready=best?applyFullscreen(best):false;
                    if(!ready&&!best&&Date.now()-startTs>1800){
                        ready=stretchCrossOriginIframe(document);
                    }
                    if(!ready){
                        tryClickPlay(document);
                        scheduleNext();
                    }
                }
                tick();
            })();
        """.trimIndent()
    }
}
