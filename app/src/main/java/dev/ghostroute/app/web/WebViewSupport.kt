package dev.ghostroute.app.web

import android.content.Context
import androidx.webkit.WebViewFeature

/** Capability probes for the WebView features the container depends on. */
object WebViewSupport {

    @Suppress("UNUSED_PARAMETER")
    fun proxyOverrideAvailable(context: Context): Boolean = proxyOverrideAvailable()

    fun proxyOverrideAvailable(): Boolean =
        runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE) }.getOrDefault(false)

    fun documentStartScriptAvailable(): Boolean =
        runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) }.getOrDefault(false)
}
