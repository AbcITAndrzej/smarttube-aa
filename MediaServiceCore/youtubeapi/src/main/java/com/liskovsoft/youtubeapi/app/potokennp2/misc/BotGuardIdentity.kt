package com.liskovsoft.youtubeapi.app.potokennp2.misc

import android.webkit.WebSettings
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.liskovsoft.sharedutils.mylogger.Log
import com.liskovsoft.youtubeapi.app.AppService

internal object BotGuardIdentity {
    private const val TAG = "BotGuardIdentity"
    const val ANDROID_VERSION = "11"
    const val PLATFORM_VERSION = "11.0.0"
    const val MODEL = "SHIELD Android TV"
    private const val DEVICE = "Android $ANDROID_VERSION; $MODEL Build/RQ1A.210105.003"
    private const val TEMPLATE =
        "Mozilla/5.0 (Linux; $DEVICE; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/%s Mobile Safari/537.36"
    private const val FALLBACK_CHROME_VERSION = "158.0.0.0"
    private val SYSTEM_PART = Regex("^Mozilla/5\\.0 \\([^)]*\\)")
    private val CHROME_VERSION = Regex("^[0-9]+(\\.[0-9]+){3}$")
    private val AMAZON_VERSION = Regex("^([0-9]+)\\..*\\.([0-9]+)\\.([0-9]+)\\.[0-9]+$")

    val userAgent: String by lazy {
        val packageVersion = WebViewCompat.getCurrentWebViewPackage(AppService.instance().context)?.versionName
        String.format(TEMPLATE, chromeVersionOf(packageVersion) ?: FALLBACK_CHROME_VERSION)
    }

    fun chromeVersionOf(versionName: String?): String? = when {
        versionName == null -> null
        CHROME_VERSION.matches(versionName) -> versionName
        else -> AMAZON_VERSION.matchEntire(versionName)?.groupValues?.let { "${it[1]}.0.${it[2]}.${it[3]}" }
    }

    fun applyClientHints(settings: WebSettings) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
            return
        }

        try {
            val own = WebSettingsCompat.getUserAgentMetadata(settings)
            WebSettingsCompat.setUserAgentMetadata(settings,
                UserAgentMetadata.Builder(own).setPlatformVersion(PLATFORM_VERSION).setModel(MODEL).build())
        } catch (e: RuntimeException) {
            Log.e(TAG, "Client hints not set: %s", e.message)
        }
    }

    fun userAgentOf(webViewUserAgent: String): String =
        webViewUserAgent.replaceFirst(SYSTEM_PART, "Mozilla/5.0 (Linux; $DEVICE; wv)")
}
