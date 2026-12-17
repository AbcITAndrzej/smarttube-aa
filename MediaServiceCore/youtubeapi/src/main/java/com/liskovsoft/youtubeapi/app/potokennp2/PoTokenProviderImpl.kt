package com.liskovsoft.youtubeapi.app.potokennp2

import com.liskovsoft.sharedutils.helpers.DeviceHelpers
import com.liskovsoft.sharedutils.mylogger.Log
import com.liskovsoft.sharedutils.rx.RxHelper
import com.liskovsoft.youtubeapi.app.AppService
import com.liskovsoft.youtubeapi.app.potokennp2.core.BadWebViewException
import com.liskovsoft.youtubeapi.app.potokennp2.core.PoTokenException
import com.liskovsoft.youtubeapi.app.potokennp2.core.PoTokenGenerator
import com.liskovsoft.youtubeapi.app.potokennp2.core.PoTokenProvider
import com.liskovsoft.youtubeapi.app.potokennp2.core.PoTokenResult
import com.liskovsoft.youtubeapi.app.potokennp2.generators.PoTokenWebView
import com.liskovsoft.youtubeapi.app.potokennp2.misc.runOnMainThreadSync
import com.liskovsoft.youtubeapi.app.potokennp2.visitor.VisitorService

internal object PoTokenProviderImpl : PoTokenProvider {
    val TAG = PoTokenProviderImpl::class.simpleName
    private val webViewSupported by lazy { DeviceHelpers.isWebViewSupported() }
    @Volatile
    private var webViewBadImpl = false

    private object WebPoTokenGenLock
    private var webPoTokenVisitorData: String? = null
    private var webPoTokenStreamingPot: String? = null
    @Volatile
    private var webPoTokenGenerator: PoTokenGenerator? = null
    @Volatile
    private var expirationMs: Long = -1

    var poTokenFactory: PoTokenGenerator.Factory? = null

    val isWebViewSupported: Boolean
        get() = webViewSupported

    override fun getWebClientPoToken(videoId: String): PoTokenResult? {
        if (!isWebPotSupported) {
            return null
        }

        try {
            return getWebClientPoToken(videoId = videoId, forceRecreate = false)
        } catch (e: RuntimeException) {
            when (val cause = e.cause) {
                is BadWebViewException -> {
                    Log.e(TAG, "Could not obtain poToken because WebView is broken", e)
                    webViewBadImpl = true
                    return null
                }
                null -> throw e
                is RuntimeException -> throw cause
                else -> throw e
            }
        } catch (e: LinkageError) {
            Log.e(TAG, "Could not obtain poToken because of a missing platform API", e)
            webViewBadImpl = true
            return null
        }
    }

    private fun getWebClientPoToken(videoId: String, forceRecreate: Boolean): PoTokenResult {
        data class Quadruple<T1, T2, T3, T4>(val t1: T1, val t2: T2, val t3: T3, val t4: T4)

        val (poTokenGenerator, visitorData, streamingPot, hasBeenRecreated) =
            synchronized(WebPoTokenGenLock) {
                val shouldRecreate = webPoTokenGenerator == null || webPoTokenVisitorData == null || webPoTokenStreamingPot == null ||
                    forceRecreate || isWebPotExpired

                if (shouldRecreate) {
                    webPoTokenVisitorData = VisitorService.getVisitorData()
                    release()

                    val context = AppService.instance().context
                    webPoTokenGenerator = try {
                        (poTokenFactory ?: PoTokenWebView)
                            .newPoTokenGenerator(context)
                    } catch (e: Exception) {
                        when (e) {
                            is BadWebViewException, is PoTokenException -> {
                                if (poTokenFactory != null && poTokenFactory != PoTokenWebView)
                                    PoTokenWebView.newPoTokenGenerator(context)
                                else
                                    throw e
                            }
                            else -> throw e
                        }
                    }

                    expirationMs = webPoTokenGenerator!!.expirationMs
                    webPoTokenStreamingPot = webPoTokenGenerator!!
                        .generatePoToken(webPoTokenVisitorData!!)
                }

                return@synchronized Quadruple(
                    webPoTokenGenerator!!,
                    webPoTokenVisitorData!!,
                    webPoTokenStreamingPot!!,
                    shouldRecreate
                )
            }

        val playerPot = try {
            if (videoId.isEmpty()) "" else poTokenGenerator.generatePoToken(videoId)
        } catch (throwable: Throwable) {
            if (hasBeenRecreated) {
                throw throwable
            } else {
                Log.e(TAG, "Failed to obtain poToken, retrying", throwable)
                return getWebClientPoToken(videoId = videoId, forceRecreate = true)
            }
        }

        Log.d(
            TAG,
            "poToken generated: videoIdLen=${videoId.length}, " +
                "playerPotLen=${playerPot.length}, " +
                "streamingPotLen=${streamingPot.length}, " +
                "visitorDataLen=${visitorData.length}"
        )

        return PoTokenResult(videoId, visitorData, playerPot, streamingPot)
    }

    override fun getWebEmbedClientPoToken(videoId: String): PoTokenResult? = null

    override fun getAndroidClientPoToken(videoId: String): PoTokenResult? = null

    override fun getIosClientPoToken(videoId: String): PoTokenResult? = null

    override fun isWebPotExpired() = System.currentTimeMillis() > expirationMs

    override fun isWebPotSupported() = webViewSupported && !webViewBadImpl

    fun resetCache() {
        synchronized(WebPoTokenGenLock) {
            webPoTokenVisitorData = null
            webPoTokenStreamingPot = null
            expirationMs = -1
            release()
        }
    }

    fun release() {
        synchronized(WebPoTokenGenLock) {
            val old = webPoTokenGenerator
            webPoTokenGenerator = null
            old?.let { runOnMainThreadSync(3) { it.close() } }
        }
    }

    fun releaseInBackground() {
        val generator = webPoTokenGenerator ?: return
        RxHelper.runAsync { release(generator) }
    }

    private fun release(generator: PoTokenGenerator) {
        synchronized(WebPoTokenGenLock) {
            if (webPoTokenGenerator !== generator) {
                return
            }
            webPoTokenGenerator = null
            runOnMainThreadSync(3) { generator.close() }
        }
    }
}
