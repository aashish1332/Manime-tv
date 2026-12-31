package me.desidubanime.tv.player

import androidx.media3.common.C
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import java.io.IOException

/**
 * Retry rule for the stream that is playing (option A: reconnect to the same
 * server/URL).
 *
 * ExoPlayer's default policy retries a failed read 3 times. That was too short
 * for a host that stalls and then answers again, and after it gave up the app
 * closed the player for good. This rule allows more attempts, with a short
 * wait between them, while the player stays on the same URL and keeps its
 * buffer and position. A fresh connection is opened for every attempt, and
 * [StreamHttp.onLoadFailed] drops the pinned DNS address each time.
 *
 * Errors a new connection cannot fix are not retried: an HTTP 4xx answer (an
 * expired signed link, 403/404) or an error that is not a network error. 408,
 * 429 and 5xx answers are treated as temporary.
 */
object StreamRetryRule {
    /** Retries after the first failed attempt. */
    const val MAX_RETRIES = 8

    /** First wait between attempts; every attempt adds this much. */
    const val FIRST_DELAY_MS = 1_000L

    /** Longest wait between attempts. */
    const val MAX_DELAY_MS = 5_000L

    /**
     * Wait before the next attempt, or null when a retry cannot help.
     * [errorCount] is the number of failures so far, starting at 1.
     */
    fun delayMsFor(errorCount: Int, error: Throwable, httpCode: Int? = null): Long? {
        if (errorCount <= 0 || errorCount > MAX_RETRIES) return null
        if (httpCode != null) {
            if (!isTemporaryHttpCode(httpCode)) return null
        } else if (error !is IOException) {
            return null
        }
        return (errorCount * FIRST_DELAY_MS).coerceAtMost(MAX_DELAY_MS)
    }

    /** HTTP answers that can change on their own: timeout, rate limit, server error. */
    fun isTemporaryHttpCode(code: Int): Boolean = code == 408 || code == 429 || code >= 500
}

/**
 * Media3 policy that applies [StreamRetryRule] to the playing stream.
 * [onRetry] runs before the next attempt (used to reset DNS and connections).
 */
class StreamRetryPolicy(
    private val onRetry: (attempt: Int) -> Unit,
) : LoadErrorHandlingPolicy {
    override fun getMinimumLoadableRetryCount(dataType: Int): Int = StreamRetryRule.MAX_RETRIES

    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val delay = StreamRetryRule.delayMsFor(
            loadErrorInfo.errorCount,
            loadErrorInfo.exception,
            httpCodeOf(loadErrorInfo.exception),
        ) ?: return C.TIME_UNSET
        onRetry(loadErrorInfo.errorCount)
        return delay
    }

    // Never switch track or location behind the viewer's back: this policy only
    // reconnects to the same URL.
    override fun getFallbackSelectionFor(
        fallbackOptions: LoadErrorHandlingPolicy.FallbackOptions,
        loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo,
    ): LoadErrorHandlingPolicy.FallbackSelection? = null

    companion object {
        /** First Media3 HTTP status code in the error chain, if any. */
        fun httpCodeOf(error: Throwable): Int? {
            var e: Throwable? = error
            var depth = 0
            while (e != null && depth < 5) {
                if (e is HttpDataSource.InvalidResponseCodeException) return e.responseCode
                e = e.cause
                depth++
            }
            return null
        }
    }
}
