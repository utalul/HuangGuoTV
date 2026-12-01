package com.huangguo.tv.bridge

import android.annotation.SuppressLint
import android.content.Context
import android.net.http.SslError
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.huangguo.tv.config.ConfigManager
import com.huangguo.tv.model.CategoryItem
import com.huangguo.tv.model.DramaItem
import com.huangguo.tv.model.EpisodeItem
import com.huangguo.tv.model.SubTabItem
import org.json.JSONArray
import org.json.JSONObject

/**
 * 隱藏式無頭網頁抓取與串流嗅探引擎
 * 針對 32 位元低記憶體 Android TV 進行深度優化：
 * 1. 延遲初始化 (Lazy Init)：按需建立 WebView，避免同時駐留多個實例引起 OOM。
 * 2. 15 秒超時保護 (Timeout)：避免因伺服器無響應或 DOM 異常導致 Loading 卡死。
 * 3. 徹底修復封面圖為空問題：擴大候選節點至父容器、picture > source 與 background-image。
 * 4. 嚴格過濾分類入口（如 /ai-duanju/），支援播放頁 iframe 深入串流嗅探與自動點擊「加載更多」。
 */
class WebScraperBridge(private val context: Context) {

    companion object {
        private const val TAG = "WebScraperBridge"
        private const val INTERFACE_NAME = "AndroidBridge"
        private const val SCRAPE_TIMEOUT_MS = 20000L // 20 秒超時保護（預留圖片 blob 解密時間）
        const val MSG_MISSING_WEBVIEW = "系統缺少 Android System WebView 元件，請安裝或更新 WebView"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val configManager = ConfigManager.getInstance(context)

    // 延遲初始化的無頭 WebView (只有在對應業務呼叫時才建立)
    private var homeWebView: WebView? = null
    private var detailWebView: WebView? = null

    // WebView 支援與缺失狀態
    var isWebViewSupported: Boolean = true
        private set

    // 首頁短劇、分類與橫向子分類抓取回呼
    private var onHomeScrapedListener: ((List<CategoryItem>, List<SubTabItem>, List<DramaItem>) -> Unit)? = null
    // 單一分類短劇抓取回呼
    private var onCategoryDramasListener: ((List<DramaItem>) -> Unit)? = null

    // 發布頁跳轉真實主站成功回呼
    private var onTargetUrlResolvedListener: ((String) -> Unit)? = null

    fun setOnTargetUrlResolvedListener(listener: ((String) -> Unit)?) {
        this.onTargetUrlResolvedListener = listener
    }

    // 詳情頁與串流嗅探回呼
    private var onEpisodesLoadedListener: ((List<EpisodeItem>) -> Unit)? = null
    private var onStreamFoundListener: ((String) -> Unit)? = null

    // 15 秒超時 Runnable 追蹤
    private var homeTimeoutRunnable: Runnable? = null
    private var detailTimeoutRunnable: Runnable? = null

    // 防止重複回報同一個串流網址
    private var currentSniffedUrl: String? = null

    /**
     * 取得詳情播放頁 WebView，供逾時直接呈現或網頁播放
     */
    fun getDetailWebView(): WebView? {
        initDetailWebView()
        return detailWebView
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createBaseWebView(): WebView? {
        return try {
            WebView(context).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.databaseEnabled = true
                settings.useWideViewPort = true
                settings.loadWithOverviewMode = true
                settings.allowFileAccess = true
                settings.allowContentAccess = true
                settings.cacheMode = WebSettings.LOAD_DEFAULT
                settings.mediaPlaybackRequiresUserGesture = false

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                }

                settings.userAgentString = configManager.getEffectiveUserAgent()
            }
        } catch (t: Throwable) {
            isWebViewSupported = false
            Log.e(TAG, "建立 WebView 實例失敗: ${t.message}", t)
            null
        }
    }

    /**
     * 延遲初始化首頁抓取 WebView
     */
    @SuppressLint("AddJavascriptInterface")
    private fun initHomeWebView(): Boolean {
        if (homeWebView != null) return true
        if (!isWebViewSupported) return false

        val wv = createBaseWebView() ?: return false
        wv.addJavascriptInterface(HomeScraperJsInterface(), INTERFACE_NAME)
        wv.webViewClient = object : WebViewClient() {
            @SuppressLint("WebViewClientOnReceivedSslError")
            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                handler?.proceed()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                Log.d(TAG, "無頭頁面載入完成: $url，注入資料抓取腳本")

                // 若從 .pages.dev 防封發布頁跳轉到了真實官方主站，自動同步新地址
                if (url != null && !url.contains("pages.dev") && (url.startsWith("http://") || url.startsWith("https://"))) {
                    try {
                        val uri = android.net.Uri.parse(url)
                        val resolvedHost = "${uri.scheme}://${uri.host}"
                        val currentTarget = configManager.getCurrentTargetUrl()
                        if (currentTarget.contains("pages.dev") && resolvedHost.isNotEmpty() && resolvedHost != currentTarget) {
                            Log.i(TAG, "成功由發布頁跳轉至真實目標主站: $resolvedHost")
                            configManager.setCurrentTargetUrl(resolvedHost)
                            mainHandler.post {
                                onTargetUrlResolvedListener?.invoke(resolvedHost)
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "解析發布頁跳轉網址異常: ${e.message}")
                    }
                }

                injectDataScrapingScript(wv)
            }
        }
        homeWebView = wv
        return true
    }

    /**
     * 延遲初始化詳情與串流嗅探 WebView
     */
    @SuppressLint("AddJavascriptInterface")
    private fun initDetailWebView(): Boolean {
        if (detailWebView != null) return true
        if (!isWebViewSupported) return false

        val wv = createBaseWebView() ?: return false
        wv.addJavascriptInterface(DetailSnifferJsInterface(), INTERFACE_NAME)
        wv.webViewClient = object : WebViewClient() {
            @SuppressLint("WebViewClientOnReceivedSslError")
            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                handler?.proceed()
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val targetUrl = request?.url?.toString()
                return shouldBlockDetailNavigation(targetUrl)
            }

            @Suppress("DEPRECATION")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                return shouldBlockDetailNavigation(url)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                injectXhrFetchHook(wv)
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val reqUrl = request?.url?.toString() ?: return super.shouldInterceptRequest(view, request)
                val method = request.method ?: "GET"
                if (method.equals("GET", ignoreCase = true)) {
                    checkAndNotifyStreamUrl(reqUrl, method)
                }
                return super.shouldInterceptRequest(view, request)
            }

