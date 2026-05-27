package com.example

import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewAssetLoader
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity() {

    private lateinit var mainWebView: WebView
    private lateinit var containerLayout: FrameLayout
    private var extractorWebView: WebView? = null

    private var pendingPlaylistData: String? = null
    private var isPageLoaded = false

    private val handler = Handler(Looper.getMainLooper())
    private var pollingRunnable: Runnable? = null
    private val timeoutRunnable = Runnable {
        if (isExtracting) {
            runOnUiThread {
                stopExtractionWithError("انتهت مهلة استخراج الرابط")
            }
        }
    }

    private val networkExecutor = Executors.newSingleThreadExecutor()
    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .connectionPool(okhttp3.ConnectionPool(5, 5, TimeUnit.MINUTES))
        .build()

    @Volatile private var isExtracting = false
    private var lastExtractionUrl: String? = null

    // عداد المحاولات لتطبيق المهلة التصاعدية (5، 10، 15 ثانية)
    private var extractionAttemptCount = 0
    private var lastAttemptedUrl: String? = null

    // قواعد الاستخراج المستهدفة ديناميكياً (Remote Config) مع وجود Fallback محلي آمن
    private var extractionScript = ""
    private var blockedExtensions = listOf<String>()
    private var blockedDomains = listOf<String>()

    companion object {
        private const val POLL_INTERVAL_MS = 800L // Sane CPU-friendly polling interval for stable DOM reading without freezing the main thread

        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/124.0.0.0 Safari/537.36"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyFullscreenFlags()

        containerLayout = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        setContentView(containerLayout)

        mainWebView = WebView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isHorizontalScrollBarEnabled = false
            isVerticalScrollBarEnabled   = false
        }
        containerLayout.addView(mainWebView)

        // تحميل قواعد الاستخراج مسبقاً وبدء تحديثها ديناميكياً
        loadExtractionRules()

        setupMainWebView()
        handleIntent(intent)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { finishAffinity() }
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        enterAndroidPipMode()
    }

    override fun onDestroy() {
        cleanupHandler()
        stopExtraction()
        networkExecutor.shutdownNow()
        mainWebView.apply {
            stopLoading()
            destroy()
        }
        extractorWebView?.let {
            it.stopLoading()
            it.destroy()
        }
        super.onDestroy()
    }

    private fun applyFullscreenFlags() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    /**
     * تحديث وتحميل قواعد الاستخراج (Remote Config) بشكل آمن وخلفي تماماً
     */
    private fun loadExtractionRules() {
        // 1. أولاً: تحميل القواعد المحلية الافتراضية
        try {
            val localJson = assets.open("extraction_rules.json").bufferedReader().use { it.readText() }
            parseRulesJson(localJson)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // 2. ثانياً: محاولة تحديث القواعد دورياً عبر خادم خارجي (Remote Config)
        networkExecutor.execute {
            try {
                val remoteUrl = "https://raw.githubusercontent.com/videoplyrio/app-config/main/extraction_rules.json"
                val request = Request.Builder()
                    .url(remoteUrl)
                    .header("User-Agent", DESKTOP_UA)
                    .build()
                val response = okHttpClient.newCall(request).execute()
                if (response.isSuccessful) {
                    val remoteJson = response.body?.string()
                    if (!remoteJson.isNullOrEmpty()) {
                        runOnUiThread {
                            parseRulesJson(remoteJson)
                        }
                    }
                }
            } catch (e: Exception) {
                // الفشل هنا صامت ومحمي بوجود القواعد المحلية كـ Fallback آمن
            }
        }
    }

    private fun parseRulesJson(jsonStr: String) {
        try {
            val rootObj = JSONObject(jsonStr)
            extractionScript = rootObj.optString("extraction_script", extractionScript)

            val extArray = rootObj.optJSONArray("blocked_extensions")
            if (extArray != null) {
                val list = mutableListOf<String>()
                for (i in 0 until extArray.length()) {
                    list.add(extArray.getString(i))
                }
                blockedExtensions = list
            }

            val domArray = rootObj.optJSONArray("blocked_domains")
            if (domArray != null) {
                val list = mutableListOf<String>()
                for (i in 0 until domArray.length()) {
                    list.add(domArray.getString(i))
                }
                blockedDomains = list
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun setupMainWebView() {
        mainWebView.settings.apply {
            javaScriptEnabled          = true
            domStorageEnabled          = true
            databaseEnabled            = true
            allowFileAccess            = true
            allowContentAccess         = true
            mixedContentMode           = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            mediaPlaybackRequiresUserGesture = false
            @Suppress("SetJavaScriptEnabled")
            allowFileAccessFromFileURLs    = true
            allowUniversalAccessFromFileURLs = true
            @Suppress("DEPRECATION")
            setRenderPriority(WebSettings.RenderPriority.HIGH)
            cacheMode = WebSettings.LOAD_DEFAULT
        }

        mainWebView.addJavascriptInterface(WebAppInterface(this), "AndroidBridge")

        // تفعيل ميزة الموفر الأمني للتحميل الذكي WebViewAssetLoader لمحاكاة HTTPS ومنع CORS
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        mainWebView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url ?: return null
                return assetLoader.shouldInterceptRequest(url)
            }

            override fun onReceivedSslError(
                view: WebView?,
                handler: android.webkit.SslErrorHandler?,
                error: android.net.http.SslError?
            ) {
                handler?.proceed()
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: android.webkit.WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    android.util.Log.e("WebViewError", "Error loading URL ${request?.url}: ${error?.description} (${error?.errorCode})")
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                isPageLoaded = true
                pendingPlaylistData?.let {
                    executePlaylistLoad(it)
                    pendingPlaylistData = null
                }
            }
        }

        mainWebView.webChromeClient = object : android.webkit.WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: android.webkit.ConsoleMessage?): Boolean {
                consoleMessage?.let {
                    android.util.Log.d("WebViewConsole", "${it.message()} -- From line ${it.lineNumber()} of ${it.sourceId()}")
                }
                return true
            }
        }

        val hasDeepLink = intent?.data != null
        val targetUrl = if (hasDeepLink) {
            "https://appassets.androidplatform.net/assets/player.html?deeplink=true"
        } else {
            "https://appassets.androidplatform.net/assets/player.html"
        }

        mainWebView.loadUrl(targetUrl)
    }

    private fun handleIntent(intent: Intent?) {
        val dataUri = intent?.data ?: return
        if (Intent.ACTION_VIEW != intent.action) return

        if (dataUri.scheme == "videoplyrio" && dataUri.host == "open") {
            val base64Data = dataUri.getQueryParameter("data")
            if (!base64Data.isNullOrEmpty()) {
                if (isPageLoaded) executePlaylistLoad(base64Data)
                else pendingPlaylistData = base64Data
            } else {
                val directUrl = dataUri.getQueryParameter("url")
                    ?: dataUri.getQueryParameter("link")
                    ?: dataUri.getQueryParameter("src")
                if (!directUrl.isNullOrEmpty()) {
                    loadDirectUrl(directUrl)
                }
            }
        } else {
            // رابط مباشر من الخارج أو ملف محلي
            val directUrl = dataUri.toString()
            loadDirectUrl(directUrl)
        }
    }

    private fun loadDirectUrl(url: String) {
        val playlistJson = "[{\"title\":\"بث خارجي\",\"src\":\"${url.replace("\"", "\\\"")}\"}]"
        val base64 = android.util.Base64.encodeToString(playlistJson.toByteArray(), android.util.Base64.NO_WRAP)
        if (isPageLoaded) executePlaylistLoad(base64)
        else pendingPlaylistData = base64
    }

    private fun executePlaylistLoad(base64Data: String) {
        // إصلاح الخلل: استبدال المسافات الناتجة عن فك تشفير "+" بالرابط الخارجي
        val restoredB64 = base64Data.replace(' ', '+').replace("\n", "").replace("\r", "")
        mainWebView.evaluateJavascript("window.loadBase64Playlist('$restoredB64')", null)
    }

    // ============================================================
    // Native Packer Unpacker Logic (التفكيك التدفي السريع بأداء OkHttp)
    // ============================================================

    fun startNativePackerExtraction(targetUrl: String) {
        if (isExtracting) stopExtraction()
        isExtracting = true

        runOnUiThread {
            mainWebView.evaluateJavascript("window.showLoadingLoop()", null)
        }

        val request = Request.Builder()
            .url(targetUrl)
            .header("User-Agent", DESKTOP_UA)
            .build()

        okHttpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (isExtracting) {
                    runOnUiThread {
                        stopExtractionWithError("فشل تحميل الصفحة سريعاً: ${e.message}")
                    }
                }
            }

            override fun onResponse(call: Call, response: Response) {
                if (!isExtracting) {
                    response.close()
                    return
                }
                try {
                    if (!response.isSuccessful) {
                        throw Exception("خطأ شبكة: ${response.code}")
                    }
                    val bodyStream = response.body?.charStream() ?: throw Exception("محتوى الصفحة فارغ")
                    val reader = bodyStream.buffered()
                    val sb = java.lang.StringBuilder()
                    val buffer = CharArray(4096)
                    var bytesRead: Int
                    var matchResult: MatchResult? = null

                    val packerPattern = Regex(
                        "eval\\(function\\(p,a,c,k,e,[dr]\\)\\{.*?\\}\\('(.*?)',(\\d+),(\\d+),'(.*?)'\\.split\\('\\|'\\)\\)\\)",
                        RegexOption.DOT_MATCHES_ALL
                    )

                    // قراءة تدفقية ذكية للملف والتوقف الفوري لتقليص الأثر على الشبكة وضمان السرعة القصوى
                    while (reader.read(buffer).also { bytesRead = it } != -1) {
                        sb.append(buffer, 0, bytesRead)
                        matchResult = packerPattern.find(sb.toString())
                        if (matchResult != null) break
                    }

                    if (matchResult != null && isExtracting) {
                        val p = matchResult.groupValues[1]
                        val a = matchResult.groupValues[2].toInt()
                        val c = matchResult.groupValues[3].toInt()
                        val k = matchResult.groupValues[4].split("|")

                        val unpackedCode = nativeUnpack(p, a, c, k)

                        val streamRegex = Regex("file:\"([^\"]+)\"")
                        val streamMatch = streamRegex.find(unpackedCode)

                        val streamUrl = streamMatch?.groupValues?.get(1)
                            ?: Regex("src\\s*:\\s*[\"']([^\"']+\\.m3u8[^\"']*)[\"']").find(unpackedCode)?.groupValues?.get(1)

                        if (!streamUrl.isNullOrEmpty() && isExtracting) {
                            runOnUiThread {
                                stopExtraction()
                                mainWebView.evaluateJavascript("window.playExtractedUrl('${streamUrl.replace("'", "\\'")}')", null)
                            }
                        } else {
                            throw Exception("لم يتم العثور على رابط البث في الكود المفكك")
                        }
                    } else {
                        throw Exception("لم يتم العثور على كود مشفر بنمط Packer في محتوى الصفحة")
                    }
                } catch (e: Exception) {
                    if (isExtracting) {
                        runOnUiThread {
                            stopExtractionWithError("خطأ معالجةpacker: ${e.message}")
                        }
                    }
                } finally {
                    response.close()
                }
            }
        })
    }

    private fun nativeUnpack(p: String, a: Int, c: Int, k: List<String>): String {
        var unpacked = p
        for (i in c - 1 downTo 0) {
            if (i < k.size && k[i].isNotEmpty()) {
                val word36 = java.lang.Integer.toString(i, 36)
                val safeReplacement = java.util.regex.Matcher.quoteReplacement(k[i])
                unpacked = unpacked.replace(Regex("\\b$word36\\b"), safeReplacement)
            }
        }
        return unpacked
    }

    // ============================================================
    // WebView Extraction + WebView Pooling (إعادة تدوير واجهة الاستخراج)
    // ============================================================

    fun startBackgroundExtraction(mainUrl: String) {
        if (isExtracting) stopExtraction()
        isExtracting = true

        // تطبيق آلية المهلة التصاعدية حسب عدد المحاولات المتتالية
        if (mainUrl == lastAttemptedUrl) {
            extractionAttemptCount++
        } else {
            extractionAttemptCount = 1
            lastAttemptedUrl = mainUrl
        }

        val currentTimeoutMs = when (extractionAttemptCount) {
            1 -> 5000L  // المحاولة الأولى: 5 ثوانٍ فقط
            2 -> 10000L // المحاولة الثانية: 10 ثوانٍ
            else -> 15000L // المحاولات اللاحقة: 15 ثانية
        }

        runOnUiThread {
            mainWebView.evaluateJavascript("window.showLoadingLoop()", null)
        }

        // جلب الصفحة الرئيسية natively بالخلفية وتخطيها كلياً لتفادي الإعلانات والملفات الثقيلة وعمل Iframe Bypass ذكي
        val request = Request.Builder()
            .url(mainUrl)
            .header("User-Agent", DESKTOP_UA)
            .build()

        okHttpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                // نظام حماية احتياطي: إذا فشل جلب الـ Iframe خلفياً، يتم تدوير وعرض الصفحة مباشرة
                runOnUiThread {
                    proceedWithDirectWebViewLoad(mainUrl)
                }
            }

            override fun onResponse(call: Call, response: Response) {
                if (!isExtracting) {
                    response.close()
                    return
                }
                var targetUrl = mainUrl
                try {
                    if (response.isSuccessful) {
                        val html = response.body?.string() ?: ""
                        val playerRegex = Regex("player_iframe.*?location.*?['\"](https?://[^'\"]+)['\"]", RegexOption.IGNORE_CASE)
                        val playerUrl = playerRegex.find(html)?.groupValues?.get(1)
                        if (!playerUrl.isNullOrEmpty()) {
                            targetUrl = playerUrl
                        }
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                } finally {
                    response.close()
                }

                runOnUiThread {
                    proceedWithDirectWebViewLoad(targetUrl)
                }
            }
        })

        handler.postDelayed(timeoutRunnable, currentTimeoutMs)
    }

    /**
     * إعادة تدوير الـ WebView الحالي (Pooling) بدلاً من البناء والتدمير التكراري لتوفير 800ms
     */
    private fun proceedWithDirectWebViewLoad(url: String) {
        if (!isExtracting) return
        val recycledWebView = getOrCreateExtractorWebView()

        val headers = HashMap<String, String>()
        headers["Referer"] = deriveSiteReferer(url)

        recycledWebView.webViewClient = buildStage2Client()
        recycledWebView.loadUrl(url, headers)
    }

    private fun getOrCreateExtractorWebView(): WebView {
        val existing = extractorWebView
        if (existing != null) {
            existing.stopLoading()
            existing.clearHistory()
            return existing
        } else {
            val newWv = WebView(this@MainActivity).apply {
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    userAgentString   = DESKTOP_UA
                    mixedContentMode  = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    loadsImagesAutomatically = false
                    blockNetworkImage        = true
                    cacheMode = WebSettings.LOAD_NO_CACHE
                }
            }
            // إضافة كائن مخفي في أسفل الشاشة ومنع تفاعل المستخدم
            val layoutParams = FrameLayout.LayoutParams(1, 1).apply {
                gravity = Gravity.BOTTOM or Gravity.END
            }
            containerLayout.addView(newWv, layoutParams)
            extractorWebView = newWv
            return newWv
        }
    }

    private fun deriveSiteReferer(url: String): String {
        return try {
            val uri = Uri.parse(url)
            "${uri.scheme}://${uri.host}/"
        } catch (e: Exception) {
            "https://faselhd.center/"
        }
    }

    private fun shouldBlockResource(urlStr: String): Boolean {
        val lower = urlStr.lowercase()
        return blockedExtensions.any { lower.contains(it) } ||
               blockedDomains.any    { lower.contains(it) }
    }

    private fun makeEmptyResponse(): WebResourceResponse {
        return WebResourceResponse("text/plain", "UTF-8", java.io.ByteArrayInputStream(ByteArray(0)))
    }

    private fun buildStage2Client(): WebViewClient {
        return object : WebViewClient() {
            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                handler?.proceed()
            }

            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val urlStr = request?.url?.toString() ?: ""

                if (urlStr.contains(".m3u8", ignoreCase = true) && isExtracting) {
                    if (!urlStr.contains("seg") && !urlStr.contains("chunk")) {
                        handler.post { onM3u8Found(urlStr) }
                    }
                }

                if (shouldBlockResource(urlStr)) return makeEmptyResponse()
                return null
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                startPollingForM3u8()
            }
        }
    }

    private fun startPollingForM3u8() {
        if (pollingRunnable != null) return // منع التكرار

        val fallbackJs = """
            (function() {
                var btns = document.querySelectorAll('button[data-url*=".m3u8"], button.hd_btn');
                for (var i = 0; i < btns.length; i++) {
                    var u = btns[i].getAttribute('data-url') || btns[i].getAttribute('data-src');
                    if (u && u.indexOf('.m3u8') !== -1) return u;
                }
                var src = document.querySelector('video source[src*=".m3u8"]');
                if (src) return src.getAttribute('src');
                var vid = document.querySelector('video[src*=".m3u8"]');
                if (vid) return vid.getAttribute('src');
                var scripts = document.querySelectorAll('script:not([src])');
                for (var j = 0; j < scripts.length; j++) {
                    var txt = scripts[j].textContent;
                    var match = txt.match(/["'](https?:\/\/[^"']+\.m3u8[^"']*?)["']/);
                    if (match) return match[1];
                }
                return null;
            })()
        """.trimIndent()

        val activeScript = if (extractionScript.isNotEmpty()) extractionScript else fallbackJs

        pollingRunnable = object : Runnable {
            override fun run() {
                if (!isExtracting) return
                runOnUiThread {
                    extractorWebView?.evaluateJavascript(activeScript) { result ->
                        if (!isExtracting) return@evaluateJavascript
                        val m3u8 = result?.trim()?.removeSurrounding("\"")
                        if (!m3u8.isNullOrEmpty() && m3u8 != "null") {
                            onM3u8Found(m3u8)
                        } else {
                            handler.postDelayed(this, POLL_INTERVAL_MS)
                        }
                    }
                }
            }
        }
        handler.post(pollingRunnable!!)
    }

    private fun onM3u8Found(url: String) {
        if (!isExtracting) return
        runOnUiThread {
            stopExtraction()
            mainWebView.evaluateJavascript("window.playExtractedUrl('${url.replace("'", "\\'")}')", null)
        }
    }

    private fun stopExtractionWithError(msg: String) {
        stopExtraction()
        val safeMsg = msg.replace("'", "\\'")
        runOnUiThread {
            mainWebView.evaluateJavascript("window.showExtractionError('$safeMsg')", null)
        }
    }

    private fun stopExtraction() {
        isExtracting = false
        handler.removeCallbacks(timeoutRunnable)
        pollingRunnable?.let { handler.removeCallbacks(it) }
        pollingRunnable = null
        runOnUiThread {
            extractorWebView?.apply {
                stopLoading()
                webViewClient = WebViewClient() // إعادة الضبط لقطع الاتصال
                loadUrl("about:blank")
            }
        }
    }

    private fun cleanupHandler() {
        handler.removeCallbacksAndMessages(null)
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        runOnUiThread {
            val js = if (isInPictureInPictureMode)
                "document.querySelector('.plyr')?.classList.add('plyr--pip-active')"
            else
                "document.querySelector('.plyr')?.classList.remove('plyr--pip-active')"
            mainWebView.evaluateJavascript(js, null)
        }
    }

    fun enterAndroidPipMode() {
        runOnUiThread {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val params = android.app.PictureInPictureParams.Builder()
                    .setAspectRatio(android.util.Rational(16, 9))
                    .build()
                try { enterPictureInPictureMode(params) } catch (e: Exception) { /* غير مدعوم */ }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                @Suppress("DEPRECATION")
                try { enterPictureInPictureMode() } catch (e: Exception) { /* غير مدعوم */ }
            }
        }
    }
}

// ============================================================
// JavaScript Bridge (الجسر البرمجي للاتصال بالصفحة)
// ============================================================

class WebAppInterface(private val activity: MainActivity) {

    @JavascriptInterface
    fun closeApp() {
        activity.finishAffinity()
    }

    @JavascriptInterface
    fun triggerExtraction(url: String) {
        activity.startBackgroundExtraction(url)
    }

    @JavascriptInterface
    fun triggerPackerExtraction(url: String) {
        activity.startNativePackerExtraction(url)
    }

    @JavascriptInterface
    fun enterPip() {
        activity.enterAndroidPipMode()
    }
}
