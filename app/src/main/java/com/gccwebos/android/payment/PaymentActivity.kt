package com.gccwebos.android.payment

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.gccwebos.android.design.GccTheme

/**
 * Full-screen payment page for the xsd gateway / aggregate page. It loads the already validated, pinned https URL, lets
 * the top-level redirect chain that starts there follow https hops to other hosts (the gateway rotates its cashier page
 * per order; see [PaymentNavigationPolicy] for the caps and rules), and hands `alipays:`/`alipay:` links to the Alipay
 * app only and `weixin:` links to the WeChat app only.
 * No host is shown to the user. It shares no data with the rest of the app: no JavaScript bridge, no file or
 * content access, no persisted cookies, no screenshots, no pop-up windows.
 */
open class PaymentActivity : ComponentActivity() {
    private val state = PaymentPageState()
    private var webView: WebView? = null
    private var policy: PaymentNavigationPolicy? = null
    private var pageUrl = ""
    private var lastHandoff: Pair<String, Long>? = null

    /** The only package an `alipays:` link is delivered to. Overridden by the debug-only test activity. */
    protected open val handoffPackage: String get() = ALIPAY_PACKAGE

    /** Debug-only seam: loads local test content under the pinned origin instead of the network. */
    protected open fun loadPage(view: WebView, url: String) = view.loadUrl(url)