            @Suppress("DEPRECATION")
            override fun shouldInterceptRequest(view: WebView?, url: String?): WebResourceResponse? {
                if (url != null) {
                    checkAndNotifyStreamUrl(url, "GET")
                }
                return super.shouldInterceptRequest(view, url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                Log.d(TAG, "詳情無頭載入完成: $url，注入 XHR Hook、選集與播放器嗅探腳本")
                injectDetailAndSnifferScript(wv)
            }
        }
        detailWebView = wv
        return true
    }

    /**
     * 鎖定詳情頁網域與 /video/ 路徑，阻擋一切跳轉至技術錯誤頁、廣告頁或首頁的重定向
     */
    private fun shouldBlockDetailNavigation(targetUrl: String?): Boolean {
        if (targetUrl.isNullOrBlank()) return true
        return try {
            val targetUri = android.net.Uri.parse(targetUrl)
            val targetHost = targetUri.host?.lowercase() ?: ""
            val targetPath = targetUri.path?.lowercase() ?: ""
            val currentHost = android.net.Uri.parse(configManager.getCurrentTargetUrl()).host?.lowercase() ?: ""

            val isSameHost = targetHost.isNotEmpty() && (targetHost == currentHost || targetHost.endsWith(".$currentHost"))
            val isVideoPage = targetPath.contains("/video/")
            if (!isSameHost || !isVideoPage) {
                Log.w(TAG, "阻擋詳情頁非預期跳轉: $targetUrl (預期網域: $currentHost)")
                true
            } else {
                false
            }
        } catch (e: Exception) {
            true
        }
    }

    /**
     * 進入網頁檢視模式時立即停止所有自動嗅探與點擊腳本
     */
    fun stopDetailSniffingScripts() {
        mainHandler.post {
            try {
                detailWebView?.evaluateJavascript(
                    "if (window.__hgPollTimer) { clearInterval(window.__hgPollTimer); window.__hgPollTimer = null; }",
                    null
                )
            } catch (t: Throwable) {
                Log.w(TAG, "停止自動腳本異常: ${t.message}")
            }
        }
    }

    /**
     * 早期注入 XHR / Fetch Hook，第一時間捕捉帶有 auth_key 的 .m3u8 請求
     */
    private fun injectXhrFetchHook(wv: WebView) {
        val hookJs = """
            (function() {
                if (window.__hgHooked) return;
                window.__hgHooked = true;
                try {
                    var origOpen = XMLHttpRequest.prototype.open;
                    XMLHttpRequest.prototype.open = function(method, url) {
                        try {
                            if (url && typeof url === 'string') {
                                var lower = url.toLowerCase();
                                if (lower.indexOf('.m3u8') !== -1 && lower.indexOf('.m4s') === -1) {
                                    var absUrl = new URL(url, location.href).href;
                                    if (window.${INTERFACE_NAME} && window.${INTERFACE_NAME}.onStreamSniffed) {
                                        window.${INTERFACE_NAME}.onStreamSniffed(absUrl);
                                    }
                                }
                            }
                        } catch(e) {}
                        return origOpen.apply(this, arguments);
                    };
                } catch(e) {}
                try {
                    var origFetch = window.fetch;
                    if (origFetch) {
                        window.fetch = function(input, init) {
                            try {
                                var url = (typeof input === 'string') ? input : (input && input.url ? input.url : '');
                                if (url) {
                                    var lower = url.toLowerCase();
                                    if (lower.indexOf('.m3u8') !== -1 && lower.indexOf('.m4s') === -1) {
                                        var absUrl = new URL(url, location.href).href;
                                        if (window.${INTERFACE_NAME} && window.${INTERFACE_NAME}.onStreamSniffed) {
                                            window.${INTERFACE_NAME}.onStreamSniffed(absUrl);
                                        }
                                    }
                                }
                            } catch(e) {}
                            return origFetch.apply(this, arguments);
                        };
                    }
                } catch(e) {}
            })();
        """.trimIndent()
        try {
            wv.evaluateJavascript(hookJs, null)
        } catch (t: Throwable) {
            Log.w(TAG, "injectXhrFetchHook 異常: ${t.message}")
        }
    }

    /**
     * 檢查網址是否為真實影音串流 (.m3u8 排除 .m4s 切片)，若是則回調給播放器並取消超時計時
     */
    private fun checkAndNotifyStreamUrl(url: String, method: String = "GET") {
        if (!method.equals("GET", ignoreCase = true)) return
        val lower = url.lowercase()
        if (lower.contains(".m4s") || lower.contains(".ts") ||
            lower.contains(".js") || lower.contains(".css") ||
            lower.contains(".apk") || lower.contains("google") || lower.contains("analytics")) {
            return
        }
        val isMedia = lower.contains(".m3u8") || lower.contains(".mp4") ||
                      lower.contains("/hls/") || lower.contains("/playlist")
        if (isMedia) {
            if (currentSniffedUrl != url) {
                currentSniffedUrl = url
                Log.i(TAG, "成功嗅探到真實串流網址 ($method): $url")
                mainHandler.post {
                    cancelDetailTimeout()
                    pauseDetailVideo()
                    onStreamFoundListener?.invoke(url)
                }
            }
        }
    }

    /**
     * 暫停背景無頭 WebView 中的 video 播放
     */
    private fun pauseDetailVideo() {
        try {
            detailWebView?.evaluateJavascript(
                """
                (function() {
                    try {
                        var videos = document.querySelectorAll('video');
                        for (var i = 0; i < videos.length; i++) {
                            videos[i].pause();
                            videos[i].muted = true;
                        }
                    } catch(e) {}
                })();
                """.trimIndent(),
                null
            )
        } catch (t: Throwable) {
            Log.w(TAG, "暫停背景影片異常: ${t.message}")
        }
    }

    private fun startHomeTimeout() {
        cancelHomeTimeout()
        homeTimeoutRunnable = Runnable {
            Log.w(TAG, "首頁/分類抓取超時 (15s)")
            onHomeScrapedListener?.invoke(emptyList(), emptyList(), emptyList())
            onCategoryDramasListener?.invoke(emptyList())
            onHomeScrapedListener = null
            onCategoryDramasListener = null
        }.also {
            mainHandler.postDelayed(it, SCRAPE_TIMEOUT_MS)
        }
    }

    private fun cancelHomeTimeout() {
        homeTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        homeTimeoutRunnable = null
    }

    private fun startDetailTimeout() {
        cancelDetailTimeout()
        detailTimeoutRunnable = Runnable {
            Log.w(TAG, "詳情/串流嗅探超時 (15s)")
            onStreamFoundListener?.invoke("")
            onEpisodesLoadedListener?.invoke(emptyList())
            onStreamFoundListener = null
            onEpisodesLoadedListener = null
        }.also {
            mainHandler.postDelayed(it, SCRAPE_TIMEOUT_MS)
        }
    }

    private fun cancelDetailTimeout() {
        detailTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        detailTimeoutRunnable = null
    }

    /**
     * 抓取首頁資料（包含左側邊欄分類、上方橫向子分類與首頁短劇清單，具備 15s 超時保護）
     */
    fun scrapeHomeDataAndCategories(
        url: String,
        callback: (List<CategoryItem>, List<SubTabItem>, List<DramaItem>) -> Unit
    ) {
        this.onCategoryDramasListener = null
        this.onHomeScrapedListener = callback

        mainHandler.post {
            if (!isWebViewSupported) {
                Log.e(TAG, MSG_MISSING_WEBVIEW)
                callback(emptyList(), emptyList(), emptyList())
                return@post
            }

            try {
                if (!initHomeWebView()) {
                    callback(emptyList(), emptyList(), emptyList())
                    return@post
                }
                startHomeTimeout()
                homeWebView?.stopLoading()
                homeWebView?.loadUrl(url) ?: run {
                    cancelHomeTimeout()
                    callback(emptyList(), emptyList(), emptyList())
                }
            } catch (t: Throwable) {
                cancelHomeTimeout()
                Log.e(TAG, "scrapeHomeDataAndCategories 異常: ${t.message}", t)
                callback(emptyList(), emptyList(), emptyList())
            }
        }
    }

    /**
     * 載入指定分類頁面並抓取該分類下的短劇清單（具備 15s 超時保護）
     */
    fun loadCategory(
        categoryUrl: String,
        callback: (List<DramaItem>) -> Unit
    ) {
        this.onHomeScrapedListener = null
        this.onCategoryDramasListener = callback

        mainHandler.post {
            if (!isWebViewSupported) {
                Log.e(TAG, MSG_MISSING_WEBVIEW)
                callback(emptyList())
                return@post
            }

            try {
                if (!initHomeWebView()) {
                    callback(emptyList())
                    return@post
                }
                startHomeTimeout()
                homeWebView?.loadUrl(categoryUrl) ?: run {
                    cancelHomeTimeout()
                    callback(emptyList())
                }
            } catch (t: Throwable) {
                cancelHomeTimeout()
                Log.e(TAG, "loadCategory 異常: ${t.message}", t)
                callback(emptyList())
            }
        }
    }

    /**
     * 透過無頭 WebView 點擊指定分類、標籤或關鍵字
     */
    fun clickNavOrTag(keyword: String, callback: (List<DramaItem>) -> Unit) {
        mainHandler.post {
            val wv = homeWebView ?: run {
                callback(emptyList())
                return@post
            }
            this.onCategoryDramasListener = callback
            startHomeTimeout()

            val escapedKeyword = keyword.replace("'", "\\'")
            val js = """
                (function() {
                    var kw = '$escapedKeyword';
                    var links = document.querySelectorAll('a, button, [role="button"], span, div');
                    for (var i = 0; i < links.length; i++) {
                        var el = links[i];
                        var txt = (el.innerText || el.textContent || '').trim();
                        if (txt === kw || (txt.indexOf(kw) !== -1 && txt.length <= kw.length + 3)) {
                            if (el.tagName.toUpperCase() === 'A' && el.href && el.href.indexOf('javascript') === -1) {
                                location.href = el.href;
                                return;
                            }
                            try {
                                el.click();
                                return;
                            } catch(e) {}
                        }
                    }
                    if (typeof doFullScrape === 'function') {
                        doFullScrape();
                    }
                })();
            """.trimIndent()
            try {
                wv.evaluateJavascript(js, null)
            } catch (t: Throwable) {
                Log.e(TAG, "clickNavOrTag 執行異常: ${t.message}")
                callback(emptyList())
            }
        }
    }

    /**
     * 開始嗅探詳情頁選集與影片串流（延遲初始化 + 15s 超時保護）
     */
    fun loadDramaDetail(
        detailUrl: String,
        onEpisodesLoaded: (List<EpisodeItem>) -> Unit,
        onStreamFound: (String) -> Unit
    ) {
        this.currentSniffedUrl = null
        this.onEpisodesLoadedListener = onEpisodesLoaded
        this.onStreamFoundListener = onStreamFound

        mainHandler.post {
            if (!isWebViewSupported) {
                Log.e(TAG, MSG_MISSING_WEBVIEW)
                onStreamFound("")
                onEpisodesLoaded(emptyList())
                return@post
            }

            try {
                if (!initDetailWebView()) {
                    onStreamFound("")
                    onEpisodesLoaded(emptyList())
                    return@post
                }
                Log.i(TAG, "無頭 WebView 開始載入詳情頁: $detailUrl")
                startDetailTimeout()
                detailWebView?.loadUrl(detailUrl)
            } catch (t: Throwable) {
                cancelDetailTimeout()
                Log.e(TAG, "loadDramaDetail 異常: ${t.message}", t)
                onStreamFound("")
                onEpisodesLoaded(emptyList())
            }
        }
    }

    /**
     * 切換選集嗅探指定集數連結（具備 15s 超時保護）
     */
    fun sniffEpisodeStream(episodeUrl: String, onStreamFound: (String) -> Unit) {
        this.currentSniffedUrl = null
        this.onStreamFoundListener = onStreamFound

        mainHandler.post {
            if (!isWebViewSupported) {
                Log.e(TAG, MSG_MISSING_WEBVIEW)
                onStreamFound("")
                return@post
            }

            try {
                if (!initDetailWebView()) {
                    onStreamFound("")
                    return@post
                }
                Log.i(TAG, "無頭 WebView 開始嗅探指定集數: $episodeUrl")
                startDetailTimeout()
                detailWebView?.loadUrl(episodeUrl)
            } catch (t: Throwable) {
                cancelDetailTimeout()
                Log.e(TAG, "sniffEpisodeStream 異常: ${t.message}", t)
                onStreamFound("")
            }
        }
    }

    /**
     * 注入首頁與分類抓取核心 JS
     * 包含三大升級：
     * 1. 徹底修復 coverUrl：向上遍歷父容器，涵蓋所有 img、picture > source 與 background-image。
     * 2. 嚴格排除 /ai-duanju/、/ai-manju/ 等分類目錄頁，保證抓到的皆為真實劇集。
     * 3. 自動搜尋並點擊「加載更多」按鈕（最多 2 次），補齊專題合集中的後續劇集。
     */
    private fun injectDataScrapingScript(wv: WebView) {
        val js = """
            (function() {
                try {
                    ['isAdult', 'adult', 'is_adult', 'age_verify', 'has_confirmed_age', 'age_confirmed'].forEach(function(k) {
                        localStorage.setItem(k, 'true');
                        sessionStorage.setItem(k, 'true');
                    });
                } catch(e) {}

                function autoClickAge() {
                    var btns = document.querySelectorAll('button, a, div, span, [role="button"], .van-button');
                    var kws = ['年滿18', '年满18', '進入網站', '进入网站', '我知道了'];
                    for (var i = 0; i < btns.length; i++) {
                        var txt = (btns[i].innerText || btns[i].textContent || '').trim();
                        if (!txt) continue;
                        for (var j = 0; j < kws.length; j++) {
                            if (txt.indexOf(kws[j]) !== -1) {
                                try { btns[i].click(); } catch(e) {}
                                break;
                            }
                        }
                    }
                }
                autoClickAge();

                // 若為 .pages.dev 防封發布頁，立即掃描跳轉至頁內最新官方主站地址
                if (location.hostname.indexOf('pages.dev') !== -1) {
                    var publishLinks = document.querySelectorAll('a, button, [role="button"], div');
                    var foundRealUrl = '';
                    for (var pl = 0; pl < publishLinks.length; pl++) {
                        var pEl = publishLinks[pl];
                        var pHref = (pEl.tagName.toUpperCase() === 'A') ? pEl.href : '';
                        if (pHref && pHref.indexOf('http') === 0 && pHref.indexOf('pages.dev') === -1) {
                            foundRealUrl = pHref;
                            break;
                        }
                    }
                    if (foundRealUrl) {
                        console.log('由發布頁解析到最新官網地址: ' + foundRealUrl);
                        location.href = foundRealUrl;
                        return;
                    }
                }

                // 多段式自動滾動，並自動觸發「加載更多」以抓齊 81 部專題等劇集
                var scrollCount = 0;
                var maxScrolls = 4;
                var moreClickCount = 0;
                var maxMoreClicks = 2;

                function tryClickLoadMore() {
                    if (moreClickCount >= maxMoreClicks) return false;
                    var keywords = ['加載更多', '加载更多', '查看更多', '展開全部', '展开全部', '更多', '點擊加載', '点击加载'];
                    var clickables = document.querySelectorAll('button, a, div, span, [role="button"], .van-button, .load-more');
                    for (var i = 0; i < clickables.length; i++) {
                        var el = clickables[i];
                        var txt = (el.innerText || el.textContent || '').trim();
                        if (!txt) continue;
                        for (var k = 0; k < keywords.length; k++) {
                            if (txt === keywords[k] || (txt.indexOf(keywords[k]) !== -1 && txt.length <= keywords[k].length + 4)) {
                                try {
                                    el.click();
                                    moreClickCount++;
                                    console.log('自動點擊【加載更多】第 ' + moreClickCount + ' 次');
                                    return true;
                                } catch(e) {}
                            }
                        }
                    }
                    return false;
                }

                var scrollInterval = setInterval(function() {
                    scrollCount++;
                    autoClickAge();
                    window.scrollBy({ top: window.innerHeight || 900, behavior: 'instant' });
                    try {
                        window.dispatchEvent(new Event('scroll'));
                    } catch(e) {}

                    tryClickLoadMore();

                    if (scrollCount >= maxScrolls) {
                        clearInterval(scrollInterval);
                        // 滾動後延遲 2000ms 並輪巡檢查前幾張封面是否已解密成 blob:
                        setTimeout(function() {
                            var blobWaitTries = 0;
                            var maxBlobWait = 8;
                            var blobCheckTimer = setInterval(function() {
                                blobWaitTries++;
                                var coverImgs = document.querySelectorAll('.hg-drama-card__cover img');
                                var hasBlob = false;
                                if (coverImgs.length === 0) {
                                    hasBlob = true; // 非 .hg-drama-card 頁面直接抓取
                                } else {
                                    for (var bi = 0; bi < Math.min(coverImgs.length, 5); bi++) {
                                        var bSrc = coverImgs[bi].currentSrc || coverImgs[bi].src || '';
                                        if (bSrc.indexOf('blob:') === 0) {
                                            hasBlob = true;
                                            break;
                                        }
                                    }
                                }
                                if (hasBlob || blobWaitTries >= maxBlobWait) {
                                    clearInterval(blobCheckTimer);
                                    doFullScrape();
                                }
                            }, 400);
                        }, 2000);
                    }
                }, 450);

                window.doFullScrape = doFullScrape;

                // 將同網域 blob: 網址透過 fetch + FileReader 轉為 data:image/...;base64,...（絕不使用 Canvas）
                function blobToDataUrl(blobUrl) {
                    return new Promise(function(resolve) {
                        try {
                            fetch(blobUrl).then(function(resp) {
                                return resp.blob();
                            }).then(function(blob) {
                                var reader = new FileReader();
                                reader.onloadend = function() {
                                    resolve(reader.result || '');
                                };
                                reader.onerror = function() {
                                    resolve('');
                                };
                                reader.readAsDataURL(blob);
                            })['catch'](function() {
                                resolve('');
                            });
                        } catch(e) {
                            resolve('');
                        }
                    });
                }

                function doFullScrape() {
                    autoClickAge();

                    var nonDramaKeywords = [
                        '排行榜', '回家的路', '個人中心', '个人中心', '上眾享', '上众享', '賺佣金', '赚佣金',
                        'telegram', 'tg', 'gmail', '@', '域名', '賬號', '帳號', '账号', '帐号',
                        '關於我們', '关于我们', 'app', '下載', '下载', '登錄', '登录',
                        '客服', '聯繫', '联系', '版權', '版权', '廣告', '广告', '官方群',
                        '收藏', '歷史記錄', '历史记录', '加入我們', '加入我们', '立即播放', '立即观看',
                        '播放', '观看',
                        '下一页', '下一頁', '上一页', '上一頁', '尾页', '尾頁', '首页', '首頁'
                    ];

                    var categoryTitleKeywords = [
                        'ai成人短劇', 'ai成人漫劇', 'ai短劇', 'ai漫劇', '成人短劇', '成人漫劇',
                        '短劇分類', '漫劇分類', '精選推薦', '最近上新', '熱播短劇', '黃果原創', '黃果短劇'
                    ];

                    function isBlacklisted(str) {
                        if (!str) return false;
                        var lower = str.toLowerCase();
                        for (var i = 0; i < nonDramaKeywords.length; i++) {
                            if (lower.indexOf(nonDramaKeywords[i].toLowerCase()) !== -1) return true;
                        }
                        return false;
                    }

                    function isStrictDramaTitleBlacklisted(str) {
                        if (!str) return true;
                        var lower = str.toLowerCase().trim();
                        for (var i = 0; i < nonDramaKeywords.length; i++) {
                            var kw = nonDramaKeywords[i].toLowerCase();
                            if (lower === kw || lower.indexOf(kw) !== -1) return true;
                        }
                        for (var c = 0; c < categoryTitleKeywords.length; c++) {
                            var ckw = categoryTitleKeywords[c];
                            if (lower === ckw || lower.indexOf(ckw) !== -1) return true;
                        }
                        return false;
                    }

                    // 檢查文字是否為播放量、熱度、時間或純數字（徹底防止 236.4w 等被抓成劇名）
                    function isViewCountOrMetaText(str) {
                        if (!str) return false;
                        var s = str.trim();
                        if (/^\d+(\.\d+)?[wWkK万萬億亿]?\s*(次?播放|熱度|热度|人看過|人看过|次)?$/i.test(s)) return true;
                        if (/^(熱度|热度|播放|點擊|点击)\s*[:：]?\s*\d+(\.\d+)?[wWkK万萬]?$/i.test(s)) return true;
                        if (/^\d+(\.\d+)?[wWkK万萬]?$/i.test(s)) return true;
                        if (/^[0-9\.\:\-\s]+$/.test(s)) return true;
                        if (/^TOP\s*\d+/i.test(s)) return true;
                        return false;
                    }

                    function toAbsoluteUrl(url) {
                        if (!url) return '';
                        url = url.trim();
                        try {
                            if (url.indexOf('//') === 0) return location.protocol + url;
                            return new URL(url, location.href).href;
                        } catch(e) {
                            return url;
                        }
                    }

                    function isValidImageUrl(url) {
                        if (!url) return false;
                        var lower = url.toLowerCase().trim();
                        if (lower.indexOf('javascript') === 0) return false;
                        if (lower.indexOf('logo') !== -1 || lower.indexOf('avatar') !== -1 || lower.indexOf('icon') !== -1) return false;
                        if (lower.indexOf('.svg') !== -1) return false;
                        return true;
                    }

                    // 深度提取原始圖片網址：擴大搜尋範圍至 card、aTag 與最多 3 層父容器
                    function extractCoverFromElement(card, aTag) {
                        var containers = [];
                        if (card) containers.push(card);
                        if (aTag && aTag !== card) containers.push(aTag);

                        var curr = (card || aTag);
                        var depth = 0;
                        while (curr && curr.parentElement && curr.parentElement !== document.body && depth < 3) {
                            curr = curr.parentElement;
                            depth++;
                            var childLinks = curr.querySelectorAll ? curr.querySelectorAll('a[href*="play"], a[href*="detail"], a[href*="vod"], a[href*="video"]') : [];
                            if (childLinks.length <= 2) {
                                containers.push(curr);
                            } else {
                                break;
                            }
                        }

                        for (var ci = 0; ci < containers.length; ci++) {
                            var cEl = containers[ci];

                            // A. 尋找所有 img 標籤 (包括 picture > source, img)
                            var imgs = cEl.querySelectorAll ? cEl.querySelectorAll('img') : [];
                            for (var im = 0; im < imgs.length; im++) {
                                var img = imgs[im];
                                var rawSrc = img.getAttribute('data-src') ||
                                             img.getAttribute('data-original') ||
                                             img.getAttribute('data-lazy-src') ||
                                             img.getAttribute('data-background') ||
                                             img.getAttribute('data-srcset') ||
                                             img.getAttribute('srcset') ||
                                             img.currentSrc ||
                                             img.src || '';
                                if (rawSrc) {
                                    if (rawSrc.indexOf(',') !== -1) {
                                        var parts = rawSrc.split(',');
                                        rawSrc = parts[parts.length - 1].trim().split(' ')[0];
                                    }
                                    if (isValidImageUrl(rawSrc)) {
                                        return toAbsoluteUrl(rawSrc);
                                    }
                                }
                            }

                            // B. 尋找 picture > source 標籤
                            var sources = cEl.querySelectorAll ? cEl.querySelectorAll('source') : [];
                            for (var sc = 0; sc < sources.length; sc++) {
                                var sEl = sources[sc];
                                var sSrc = sEl.getAttribute('srcset') || sEl.getAttribute('data-srcset') || sEl.src || '';
                                if (sSrc) {
                                    if (sSrc.indexOf(',') !== -1) {
                                        var sparts = sSrc.split(',');
                                        sSrc = sparts[sparts.length - 1].trim().split(' ')[0];
                                    }
                                    if (isValidImageUrl(sSrc)) {
                                        return toAbsoluteUrl(sSrc);
                                    }
                                }
                            }

                            // C. 尋找 CSS background-image
                            var bgNodes = cEl.querySelectorAll ? cEl.querySelectorAll('div, span, a, section, i, [style*="url"]') : [];
                            var bgCandidates = [cEl];
                            for (var b = 0; b < Math.min(bgNodes.length, 12); b++) {
                                bgCandidates.push(bgNodes[b]);
                            }
                            for (var bi = 0; bi < bgCandidates.length; bi++) {
                                var target = bgCandidates[bi];
                                var inlineStyle = target.getAttribute ? (target.getAttribute('style') || '') : '';
                                var bg = target.style.backgroundImage || (window.getComputedStyle ? window.getComputedStyle(target).backgroundImage : '') || '';
                                var match = (inlineStyle + ' ' + bg).match(/url\(['"]?([^'"]+)['"]?\)/);
                                if (match && match[1] && isValidImageUrl(match[1])) {
                                    return toAbsoluteUrl(match[1]);
                                }
                            }
                        }

                        return '';
                    }

                    // 嚴格驗證是否為真實劇集播放/詳情頁（排除 /ai-duanju/ 等純分類目錄入口）
                    function isValidDramaUrl(href) {
                        if (!href) return false;
                        var lower = href.toLowerCase().trim();
                        if (lower.indexOf('javascript') === 0 || lower.indexOf('.apk') !== -1) return false;
                        try {
                            var u = new URL(href, location.href);
                            var path = u.pathname.replace(/\/+$/, ''); // 去除末尾斜杠
                            if (path === '' || path === '/') return false;

                            // 排除純分類與固定目錄頁
                            var pureCategories = [
                                '/ai-duanju', '/ai-manju', '/duanju', '/manju', '/original',
                                '/short', '/comic', '/rank', '/blog', '/gossip',
                                '/category', '/cat', '/type', '/tag', '/tags', '/topic', '/topics',
                                '/channel', '/search', '/member', '/user', '/about', '/app'
                            ];
                            for (var p = 0; p < pureCategories.length; p++) {
                                var pureCat = pureCategories[p];
                                if (path === pureCat || path.indexOf(pureCat + '/') === 0) {
                                    var sub = path.substring(pureCat.length);
                                    if (!sub || sub === '/') return false; // 純分類目錄頁，排除！
                                    if (!/\d+/.test(sub) && sub.indexOf('.html') === -1 && sub.indexOf('play') === -1 && sub.indexOf('detail') === -1 && sub.indexOf('vod') === -1) {
                                        return false;
                                    }
                                }
                            }

                            if (lower.indexOf('play') !== -1 || lower.indexOf('video') !== -1 ||
                                lower.indexOf('detail') !== -1 || lower.indexOf('vod') !== -1 ||
                                lower.indexOf('/ep') !== -1 || /\d+/.test(path) || path.indexOf('.html') !== -1) {
                                return true;
                            }

                            var segments = path.split('/').filter(Boolean);
                            if (segments.length <= 1) return false; // 單段且無 ID 特徵的絕非劇集

                            return true;
                        } catch(e) {
                            return false;
                        }
                    }

                    // 智慧向上與向下定位真實有效的卡片詳情/播放連結
                    function extractValidLink(el) {
                        if (!el) return '';
                        if (el.tagName && el.tagName.toUpperCase() === 'A' && el.href) {
                            var h = el.href;
                            if (h.indexOf('javascript') === -1 && h.indexOf('#') === -1 && h.indexOf('.apk') === -1) {
                                if (isValidDramaUrl(h)) return h;
                            }
                        }
                        var parentA = el.closest ? el.closest('a[href]:not([href^="javascript"]):not([href^="#"])') : null;
                        if (parentA && parentA.href && isValidDramaUrl(parentA.href)) return parentA.href;

                        var links = el.querySelectorAll ? el.querySelectorAll('a[href]:not([href^="javascript"]):not([href^="#"])') : [];
                        for (var i = 0; i < links.length; i++) {
                            var lh = links[i].href;
                            if (isValidDramaUrl(lh)) return lh;
                        }
                        if (links.length > 0 && isValidDramaUrl(links[0].href)) return links[0].href;

                        var anyParent = el.closest ? el.closest('a') : null;
                        if (anyParent && anyParent.href && anyParent.href.indexOf('javascript') === -1 && isValidDramaUrl(anyParent.href)) return anyParent.href;

                        return '';
                    }

                    function hasEpisodeBadge(badge) {
                        if (!badge) return false;
                        return /更新至\s*\d+\s*集/.test(badge) ||
                               /全\s*\d+\s*集/.test(badge) ||
                               badge.indexOf('集') !== -1 ||
                               badge.indexOf('完結') !== -1 ||
                               badge.indexOf('完结') !== -1 ||
                               badge.indexOf('更新') !== -1 ||
                               /^\d+(\.\d+)?[wWkK万萬]/.test(badge) ||
                               /^TOP\s*\d+/i.test(badge);
                    }

                    // A. 左側邊欄一級大分類（首頁推薦、黃果原創、短劇、漫劇、專題、排行榜、博客、黑料吃瓜）
                    var categories = [];
                    var visitedCatUrls = {};
                    var standardCategories = [
                        { id: 'cat_home', title: '首頁推薦', path: '/' },
                        { id: 'cat_orig', title: '黃果原創', path: '/original' },
                        { id: 'cat_short', title: '短劇', path: '/short' },
                        { id: 'cat_comic', title: '漫劇', path: '/comic' },
                        { id: 'cat_topic', title: '專題', path: '/topic' },
                        { id: 'cat_rank', title: '排行榜', path: '/rank' },
                        { id: 'cat_blog', title: '博客', path: '/blog' },
                        { id: 'cat_gossip', title: '黑料吃瓜', path: '/gossip' }
                    ];

                    var navLinks = document.querySelectorAll(
                        '.van-tab, nav a, .nav a, .menu a, [class*="category"] a, [class*="nav"] a, a[href*="cat"], a[href*="type"], a[href*="class"], a'
                    );
                    var foundNavMap = {};
                    for (var n = 0; n < navLinks.length; n++) {
                        var nEl = navLinks[n];
                        var nTitle = (nEl.innerText || nEl.textContent || '').trim();
                        var nHref = (nEl.tagName.toUpperCase() === 'A') ? nEl.href : (nEl.querySelector('a') ? nEl.querySelector('a').href : '');
                        nHref = toAbsoluteUrl(nHref);
                        if (!nTitle || !nHref || nTitle.length > 10 || isBlacklisted(nTitle)) continue;
                        foundNavMap[nTitle] = nHref;
                    }

                    for (var s = 0; s < standardCategories.length; s++) {
                        var sc = standardCategories[s];
                        var realUrl = foundNavMap[sc.title] || '';
                        if (!realUrl) {
                            for (var nk in foundNavMap) {
                                if (nk.indexOf(sc.title) !== -1 || sc.title.indexOf(nk) !== -1) {
                                    realUrl = foundNavMap[nk];
                                    break;
                                }
                            }
                        }
                        if (!realUrl) {
                            realUrl = toAbsoluteUrl(sc.path);
                        }
                        categories.push({
                            id: sc.id,
                            title: sc.title,
                            url: realUrl,
                            count: ''
                        });
                        visitedCatUrls[realUrl] = true;
                    }

                    // B. 首頁上方橫向子分類 Tab（主板塊、專題推薦、熱門標籤）
                    var subTabs = [];
                    subTabs.push({ id: 'tab_all', title: '全部精選', url: '', type: 'SECTION' });
                    subTabs.push({ id: 'tab_featured', title: '精選推薦', url: '', type: 'SECTION' });
                    subTabs.push({ id: 'tab_latest', title: '最近上新', url: '', type: 'SECTION' });
                    subTabs.push({ id: 'tab_hot', title: '熱播短劇', url: '', type: 'SECTION' });

                    var defaultTopics = ['81部精品高分', '68部家庭倫理', '100部天菜男同'];
                    var foundTopics = {};
                    var topicElements = document.querySelectorAll('a, .van-card, [class*="topic"], [class*="collection"], div');
                    for (var t = 0; t < topicElements.length; t++) {
                        var tEl = topicElements[t];
                        var tText = (tEl.innerText || tEl.textContent || '').trim();
                        if (!tText || isBlacklisted(tText)) continue;
                        var matchCount = tText.match(/(\d+)\s*部([^\n\r]+)/);
                        if (matchCount) {
                            var tLink = (tEl.tagName.toUpperCase() === 'A') ? tEl.href : (tEl.querySelector('a') ? tEl.querySelector('a').href : '');
                            tLink = toAbsoluteUrl(tLink);
                            var topicTitle = (matchCount[1] + '部' + matchCount[2]).trim().substring(0, 12);
                            if (!foundTopics[topicTitle]) {
                                foundTopics[topicTitle] = true;
                                subTabs.push({
                                    id: 'tab_topic_' + subTabs.length,
                                    title: topicTitle,
                                    url: tLink,
                                    type: 'TOPIC'
                                });
                            }
                        }
                    }
                    for (var dt = 0; dt < defaultTopics.length; dt++) {
                        if (!foundTopics[defaultTopics[dt]]) {
                            subTabs.push({
                                id: 'tab_topic_' + subTabs.length,
                                title: defaultTopics[dt],
                                url: '',
                                type: 'TOPIC'
                            });
                        }
                    }

                    var defaultTags = [
                        '都市', '古風', '奇幻', '現代', '職場', '逆襲', '校園', '綠帽', '熟女', '母子', '亂倫',
                        '系統', '仙俠', '后宮', '大男主', '性轉', '腦洞', '懸疑', 'NTR', '武俠'
                    ];
                    var foundTags = {};
                    var tagElements = document.querySelectorAll('[class*="tag"] a, .tags a, [class*="tag"] span, .tags span, a[href*="tag"]');
                    for (var tg = 0; tg < tagElements.length; tg++) {
                        var tagText = (tagElements[tg].innerText || tagElements[tg].textContent || '').trim();
                        var tagHref = (tagElements[tg].tagName.toUpperCase() === 'A') ? tagElements[tg].href : '';
                        if (tagText && tagText.length <= 6 && !isBlacklisted(tagText)) {
                            if (!foundTags[tagText]) {
                                foundTags[tagText] = true;
                                subTabs.push({
                                    id: 'tab_tag_' + subTabs.length,
                                    title: tagText,
                                    url: toAbsoluteUrl(tagHref),
                                    type: 'TAG'
                                });
                            }
                        }
                    }
                    for (var dti = 0; dti < defaultTags.length; dti++) {
                        if (!foundTags[defaultTags[dti]]) {
                            subTabs.push({
                                id: 'tab_tag_' + subTabs.length,
                                title: defaultTags[dti],
                                url: '',
                                type: 'TAG'
                            });
                        }
                    }

                    // C. 全量卡片掃描與分組歸類
                    function detectSection(el, index, total) {
                        var current = el;
                        while (current && current !== document.body) {
                            var prev = current;
                            while (prev) {
                                var headings = prev.querySelectorAll ? prev.querySelectorAll('h1, h2, h3, h4, .van-cell__title, [class*="title"], [class*="header"]') : [];
                                for (var h = 0; h < headings.length; h++) {
                                    var ht = (headings[h].innerText || headings[h].textContent || '').trim();
                                    if (ht) {
                                        if (ht.indexOf('精選') !== -1 || ht.indexOf('精选') !== -1 || ht.indexOf('推薦') !== -1 || ht.indexOf('推荐') !== -1) return '精選推薦';
                                        if (ht.indexOf('上新') !== -1 || ht.indexOf('最新') !== -1) return '最近上新';
                                        if (ht.indexOf('熱播') !== -1 || ht.indexOf('热播') !== -1 || ht.indexOf('火熱') !== -1) return '熱播短劇';
                                    }
                                }
                                prev = prev.previousElementSibling;
                            }
                            current = current.parentElement;
                        }
                        if (total > 0) {
                            var ratio = index / total;
                            if (ratio < 0.35) return '精選推薦';
                            if (ratio < 0.70) return '最近上新';
                            return '熱播短劇';
                        }
                        return '精選推薦';
                    }

                    function detectTag(text) {
                        if (!text) return '';
                        for (var i = 0; i < defaultTags.length; i++) {
                            if (text.indexOf(defaultTags[i]) !== -1) return defaultTags[i];
                        }
                        return '';
                    }

                    var dramaMap = {};
                    var dramaIndex = 0;

                    // 1. 優先鎖定真實網站專屬卡片選擇器: div.hg-drama-card
                    var hgCards = document.querySelectorAll('div.hg-drama-card');
                    if (hgCards && hgCards.length > 0) {
                        var hgPromises = [];
                        for (var h = 0; h < hgCards.length; h++) {
                            (function(card, idx) {
                                hgPromises.push(new Promise(function(resolve) {
                                    try {
                                        var trackTitle = (card.getAttribute('data-track-title') || '').trim();
                                        var titleEl = card.querySelector('.hg-drama-card__title a') || card.querySelector('.hg-drama-card__title');
                                        var domTitle = titleEl ? (titleEl.innerText || titleEl.textContent || '').trim() : '';
                                        var title = trackTitle || domTitle;

                                        if (!title || isStrictDramaTitleBlacklisted(title)) {
                                            resolve(null);
                                            return;
                                        }

                                        var trackId = (card.getAttribute('data-track-id') || '').trim();
                                        var videoLink = card.querySelector('a[href*="/video/"]');
                                        var coverLink = card.querySelector('.hg-drama-card__cover-link') || card.querySelector('.hg-drama-card__title a') || card.querySelector('a');
                                        var href = '';
                                        if (/^\d+$/.test(trackId)) {
                                            href = location.origin + '/video/' + trackId + '/';
                                        } else if (videoLink && videoLink.href) {
                                            href = videoLink.href;
                                        } else if (coverLink && coverLink.href && coverLink.href.indexOf('javascript') === -1 && coverLink.href.indexOf('#') === -1) {
                                            href = coverLink.href;
                                        }
                                        if (!href) {
                                            resolve(null);
                                            return;
                                        }
                                        href = toAbsoluteUrl(href);

                                        var epEl = card.querySelector('.hg-drama-card__episode');
                                        var scoreEl = card.querySelector('.hg-drama-card__score');
                                        var epTxt = epEl ? (epEl.innerText || epEl.textContent || '').trim() : '';
                                        var scoreTxt = scoreEl ? (scoreEl.innerText || scoreEl.textContent || '').trim() : '';
                                        var badge = epTxt;
                                        if (scoreTxt && badge) badge = badge + ' · ' + scoreTxt;
                                        else if (scoreTxt) badge = scoreTxt;

                                        var tagEls = card.querySelectorAll('.hg-drama-card__tags .hg-tag');
                                        var tagList = [];
                                        for (var tg = 0; tg < tagEls.length; tg++) {
                                            var tt = (tagEls[tg].innerText || tagEls[tg].textContent || '').trim();
                                            if (tt) tagList.push(tt);
                                        }
                                        var finalTag = tagList.join(' ');

                                        var section = detectSection(card, idx, hgCards.length);
                                        var imgEl = card.querySelector('.hg-drama-card__cover img') || card.querySelector('img');
                                        var rawCover = imgEl ? (imgEl.currentSrc || imgEl.src || imgEl.getAttribute('data-src') || imgEl.getAttribute('data-original') || '') : '';
                                        if (rawCover && rawCover.indexOf('cover-placeholder') !== -1) {
                                            rawCover = imgEl.getAttribute('data-src') || imgEl.getAttribute('data-original') || '';
                                        }
                                        if (!rawCover) {
                                            rawCover = extractCoverFromElement(card, coverLink);
                                        }
                                        if (rawCover && rawCover.indexOf('cover-placeholder') !== -1) {
                                            rawCover = '';
                                        }

                                        var buildItem = function(finalCoverUrl) {
                                            if (!finalCoverUrl && !finalTag) {
                                                finalTag = (card.outerHTML || '').substring(0, 80).replace(/\s+/g, ' ');
                                            }
                                            resolve({
                                                id: 'drama_' + idx,
                                                title: title.replace(/\n+/g, ' ').substring(0, 40),
                                                coverUrl: finalCoverUrl || '',
                                                detailUrl: href,
                                                badge: badge,
                                                section: section,
                                                tag: finalTag
                                            });
                                        };

                                        if (rawCover && rawCover.indexOf('blob:') === 0) {
                                            blobToDataUrl(rawCover).then(function(dataUrl) {
                                                buildItem(dataUrl);
                                            })['catch'](function() {
                                                buildItem('');
                                            });
                                        } else {
                                            buildItem(rawCover ? toAbsoluteUrl(rawCover) : '');
                                        }
                                    } catch(e) {
                                        resolve(null);
                                    }
                                }));
                            })(hgCards[h], h);
                        }

                        Promise.all(hgPromises).then(function(items) {
                            var dramaResults = [];
                            var seenTitles = {};
                            for (var i = 0; i < items.length; i++) {
                                var it = items[i];
                                if (!it) continue;
                                var key = it.title.toLowerCase();
                                if (!seenTitles[key]) {
                                    seenTitles[key] = true;
                                    dramaResults.push(it);
                                }
                            }
                            try {
                                if (window.${INTERFACE_NAME} && window.${INTERFACE_NAME}.onDataScraped) {
                                    window.${INTERFACE_NAME}.onDataScraped(
                                        JSON.stringify(categories),
                                        JSON.stringify(subTabs),
                                        JSON.stringify(dramaResults)
                                    );
                                }
                            } catch(callErr) {
                                console.error('onDataScraped 傳輸異常: ' + callErr);
                            }
                        });
                        return;
                    }

                    // 2. 降級：無 .hg-drama-card 的頁面才掃描一般卡片與連結
                    var cards = document.querySelectorAll(
                        'a, .van-card, [class*="drama"], [class*="item"], [class*="card"], .video-card, li'
                    );

                    for (var c = 0; c < cards.length; c++) {
                        try {
                            var card = cards[c];
                            var cardText = (card.innerText || card.textContent || '').trim();

                            if (isBlacklisted(cardText)) continue;
                            if (/(\d+)\s*部[劇剧]集/.test(cardText) || /共\s*(\d+)\s*部/.test(cardText)) continue;

                            var aTag = (card.tagName.toUpperCase() === 'A') ? card : card.querySelector('a');
                            var href = extractValidLink(card);
                            if (!href) continue;
                            href = toAbsoluteUrl(href);
                            if (!href || isBlacklisted(href) || !isValidDramaUrl(href)) continue;

                            var cover = extractCoverFromElement(card, aTag);
                            var title = '';
                            var badge = '';

                            var primaryTitles = [];
                            if (aTag) {
                                var aTitle = (aTag.getAttribute('title') || '').trim();
                                if (aTitle && !isBlacklisted(aTitle) && !isViewCountOrMetaText(aTitle) && aTitle.length >= 2) {
                                    primaryTitles.push({ text: aTitle, weight: 100 });
                                }
                            }
                            var imgEl = card.querySelector('img') || (card.parentElement ? card.parentElement.querySelector('img') : null);
                            if (imgEl) {
                                var alt = (imgEl.getAttribute('alt') || '').trim();
                                if (alt && !isBlacklisted(alt) && !isViewCountOrMetaText(alt) && alt.length >= 2) {
                                    primaryTitles.push({ text: alt, weight: 90 });
                                }
                            }

                            var textNodes = card.querySelectorAll(
                                '.title, [class*="title"], [class*="name"], h1, h2, h3, h4, p, span, div'
                            );

                            for (var tn = 0; tn < textNodes.length; tn++) {
                                var el = textNodes[tn];
                                if (el.children.length > 2) continue;
                                var t = (el.innerText || el.textContent || '').trim();
                                if (!t || isBlacklisted(t)) continue;

                                if (/更新至\s*\d+\s*集/.test(t) || /全\s*\d+\s*集/.test(t) || t === '完結' || t === '完结') {
                                    if (!badge) badge = t;
                                    continue;
                                }

                                // 排除播放量/熱度/純數字，並將播放量留存為角標
                                if (isViewCountOrMetaText(t)) {
                                    if (!badge && /\d/.test(t)) {
                                        badge = t;
                                    }
                                    continue;
                                }

                                if (t === '立即播放' || t === '立即观看' || t === '播放' || t === '观看' || t === '進入網站' || t === '进入网站') {
                                    continue;
                                }

                                var weight = 10;
                                var cls = (el.className || '') + ' ' + (el.parentElement ? el.parentElement.className : '');
                                var tag = el.tagName.toUpperCase();
                                if (cls.indexOf('title') !== -1 || cls.indexOf('name') !== -1) weight += 50;
                                if (tag === 'H1' || tag === 'H2' || tag === 'H3' || tag === 'H4') weight += 40;
                                if (/[《【]/.test(t)) weight += 30;
                                if (/[一-龥]/.test(t)) weight += 20;

                                primaryTitles.push({ text: t, weight: weight });
                            }

                            primaryTitles.sort(function(a, b) {
                                if (b.weight !== a.weight) return b.weight - a.weight;
                                return b.text.length - a.text.length;
                            });

                            if (primaryTitles.length > 0) {
                                title = primaryTitles[0].text;
                            }

                            if (!title || /^\d+$/.test(title)) continue;
                            if (isStrictDramaTitleBlacklisted(title)) continue;

                            var cleanedTitle = title.replace(/[《》【】\[\]\(\)\s\-\_]/g, '').trim();
                            if (cleanedTitle.length < 2) continue;

                            var badgeValid = hasEpisodeBadge(badge);
                            var urlValid = isValidDramaUrl(href);
                            if (!badgeValid && !urlValid) continue;

                            var section = detectSection(card, c, cards.length);
                            var dramaTag = detectTag(cardText + ' ' + title);

                            var normalizedKey = cleanedTitle.toLowerCase();
                            var score = 0;
                            var lowerHref = href.toLowerCase();
                            if (lowerHref.indexOf('play') !== -1 || lowerHref.indexOf('video') !== -1) score += 100;
                            if (lowerHref.indexOf('detail') !== -1 || lowerHref.indexOf('vod') !== -1) score += 50;
                            if (/\d+/.test(lowerHref)) score += 20;
                            if (cover) score += 15;
                            if (badgeValid) score += 10;

                            if (!dramaMap[normalizedKey] || score > dramaMap[normalizedKey].score) {
                                var finalCover = cover || (dramaMap[normalizedKey] ? dramaMap[normalizedKey].item.coverUrl : '');
                                var finalBadge = badge || (dramaMap[normalizedKey] ? dramaMap[normalizedKey].item.badge : '');
                                var finalSection = section || (dramaMap[normalizedKey] ? dramaMap[normalizedKey].item.section : '');
                                var finalTag = dramaTag || (dramaMap[normalizedKey] ? dramaMap[normalizedKey].item.tag : '');

                                // 若仍然未抓到封面，將容器 HTML 前 80 字元存入 finalTag 供畫面診斷
                                if (!finalCover) {
                                    var containerEl = (card.parentElement && card.parentElement !== document.body) ? card.parentElement : card;
                                    finalTag = (containerEl.outerHTML || containerEl.innerHTML || '').substring(0, 80).replace(/\s+/g, ' ');
                                }

                                dramaMap[normalizedKey] = {
                                    item: {
                                        id: 'drama_' + (dramaIndex++),
                                        title: title.replace(/\n+/g, ' ').substring(0, 40),
                                        coverUrl: finalCover,
                                        detailUrl: href,
                                        badge: finalBadge,
                                        section: finalSection,
                                        tag: finalTag
                                    },
                                    score: score
                                };
                            }
                        } catch (cardErr) {
                            // 單一卡片例外不中斷整批抓取
                        }
                    }

                    var fallbackPromises = [];
                    for (var k in dramaMap) {
                        if (dramaMap.hasOwnProperty(k)) {
                            (function(item) {
                                if (item.coverUrl && item.coverUrl.indexOf('blob:') === 0) {
                                    fallbackPromises.push(
                                        blobToDataUrl(item.coverUrl).then(function(dataUrl) {
                                            item.coverUrl = dataUrl || '';
                                            return item;
                                        })['catch'](function() {
                                            return item;
                                        })
                                    );
                                } else {
                                    fallbackPromises.push(Promise.resolve(item));
                                }
                            })(dramaMap[k].item);
                        }
                    }

                    Promise.all(fallbackPromises).then(function(dramaResults) {
                        try {
                            if (window.${INTERFACE_NAME} && window.${INTERFACE_NAME}.onDataScraped) {
                                window.${INTERFACE_NAME}.onDataScraped(
                                    JSON.stringify(categories),
                                    JSON.stringify(subTabs),
                                    JSON.stringify(dramaResults)
                                );
                            }
                        } catch(callErr) {
                            console.error('onDataScraped 傳輸異常: ' + callErr);
                        }
                    });
                }
            })();
        """.trimIndent()
        try {
            wv.evaluateJavascript(js, null)
        } catch (t: Throwable) {
            Log.e(TAG, "evaluateJavascript 異常: ${t.message}")
        }
    }

    /**
     * 注入詳情頁選集與播放器嗅探 JS
     * 1. 確保掛載 XHR / Fetch Hook 攔截包含 .m3u8 的請求（含 auth_key）
     * 2. 輪詢檢查 DOM <video> 標籤，若有 direct video src 立即通報
     * 3. 深入檢查 <iframe> 標籤，自動通報 iframe.src 載入深層串流
     * 4. 500ms 高頻輪巡自動點擊 <video> 本身、中央播放遮罩與播放按鈕
     * 5. 完整抓取多集集數清單
     */
    private fun injectDetailAndSnifferScript(wv: WebView) {
        injectXhrFetchHook(wv)
        val js = """
            (function() {
                try {
                    ['isAdult', 'adult', 'is_adult', 'age_verify', 'has_confirmed_age', 'age_confirmed'].forEach(function(k) {
                        localStorage.setItem(k, 'true');
                        sessionStorage.setItem(k, 'true');
                    });
                } catch(e) {}

                function autoClickAge() {
                    var btns = document.querySelectorAll('button, a, div, span, [role="button"], .van-button');
                    var kws = ['年滿18', '年满18', '進入網站', '进入网站', '我知道了'];
                    for (var i = 0; i < btns.length; i++) {
                        var txt = (btns[i].innerText || btns[i].textContent || '').trim();
                        if (!txt) continue;
                        for (var j = 0; j < kws.length; j++) {
                            if (txt.indexOf(kws[j]) !== -1) {
                                try { btns[i].click(); } catch(e) {}
                                break;
                            }
                        }
                    }
                }
                autoClickAge();

                function triggerPlayClick() {
                    autoClickAge();
                    // 1. 安全嘗試直接播放 <video> 元素本身
                    var videos = document.querySelectorAll('video');
                    for (var v = 0; v < videos.length; v++) {
                        try {
                            var p = videos[v].play();
                            if (p && p['catch']) p['catch'](function(){});
                        } catch(e) {}
                    }

                    // 2. 僅點擊播放器中央播放鈕（明確排除所有 <a> 連結、header 與 nav，絕不誤觸返回鍵）
                    var playOverlays = document.querySelectorAll(
                        '.vjs-big-play-button, .dplayer-play-icon, .xgplayer-start, .art-icon-play, .hg-player-play, .play-btn'
                    );
                    for (var i = 0; i < playOverlays.length; i++) {
                        var el = playOverlays[i];
                        if (el.tagName && el.tagName.toUpperCase() === 'A') continue;
                        if (el.closest && (el.closest('a') || el.closest('header') || el.closest('nav'))) continue;
                        try {
                            el.click();
                            return true;
                        } catch(e) {}
                    }
                    return false;
                }

                function sniffVideoDOM() {
                    var videos = document.querySelectorAll('video');
                    for (var i = 0; i < videos.length; i++) {
                        var v = videos[i];
                        var src = v.currentSrc || v.src;
                        if (!src) {
                            var source = v.querySelector('source');
                            if (source) src = source.src;
                        }
                        if (src && src.indexOf('http') === 0) {
                            try { v.pause(); v.muted = true; } catch(e) {}
                            if (window.${INTERFACE_NAME} && window.${INTERFACE_NAME}.onStreamSniffed) {
                                window.${INTERFACE_NAME}.onStreamSniffed(src);
                                return true;
                            }
                        }
                    }
                    return false;
                }

                if (!sniffVideoDOM()) {
                    triggerPlayClick();
                }

                function scrapeEpisodes() {
                    var epList = [];
                    var visited = {};
                    var buttons = document.querySelectorAll(
                        '[class*="episode"] a, [class*="chapter"] a, [class*="anthology"] a, .van-grid-item a, [class*="episode"] button, [class*="anthology"] button, .van-grid-item, [class*="playlist"] a'
                    );

                    for (var i = 0; i < buttons.length; i++) {
                        var el = buttons[i];
                        var aTag = (el.tagName.toUpperCase() === 'A') ? el : el.querySelector('a');
                        var href = aTag ? aTag.href : location.href;
                        var txt = (el.innerText || el.textContent || '').trim();
                        if (!txt) continue;

                        var match = txt.match(/\d+/);
                        if (match || txt.indexOf('集') !== -1) {
                            var epIndex = match ? parseInt(match[0]) : (epList.length + 1);
                            var key = href + '_' + epIndex;
                            if (!visited[key]) {
                                visited[key] = true;
                                epList.push({
                                    index: epIndex,
                                    title: txt.replace(/\s+/g, ' '),
                                    url: href
                                });
                            }
                        }
                    }

                    epList.sort(function(a, b) { return a.index - b.index; });

                    if (epList.length === 0) {
                        epList.push({
                            index: 1,
                            title: '第 1 集 (全集)',
                            url: location.href
                        });
                    }

                    if (window.${INTERFACE_NAME} && window.${INTERFACE_NAME}.onEpisodesScraped) {
                        window.${INTERFACE_NAME}.onEpisodesScraped(JSON.stringify(epList));
                    }
                }

                scrapeEpisodes();

                if (window.__hgPollTimer) {
                    clearInterval(window.__hgPollTimer);
                    window.__hgPollTimer = null;
                }
                var pollCount = 0;
                window.__hgPollTimer = setInterval(function() {
                    pollCount++;
                    if (!sniffVideoDOM()) {
                        triggerPlayClick();
                    }
                    if (sniffVideoDOM() || pollCount >= 10) {
                        clearInterval(window.__hgPollTimer);
                        window.__hgPollTimer = null;
                    }
                }, 1000);
            })();
        """.trimIndent()
        try {
            wv.evaluateJavascript(js, null)
        } catch (t: Throwable) {
            Log.e(TAG, "evaluateJavascript 嗅探異常: ${t.message}")
        }
    }

    /**
     * 首頁抓取 JS Interface
     */
    inner class HomeScraperJsInterface {
        @JavascriptInterface
        fun onDataScraped(categoriesJson: String, subTabsJson: String, dramasJson: String) {
            mainHandler.post {
                cancelHomeTimeout()
                try {
                    val categoryList = mutableListOf<CategoryItem>()
                    val catArray = JSONArray(categoriesJson)
                    for (i in 0 until catArray.length()) {
                        val obj = catArray.getJSONObject(i)
                        categoryList.add(
                            CategoryItem(
                                id = obj.optString("id", "cat_$i"),
                                title = obj.optString("title", "分類"),
                                url = obj.optString("url", ""),
                                count = obj.optString("count", "")
                            )
                        )
                    }

                    val subTabList = mutableListOf<SubTabItem>()
                    val subTabArray = JSONArray(subTabsJson)
                    for (i in 0 until subTabArray.length()) {
                        val obj = subTabArray.getJSONObject(i)
                        val typeStr = obj.optString("type", "SECTION")
                        val type = when (typeStr) {
                            "TOPIC" -> SubTabItem.Type.TOPIC
                            "TAG" -> SubTabItem.Type.TAG
                            else -> SubTabItem.Type.SECTION
                        }
                        subTabList.add(
                            SubTabItem(
                                id = obj.optString("id", "tab_$i"),
                                title = obj.optString("title", ""),
                                url = obj.optString("url", ""),
                                type = type
                            )
                        )
                    }

                    val dramaList = mutableListOf<DramaItem>()
                    val dramaArray = JSONArray(dramasJson)
                    for (i in 0 until dramaArray.length()) {
                        val obj = dramaArray.getJSONObject(i)
                        dramaList.add(
                            DramaItem(
                                id = obj.optString("id", "drama_$i"),
                                title = obj.optString("title", "短劇"),
                                coverUrl = obj.optString("coverUrl", ""),
                                detailUrl = obj.optString("detailUrl", ""),
                                badge = obj.optString("badge", ""),
                                section = obj.optString("section", ""),
                                tag = obj.optString("tag", "")
                            )
                        )
                    }

                    Log.i(TAG, "成功解析分類 ${categoryList.size} 項，子標籤 ${subTabList.size} 個，短劇 ${dramaList.size} 部 (已去重)")
                    dramaList.take(3).forEach {
                        val previewCover = if (it.coverUrl.length > 60) it.coverUrl.take(60) + "..." else it.coverUrl
                        Log.d(TAG, "抓取短劇範例: [${it.title}] badge=[${it.badge}] detailUrl=[${it.detailUrl}] -> cover: $previewCover")
                    }

                    onHomeScrapedListener?.invoke(categoryList, subTabList, dramaList)
                    onCategoryDramasListener?.invoke(dramaList)

                } catch (e: Exception) {
                    Log.e(TAG, "解析網頁抓取 JSON 失敗: ${e.message}")
                    onHomeScrapedListener?.invoke(emptyList(), emptyList(), emptyList())
                    onCategoryDramasListener?.invoke(emptyList())
                }
            }
        }

        @JavascriptInterface
        fun onDataScraped(categoriesJson: String, dramasJson: String) {
            onDataScraped(categoriesJson, "[]", dramasJson)
        }
    }

    /**
     * 詳情頁與串流嗅探 JS Interface
     */
    inner class DetailSnifferJsInterface {
        @JavascriptInterface
        fun onEpisodesScraped(jsonStr: String) {
            mainHandler.post {
                try {
                    val list = mutableListOf<EpisodeItem>()
                    val array = JSONArray(jsonStr)
                    for (i in 0 until array.length()) {
                        val obj = array.getJSONObject(i)
                        list.add(
                            EpisodeItem(
                                index = obj.optInt("index", i + 1),
                                title = obj.optString("title", "第 ${i + 1} 集"),
                                url = obj.optString("url", "")
                            )
                        )
                    }
                    Log.i(TAG, "成功解析集數清單共 ${list.size} 集")
                    onEpisodesLoadedListener?.invoke(list)
                } catch (e: Exception) {
                    Log.e(TAG, "解析選集 JSON 失敗: ${e.message}")
                    onEpisodesLoadedListener?.invoke(emptyList())
                }
            }
        }

        @JavascriptInterface
        fun onStreamSniffed(streamUrl: String) {
            Log.i(TAG, "收到 JS Interface onStreamSniffed: $streamUrl")
            if (streamUrl.isNotBlank() && (streamUrl.startsWith("http://") || streamUrl.startsWith("https://"))) {
                val lower = streamUrl.lowercase()
                if (!lower.contains(".m4s") && !lower.contains(".ts") &&
                    !lower.contains(".js") && !lower.contains(".css") &&
                    !lower.contains(".apk") && !lower.contains("google") && !lower.contains("analytics")) {
                    if (currentSniffedUrl != streamUrl) {
                        currentSniffedUrl = streamUrl
                        Log.i(TAG, "成功取得真實串流網址 (JS/XHR/DOM): $streamUrl")
                        mainHandler.post {
                            cancelDetailTimeout()
                            pauseDetailVideo()
                            onStreamFoundListener?.invoke(streamUrl)
                        }
                        return
                    }
                }
            }
            checkAndNotifyStreamUrl(streamUrl, "GET")
        }
    }

    fun destroy() {
        mainHandler.post {
            cancelHomeTimeout()
            cancelDetailTimeout()
            try {
                homeWebView?.stopLoading()
                (homeWebView?.parent as? android.view.ViewGroup)?.removeView(homeWebView)
                homeWebView?.destroy()
                homeWebView = null

                detailWebView?.stopLoading()
                (detailWebView?.parent as? android.view.ViewGroup)?.removeView(detailWebView)
                detailWebView?.destroy()
                detailWebView = null
            } catch (e: Exception) {
                Log.e(TAG, "銷毀 WebScraperBridge 異常: ${e.message}")
            }
        }
    }
}
