package com.liskovsoft.youtubeapi.app.potokennp2

import android.os.SystemClock
import com.liskovsoft.sharedutils.mylogger.Log
import com.liskovsoft.sharedutils.rx.RxHelper
import com.liskovsoft.youtubeapi.app.AppService
import com.liskovsoft.youtubeapi.app.potokennp2.core.PoTokenException
import com.liskovsoft.youtubeapi.app.potokennp2.core.PoTokenGenerator
import com.liskovsoft.youtubeapi.app.potokennp2.generators.TvPoTokenWebView4
import com.liskovsoft.youtubeapi.app.potokennp2.misc.runOnMainThread
import com.liskovsoft.youtubeapi.app.potokennp2.misc.runOnMainThreadSync
import com.liskovsoft.youtubeapi.common.helpers.AppClient
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicInteger

/**
 * Living-room TV PoToken provider ported from upstream MediaServiceCore.
 * Uses TvPoTokenWebView4 (Fire TV UA + real screen layout + domStorage),
 * validates trusted token length (<= 120 chars, up to 3 attempts), and closes
 * the WebView immediately after minting so its renderer does not stay resident.
 */
internal object TvPoTokenProvider {
    data class Session(val id: String, val visitorData: String, val token: String)

    private const val TAG = "TvPoTokenProvider"
    internal const val MAX_TRUSTED_POT_LENGTH = 120
    internal const val MAX_MINT_ATTEMPTS = 3

    private val lock = Any()
    private val resets = AtomicInteger()

    @Volatile
    private var session: Session? = null
    @Volatile
    private var expirationMs: Long = -1
    @Volatile
    private var retryAfterMs: Long = 0L

    fun isPotExpired(): Boolean = System.currentTimeMillis() > expirationMs

    fun currentSession(): Session? = session?.takeIf { !isPotExpired() }

    fun getSession(): Session? {
        // Not isWebPotSupported: a failed WEB poToken must never disable TV poTokens.
        if (!PoTokenProviderImpl.isWebViewSupported) {
            return null
        }

        currentSession()?.let { return it }

        if (SystemClock.elapsedRealtime() < retryAfterMs) {
            return null
        }

        return synchronized(lock) {
            currentSession()?.let { return@synchronized it }
            if (SystemClock.elapsedRealtime() < retryAfterMs) {
                return@synchronized null
            }

            val resetsBefore = resets.incrementAndGet()
            clearState()

            val built = try {
                buildSession()
            } catch (error: Exception) {
                Log.w(TAG, "Could not initialize TV playback session: %s (%s)",
                    error.javaClass.simpleName, error.message)
                retryAfterMs = SystemClock.elapsedRealtime() + 30_000L
                return@synchronized null
            }

            if (built == null) {
                retryAfterMs = SystemClock.elapsedRealtime() + 30_000L
                return@synchronized null
            }

            if (resets.get() == resetsBefore) {
                expirationMs = built.second
                session = built.first
                if (resets.get() != resetsBefore) {
                    clearState()
                }
            }

            built.first
        }
    }

    /**
     * Does not acquire [lock]: reset may be called from the main thread while
     * BotGuard is running on another thread needing the main thread.
     */
    fun reset() {
        resets.incrementAndGet()
        clearState()
        retryAfterMs = 0L
    }

    private fun clearState() {
        session = null
        expirationMs = -1
    }

    private fun buildSession(): Pair<Session, Long>? {
        val service = AppService.instance()
        val tvConfigFuture = runAsync { service.tvConfig }
        val tvAppInfoFuture = runAsync { service.getTvAppInfo() }

        val requestKeyProvider = {
            tvConfigFuture.get()?.challengeRequestKey?.takeIf { it.isNotEmpty() }
                ?: throw PoTokenException("tv_config doesn't contain the BotGuard request key")
        }

        val newGenerator = {
            TvPoTokenWebView4.newPoTokenGenerator(service.context, requestKeyProvider, null, AppClient.TV_PLAYBACK)
        }

        var firstGenerator: PoTokenGenerator? = newGenerator()
        val appInfo = try {
            tvAppInfoFuture.get()
        } catch (e: ExecutionException) {
            null
        }

        val id = appInfo?.livingRoomPoTokenId?.takeIf { it.isNotEmpty() }
        val visitor = appInfo?.visitorData?.takeIf { it.isNotEmpty() }

        if (id == null || visitor == null) {
            Log.e(TAG, "The /tv page doesn't contain livingRoomPoTokenId or visitorData")
            firstGenerator?.let { runOnMainThreadSync(3) { it.close() } }
            return null
        }

        val (madeGenerator, sessionPot) = mintTrusted(
            mint = {
                val minter = firstGenerator ?: newGenerator()
                firstGenerator = null
                val pot = try {
                    minter.generatePoToken(id)
                } catch (e: Exception) {
                    runOnMainThreadSync(3) { minter.close() }
                    throw e
                }
                Pair(minter, pot)
            },
            potOf = { it.second },
            discard = { runOnMainThreadSync(3) { it.first.close() } }
        )

        val expMs = madeGenerator.expirationMs
        closeMinted(madeGenerator)

        Log.d(TAG, "TV poToken minted: len=%s trusted=%s", sessionPot.length, isTrusted(sessionPot))
        return Pair(Session(id, visitor, sessionPot), expMs)
    }

    private fun closeMinted(generator: PoTokenGenerator) {
        try {
            runOnMainThread { generator.close() }
        } catch (e: PoTokenException) {
            Log.e(TAG, "Could not close TV poToken generator: %s", e.message)
        }
    }

    private fun <T> mintTrusted(mint: () -> T, potOf: (T) -> String, discard: (T) -> Unit): T {
        var best = mint()

        for (attempt in 2..MAX_MINT_ATTEMPTS) {
            val length = potOf(best).length
            if (isTrusted(potOf(best))) {
                break
            }

            Log.w(TAG, "TV poToken of %s chars: BotGuard didn't trust its run, retrying (%s of %s)",
                length, attempt, MAX_MINT_ATTEMPTS)

            val next = try {
                mint()
            } catch (e: Exception) {
                Log.e(TAG, "Could not re-mint TV poToken: %s", e.message)
                continue
            }

            if (potOf(next).length < length) {
                discard(best)
                best = next
            } else {
                discard(next)
            }
        }

        return best
    }

    private fun isTrusted(pot: String): Boolean = pot.length <= MAX_TRUSTED_POT_LENGTH

    private fun <T> runAsync(fetch: () -> T): FutureTask<T> = FutureTask { fetch() }.also { RxHelper.runAsync(it) }
}