    override fun onCreate(savedInstanceState: Bundle?) {
        // A recreated page (process death) would silently reload an old payment URL; return to the app instead.
        super.onCreate(null)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.setBackgroundDrawable(ColorDrawable(0xFF071122.toInt()))
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT))
        val url = intent.getStringExtra(PaymentPage.EXTRA_URL)
        if (savedInstanceState != null || url == null || !PaymentPage.accepts(url)) { finish(); return }
        pageUrl = url
        state.method = PaymentPage.methodOf(url)
        policy = PaymentNavigationPolicy(url)
        val view = createWebView()
        webView = view
        if (view == null) state.failure = PaymentFailure.Unavailable
        setContent {
            GccTheme {
                PaymentScreen(state, view, onClose = ::finish, onRetry = ::retry, onOpenInBrowser = ::openInBrowser)
            }
        }
        view?.let { loadPage(it, url) }
    }

    private fun createWebView(): WebView? {
        val view = try { WebView(this) } catch (_: Exception) { return null }
        view.isSaveEnabled = false
        view.setBackgroundColor(AndroidColor.WHITE)
        view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        PaymentWebSettings.apply(view.settings)
        CookieManager.getInstance().apply {
            removeAllCookies(null) // Start without any earlier gateway session; nothing from this page outlives it.
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(view, false)
        }
        view.setDownloadListener { _, _, _, _, _ -> /* Payment pages never download files. */ }
        view.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) { state.progress = newProgress }
            override fun onConsoleMessage(message: android.webkit.ConsoleMessage): Boolean {
                // Debug builds only; level, line and source host, never the message text (it can carry order data).
                debugLog("console ${message.messageLevel()} line=${message.lineNumber()} src=${message.sourceId()?.let { Uri.parse(it).host }}")
                return true
            }
            override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?) = false
            override fun onPermissionRequest(request: android.webkit.PermissionRequest) = request.deny()
            override fun onShowFileChooser(webView: WebView?, callback: android.webkit.ValueCallback<Array<Uri>>?,
                                           params: FileChooserParams?): Boolean { callback?.onReceiveValue(null); return true }
        }
        view.webViewClient = object : WebViewClient() {
            /**
             * Sub-frame document loads never reach shouldOverrideUrlLoading on this WebView (measured on the
             * API 33 emulator: parser-inserted and script-created iframes alike loaded an unestablished host with
             * no override call), so the policy's sub-frame rule — frames may only load established hosts — is
             * enforced here instead. A request counts as a sub-frame document when it is not for the main frame
             * and its Accept header asks for HTML; images, scripts and other subresources are not policed here.
             * A refused frame gets an empty document and the same inline notice the override path would show.
             * Deep links are left alone: the override callback does fire for those and owns the hand-off.
             */
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                if (request.isForMainFrame) return null
                val accept = request.requestHeaders["Accept"] ?: return null
                if (!accept.contains("text/html")) return null
                val url = request.url?.toString() ?: return null
                return when (val decision = policy?.decide(url, mainFrame = false) ?: PaymentNavigation.Block(BlockReason.MalformedUrl)) {
                    PaymentNavigation.Allow -> null
                    is PaymentNavigation.Alipay -> null
                    is PaymentNavigation.Wechat -> null
                    is PaymentNavigation.Block -> {
                        debugLog("intercept-block reason=${decision.reason} scheme=${request.url.scheme} host=${request.url.host}")
                        if (decision.reason == BlockReason.OtherOrigin) state.blockedOrigin = true
                        WebResourceResponse("text/html", "utf-8", java.io.ByteArrayInputStream(ByteArray(0)))
                    }
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                when (val decision = policy?.decide(request.url.toString(), mainFrame = request.isForMainFrame,
                    redirect = request.isRedirect, userGesture = request.hasGesture()) ?: PaymentNavigation.Block(BlockReason.MalformedUrl)) {
                    PaymentNavigation.Allow -> {
                        debugLog("allow main=${request.isForMainFrame} redirect=${request.isRedirect} gesture=${request.hasGesture()} " +
                            "scheme=${request.url.scheme} host=${request.url.host} hops=${policy?.hops}")
                        // A new top-level page starts here, on the UI thread, before any of its
                        // sub-frame requests can be intercepted — so this is where a stale
                        // blocked-origin notice from the previous page is cleared. It must not be
                        // cleared in onPageStarted: the intercept callback runs on an IO thread
                        // and can land first (re-run 43177233053: block 08:16:44.491, start
                        // 08:16:44.494), which wiped the notice for the page it belonged to.
                        if (request.isForMainFrame) state.blockedOrigin = false
                        false
                    }
                    is PaymentNavigation.Alipay -> {
                        debugLog("alipay-handoff gesture=${request.hasGesture()} scheme=${request.url.scheme} fromHost=${view.url?.let { Uri.parse(it).host }}")
                        handOff(decision.uri, ALIPAY_PACKAGE); true
                    }
                    is PaymentNavigation.Wechat -> {
                        debugLog("wechat-handoff gesture=${request.hasGesture()} scheme=${request.url.scheme} fromHost=${view.url?.let { Uri.parse(it).host }}")
                        state.method = "wechat_pay"
                        handOff(decision.uri, WECHAT_PACKAGE); true
                    }
                    is PaymentNavigation.Block -> {
                        debugLog("blocked main=${request.isForMainFrame} redirect=${request.isRedirect} reason=${decision.reason} " +
                            "scheme=${request.url.scheme} host=${request.url.host}")
                        // A blocked top-level navigation leaves the WebView blank: say so and offer the browser, never a white page.
                        if (request.isForMainFrame) state.failure = PaymentFailure.Blocked
                        else if (decision.reason == BlockReason.OtherOrigin) state.blockedOrigin = true
                        true
                    }
                }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                debugLog("started host=${url?.let { Uri.parse(it).host }}")
                state.failure = null
                // No blockedOrigin reset here on purpose: the sub-frame intercept runs on an IO
                // thread and can land before this start event (see the Allow branch above, where
                // a stale notice is cleared instead). `failure` is safe to reset: every writer
                // of it runs on this same UI thread.
            }

            override fun onPageFinished(view: WebView, url: String?) {
                debugLog("finished host=${url?.let { Uri.parse(it).host }} failure=${state.failure} shown=${state.pageShown}")
                if (state.failure == null) state.pageShown = true
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                debugLog("error main=${request.isForMainFrame} code=${error.errorCode} host=${request.url.host}")
                if (request.isForMainFrame) state.failure = PaymentFailure.Network
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                debugLog("http main=${request.isForMainFrame} status=${errorResponse.statusCode} host=${request.url.host}")
                if (request.isForMainFrame && errorResponse.statusCode >= 400) state.failure = PaymentFailure.Network
            }

            // Fail closed: a certificate problem is never offered a "continue anyway".
            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                handler.cancel()
                state.failure = PaymentFailure.Insecure
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                state.failure = PaymentFailure.Interrupted
                (view.parent as? android.view.ViewGroup)?.removeView(view)
                view.destroy()
                webView = null
                return true
            }
        }
        return view
    }

    /** Debug builds only, tag GCCPay: event kinds, codes and hosts. Never a URL path/query, header, cookie or page text. */
    private fun debugLog(line: String) = com.gccwebos.android.portal.DebugLog.i("GCCPay", line)

    private fun handOff(uri: String, targetPackage: String) {
        val now = SystemClock.elapsedRealtime()
        lastHandoff?.let { (previous, at) -> if (previous == uri && now - at < 1500) return }
        lastHandoff = uri to now
        // The debug test activity overrides handoffPackage to capture either hand-off locally.
        val handoffPackage = if (this.handoffPackage != ALIPAY_PACKAGE) this.handoffPackage else targetPackage
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).addCategory(Intent.CATEGORY_BROWSABLE).setPackage(handoffPackage)
        try {
            startActivity(intent)
            state.appMissing = false
            state.handedOff = true
        } catch (_: ActivityNotFoundException) {
            state.appMissing = true
        } catch (_: SecurityException) {
            state.appMissing = true
        }
    }

    private fun retry() {
        val view = webView ?: run { finish(); return }
        state.failure = null
        state.blockedOrigin = false
        state.progress = 0
        state.pageShown = false
        policy?.restart() // A reload of the gateway entry is a new chain.
        loadPage(view, pageUrl)
    }

    /** Escape hatch for a page that cannot work inside the app: the original system-browser path for the same order. */
    private fun openInBrowser() {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(pageUrl)).addCategory(Intent.CATEGORY_BROWSABLE)) }
        catch (_: Exception) { state.failure = PaymentFailure.Unavailable }
    }

    override fun onDestroy() {
        webView?.let { view ->
            (view.parent as? android.view.ViewGroup)?.removeView(view)
            view.stopLoading()
            view.loadUrl("about:blank")
            view.clearHistory()
            view.clearCache(true)
            view.destroy()
        }
        webView = null
        if (isFinishing || isDestroyed) {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
            WebStorage.getInstance().deleteAllData()
        }
        super.onDestroy()
    }
}

/** Hardened WebView settings, kept in one place so the policy can be read (and asserted) without the Activity. */
internal object PaymentWebSettings {
    fun apply(settings: WebSettings) {
        settings.javaScriptEnabled = true // The gateway's own page needs it to start the payment hand-off.
        settings.domStorageEnabled = false
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        @Suppress("DEPRECATION") run {
            settings.allowFileAccessFromFileURLs = false
            settings.allowUniversalAccessFromFileURLs = false
            settings.saveFormData = false
        }
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.safeBrowsingEnabled = true
        settings.setGeolocationEnabled(false)
        settings.setSupportMultipleWindows(false)
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.mediaPlaybackRequiresUserGesture = true
        settings.cacheMode = WebSettings.LOAD_NO_CACHE
    }
}
