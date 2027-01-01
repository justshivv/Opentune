package com.opentune.data.innertube.potoken

open class PoTokenException(message: String) : Exception(message)

/** One deadline expired while the shared WebView answered another request. */
internal class AnswerTimeout : PoTokenException("Individual request timed out")

/** A mint failed because its WebView was closed under it (by its owner), not because it broke. */
class PoTokenWebViewClosedException : PoTokenException("PoToken WebView closed")

// to be thrown if the WebView provided by the system is broken
class BadWebViewException(message: String) : Exception(message)

fun buildExceptionForJsError(error: String): Exception {
    return if (error.contains("SyntaxError"))
        BadWebViewException(error)
    else
        PoTokenException(error)
}
