package dev.ghostroute.app.web

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewCompat
import dev.ghostroute.app.core.BanDetector
import dev.ghostroute.app.core.BanSignal
import dev.ghostroute.app.core.FingerprintScript
import dev.ghostroute.app.core.IdentityProfile
import dev.ghostroute.app.databinding.ActivityContainerBinding
import dev.ghostroute.app.net.LocalSocksBridge
import dev.ghostroute.app.net.RotationController
import dev.ghostroute.app.net.VpnBridge
import org.json.JSONTokener

/**
 * Isolated browser container: hosts the mobile web clients inside a per-identity storage
 * sandbox with the injected fingerprint, routed through the active exit. Every navigation and
 * page text is checked for a Meta block wall; a hit triggers RotationController.rotateAfterBan
 * which swaps the exit (and the identity when needed) and reloads the session clean.
 */
class ContainerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_URL = "url"
        const val FB_URL = "https://m.facebook.com/"
        const val IG_URL = "https://www.instagram.com/"
        private const val BAN_DEBOUNCE_MS = 20_000L
    }

    private lateinit var b: ActivityContainerBinding
    private var profile: IdentityProfile? = null
    private var bridge: LocalSocksBridge? = null
    private var proxyApplied = false
    private var lastBanAt = 0L
    private var banCount = 0
    private var pageStartAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityContainerBinding.inflate(layoutInflater)
        setContentView(b.root)

        profile = RotationController.currentProfile()
        if (profile == null) {
            setStatus("No identity available")
            finish()
            return
        }

        b.btnBack.setOnClickListener { finish() }
        b.btnReload.setOnClickListener { b.webView.reload() }
        b.btnGoFb.setOnClickListener { b.webView.loadUrl(FB_URL) }
        b.btnGoIg.setOnClickListener { b.webView.loadUrl(IG_URL) }

        setupWebView(profile!!)
        setupProxy()

        val startUrl = intent.getStringExtra(EXTRA_URL) ?: FB_URL
        b.webView.loadUrl(startUrl)
        setStatus("Container ready · ${profile!!.deviceModel} · exit ${RotationController.currentNode()?.label ?: "none"}")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView(p: IdentityProfile) {
        val wv = b.webView
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            userAgentString = p.userAgent
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            allowFileAccess = false
            allowContentAccess = false
            safeBrowsingEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
        }

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(wv, true)
        }

        if (WebViewSupport.documentStartScriptAvailable()) {
            runCatching {
                WebViewCompat.addDocumentStartJavaScript(wv, FingerprintScript.build(p), setOf("*"))
            }.onFailure { setStatus("Fingerprint injection unavailable: ${it.message}") }
        }

        wv.webViewClient = object : WebViewClient() {

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                if (!url.startsWith("http://") && !url.startsWith("https://")) return true
                val signal = BanDetector.fromUrl(url)
                if (signal.isBan) {
                    handleBan(signal, url)
                    return true
                }
                return false
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                pageStartAt = System.currentTimeMillis()
                b.toolbarTitle.text = url ?: ""
                if (url != null) {
                    val signal = BanDetector.fromUrl(url)
                    if (signal.isBan) handleBan(signal, url)
                }
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (url == null || url.startsWith("about:")) return
                b.toolbarTitle.text = url
                runCatching { view.evaluateJavascript(FingerprintScript.afterLoad(p), null) }
                view.evaluateJavascript(
                    "(function(){try{return (document.body?document.body.innerText:'').slice(0,20000);}catch(e){return '';}})()"
                ) { raw ->
                    val text = decodeJsString(raw)
                    val signal = BanDetector.fromText(text)
                    if (signal.isBan) {
                        handleBan(signal, url)
                    } else if (banCount > 0 && System.currentTimeMillis() - lastBanAt > 45_000) {
                        banCount = 0
                        RotationController.reportHealthy(url)
                        setStatus("Session healthy · exit ${RotationController.currentNode()?.label ?: "-"}")
                    }
                }
            }

            override fun onReceivedHttpError(
                view: WebView,
                request: WebResourceRequest,
                errorResponse: WebResourceResponse
            ) {
                if (!request.isForMainFrame) return
                val url = request.url.toString()
                val signal = BanDetector.fromUrl(url, errorResponse.statusCode)
                if (signal.isBan) handleBan(signal, url)
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                if (!request.isForMainFrame) return
                setStatus("Load error ${error.errorCode}: ${error.description}")
            }
        }
    }

    private fun setupProxy() {
        if (!WebViewSupport.proxyOverrideAvailable()) {
            setStatus("This WebView cannot override proxies - enable the tunnel (This app scope) instead")
            return
        }
        val br = LocalSocksBridge(
            nodeProvider = { RotationController.currentNode() },
            protect = { socket -> VpnBridge.protect?.invoke(socket) },
            log = { msg -> RotationController.store().log("WARN", "bridge", msg) }
        )
        val port = br.start()
        bridge = br
        val config = ProxyConfig.Builder()
            .addProxyRule("socks://127.0.0.1:$port")
            .addBypassRule("127.0.0.1")
            .build()
        ProxyController.getInstance().setProxyOverride(config, mainExecutor) { }
        proxyApplied = true
    }

    private fun handleBan(signal: BanSignal, url: String) {
        val now = System.currentTimeMillis()
        if (now - lastBanAt < BAN_DEBOUNCE_MS) return
        lastBanAt = now
        banCount++

        if (!RotationController.store().autoRotate) {
            setStatus("Block wall detected (${signal.kind}) - auto-rotate is off")
            return
        }

        setStatus("Block wall (${signal.kind}) - ${signal.reason}")
        val result = RotationController.rotateAfterBan(signal, url)
        setStatus("Rotation #$banCount · ${result.message}")

        runCatching {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
            WebStorage.getInstance().deleteAllData()
        }

        Handler(Looper.getMainLooper()).postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            if (result.identitySwapped) {
                val next = Intent(this, ContainerActivity::class.java).putExtra(EXTRA_URL, url)
                finish()
                startActivity(next)
            } else {
                b.webView.stopLoading()
                b.webView.clearCache(true)
                b.webView.reload()
            }
        }, 800)
    }

    private fun decodeJsString(raw: String?): String {
        if (raw.isNullOrBlank() || raw == "null") return ""
        return try {
            val value = JSONTokener(raw).nextValue()
            if (value is String) value else raw
        } catch (e: Exception) {
            raw
        }
    }

    private fun setStatus(text: String) {
        runOnUiThread { b.containerStatus.text = text }
    }

    override fun onDestroy() {
        runCatching { bridge?.stop() }
        if (proxyApplied) {
            runCatching { ProxyController.getInstance().clearProxyOverride(mainExecutor) { } }
        }
        runCatching { b.webView.destroy() }
        super.onDestroy()
    }
}
