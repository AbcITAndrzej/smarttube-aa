package com.liskovsoft.youtubeapi.app.potokennp2.core

import com.liskovsoft.googlecommon.common.helpers.ConnectionErrors

internal class PoTokenException(message: String) : RuntimeException(message)

internal class BadWebViewException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

internal class V8WrapperException(message: String, cause: Exception? = null) : RuntimeException(message, cause)

internal class RendererGoneException(val didCrash: Boolean) :
    RuntimeException(if (didCrash) "The WebView's renderer crashed" else "The WebView's renderer was killed")

internal fun buildExceptionForJsError(error: String): Throwable {
    return if (error.contains("SyntaxError"))
        BadWebViewException(error)
    else
        PoTokenException(error)
}

private val RESPONSE_CODE = Regex("^Invalid response code: (\\d+)")

internal fun describePoTokenFailure(error: Throwable): String {
    val message = error.message ?: ""
    val code = RESPONSE_CODE.find(message)?.groupValues?.get(1)

    return when {
        code != null -> "http_$code"
        error is UninitializedPropertyAccessException || message.contains("within the specified time") -> "timeout"
        message.contains("BotGuard request key") -> "no request key"
        error is RendererGoneException -> if (error.didCrash) "renderer crashed" else "renderer killed"
        else -> ConnectionErrors.describe(error) ?: error.javaClass.simpleName
    }
}
