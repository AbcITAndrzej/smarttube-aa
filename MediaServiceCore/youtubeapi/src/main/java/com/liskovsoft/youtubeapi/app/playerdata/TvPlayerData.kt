package com.liskovsoft.youtubeapi.app.playerdata

import com.liskovsoft.sharedutils.mylogger.Log
import com.liskovsoft.youtubeapi.app.nsigsolver.common.YouTubeInfoExtractor
import com.liskovsoft.youtubeapi.app.nsigsolver.impl.TclChallengeProvider
import com.liskovsoft.youtubeapi.app.nsigsolver.impl.V8ChallengeProvider
import com.liskovsoft.youtubeapi.app.nsigsolver.provider.ChallengeInput
import com.liskovsoft.youtubeapi.app.nsigsolver.provider.JsChallengeRequest
import com.liskovsoft.youtubeapi.app.nsigsolver.provider.JsChallengeType

/**
 * Keeps the TCL player script and timestamp tied to the TV configuration.
 * Never permanently caches null after a transient download failure, and uses
 * the unified V8ChallengeProvider (yt.solver.core.js) with TclChallengeProvider fallback.
 */
internal class TvPlayerData(private val url: String) {
    private val tag = TvPlayerData::class.java.simpleName
    private val lock = Any()

    @Volatile
    private var cachedPlayerCode: String? = null
    @Volatile
    private var cachedSignatureTimestamp: String? = null

    private fun getOrLoadPlayerCode(): String? {
        cachedPlayerCode?.let { return it }
        return synchronized(lock) {
            cachedPlayerCode?.let { return@synchronized it }
            val loaded = YouTubeInfoExtractor.loadPlayerSilent(url)
            if (loaded != null) {
                cachedPlayerCode = loaded
            }
            loaded
        }
    }

    val signatureTimestamp: String?
        get() {
            cachedSignatureTimestamp?.let { return it }
            val code = getOrLoadPlayerCode() ?: return null
            val sts = CommonExtractor.extractSignatureTimestamp(code)
            if (sts != null) {
                cachedSignatureTimestamp = sts
            }
            return sts
        }

    fun extractN(values: List<String?>): List<String?>? {
        val input = values.filterNotNull().distinct()
        if (input.isEmpty()) return null

        // Primary: unified upstream V8ChallengeProvider (warm V8 + latest yt.solver.core.js)
        try {
            val request = JsChallengeRequest(JsChallengeType.N, ChallengeInput(url, input))
            val responses = V8ChallengeProvider.bulkSolve(listOf(request)).toList()
            val results = responses.firstOrNull()?.response?.output?.results
            if (results != null && input.all { results[it] != null && results[it] != it }) {
                return values.map { results[it] }
            }
        } catch (e: Exception) {
            Log.w(tag, "V8ChallengeProvider TCL solve failed, falling back to TclChallengeProvider: %s", e.message)
        }

        // Fallback: dedicated TCL solver
        val code = getOrLoadPlayerCode() ?: return null
        val results = TclChallengeProvider.solveN(url, code, input)
        return values.map { results[it] }
    }
}
